package com.lingye.server.metadata;

import com.lingye.server.RuleException;
import com.lingye.server.support.IsolatedPostgres;
import java.nio.file.Path;
import java.net.ServerSocket;
import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class MetadataServiceTest {
    @Test
    void readsRealTypesCommentsConstraintsAndConfiguredSchemaWithoutBusinessQueries(@TempDir Path dir) throws Exception {
        try (IsolatedPostgres pg = new IsolatedPostgres(dir)) {
            try (Connection connection = pg.connection(); var sql = connection.createStatement()) {
                sql.execute("CREATE SCHEMA app; CREATE TABLE app.parent(id bigint PRIMARY KEY); CREATE TABLE app.\"Order\"(id bigint PRIMARY KEY, code varchar(64) UNIQUE NOT NULL DEFAULT 'new', amount numeric(12,2), parent_id bigint REFERENCES app.parent(id)); COMMENT ON TABLE app.\"Order\" IS '工单'; COMMENT ON COLUMN app.\"Order\".code IS '工单编号'; CREATE TABLE public.\"Order\"(other integer); CREATE TABLE app.hidden(secret text)");
                sql.execute("CREATE ROLE reader LOGIN PASSWORD 'fixture-password'; GRANT USAGE ON SCHEMA app TO reader; GRANT SELECT ON app.parent, app.\"Order\" TO reader; CREATE TABLE app.partial(visible text, secret text); GRANT SELECT(visible) ON app.partial TO reader; CREATE TABLE app.private_parent(id bigint PRIMARY KEY); CREATE TABLE app.ref_private(id bigint REFERENCES app.private_parent(id)); GRANT SELECT ON app.ref_private TO reader");
            }
            MetadataSource source = source("s", 1, pg.port, "app", "reader");
            try (MetadataService service = new MetadataService(id -> source)) {
                var listed = service.listTables("s", "", "", 2, 0, false);
                assertEquals(2, listed.tables().size());
                assertTrue(listed.hasMore());
                var search = service.listTables("s", "app", "工单", 50, 0, false);
                assertEquals(List.of("Order"), search.tables().stream().map(MetadataService.TableInfo::name).toList());
                var structure = service.tableStructure("s", "", "Order", false);
                assertEquals("app", structure.schema());
                assertEquals("工单", structure.comment());
                assertEquals(List.of("id", "code", "amount", "parent_id"), structure.columns().stream().map(MetadataService.ColumnInfo::name).toList());
                assertTrue(structure.columns().get(0).primaryKey());
                assertEquals("character varying(64)", structure.columns().get(1).type());
                assertEquals("工单编号", structure.columns().get(1).comment());
                assertFalse(structure.columns().get(1).nullable());
                assertTrue(structure.columns().get(1).unique());
                assertTrue(structure.columns().get(1).defaultValue().contains("new"));
                assertEquals("numeric(12,2)", structure.columns().get(2).type());
                assertEquals("parent", structure.foreignKeys().get(0).referencedTable());
                assertEquals(List.of("parent_id"), structure.foreignKeys().get(0).columns());
                assertEquals(List.of("id"), structure.foreignKeys().get(0).referencedColumns());
                assertNotNull(structure.fetchedAt());
                assertEquals(List.of("visible"), service.tableStructure("s", "app", "partial", false).columns().stream().map(MetadataService.ColumnInfo::name).toList());
                assertTrue(service.tableStructure("s", "app", "ref_private", false).foreignKeys().isEmpty());
                assertEquals(404, assertThrows(RuleException.class, () -> service.tableStructure("s", "app", "hidden", false)).status);
                assertEquals(404, assertThrows(RuleException.class, () -> service.tableStructure("s", "public", "Order", false)).status);
                assertTrue(service.listTables("s", "", "hidden", 50, 0, false).tables().isEmpty());
                assertTrue(service.listTables("s", "app", "' OR true --", 50, 0, false).tables().isEmpty());
            }
        }
    }

    @Test
    void cacheExpiresRefreshesEvictsAndInvalidatesWhenSourceRevisionChanges() {
        MutableClock clock = new MutableClock();
        AtomicLong revision = new AtomicLong(1);
        AtomicInteger calls = new AtomicInteger();
        var loader = new StubLoader() {
            @Override public MetadataService.TablePage listTables(MetadataSource source, String schema, String search, int limit, int offset) {
                calls.incrementAndGet(); return new MetadataService.TablePage(List.of(), false);
            }
        };
        try (var service = new MetadataService(id -> source(id, revision.get(), 5432, "public", "reader"), loader, clock, Duration.ofSeconds(30), 2, 4, 1)) {
            service.listTables("s", "", "a", 50, 0, false);
            service.listTables("s", "", "a", 50, 0, false);
            assertEquals(1, calls.get());
            clock.now = clock.now.plusSeconds(31);
            service.listTables("s", "", "a", 50, 0, false);
            assertEquals(2, calls.get());
            clock.now = clock.now.plusSeconds(5);
            service.listTables("s", "", "a", 50, 0, true);
            assertEquals(3, calls.get());
            revision.incrementAndGet();
            service.listTables("s", "", "a", 50, 0, false);
            assertEquals(4, calls.get());
            service.listTables("s", "", "b", 50, 0, false);
            service.listTables("s", "", "c", 50, 0, false);
            service.listTables("s", "", "a", 50, 0, false);
            assertEquals(7, calls.get());
        }
    }

    @Test
    void failsFastAtSourceAndGlobalLimitsAndReleasesPermitsAfterFailure() throws Exception {
        MutableClock clock = new MutableClock();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        var loader = new StubLoader() {
            @Override public MetadataService.TablePage listTables(MetadataSource source, String schema, String search, int limit, int offset) {
                calls.incrementAndGet(); entered.countDown();
                try { assertTrue(release.await(5, TimeUnit.SECONDS)); } catch (InterruptedException e) { throw new RuntimeException(e); }
                throw RuleException.coded(504, "元数据读取超时");
            }
        };
        try (var service = new MetadataService(id -> source(id, 1, 5432, "public", "reader"), loader, clock, Duration.ofSeconds(30), 10, 1, 1);
             var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = threads.submit(() -> service.listTables("s", "", "", 50, 0, false));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            long started = System.nanoTime();
            assertEquals(429, assertThrows(RuleException.class, () -> service.listTables("s", "", "other", 50, 0, false)).status);
            assertEquals(429, assertThrows(RuleException.class, () -> service.listTables("other-source", "", "", 50, 0, false)).status);
            assertTrue(Duration.ofNanos(System.nanoTime() - started).toMillis() < 500);
            release.countDown();
            assertThrows(java.util.concurrent.ExecutionException.class, first::get);
            assertEquals(429, assertThrows(RuleException.class, () -> service.listTables("s", "", "", 50, 0, false)).status);
            clock.now = clock.now.plusSeconds(5);
            assertEquals(504, assertThrows(RuleException.class, () -> service.listTables("s", "", "", 50, 0, false)).status);
            assertEquals(2, calls.get(), "after cooldown expires permits must be available for an explicit retry");
        } finally { release.countDown(); }
    }

    @Test
    void metadataConnectionAlwaysOverridesUnboundedUserTimeouts() {
        MetadataSource configured = new MetadataSource("s", 1, "127.0.0.1", 5432, "postgres", "public", "reader", "never-print-this", Map.of("connectTimeout", "0", "socketTimeout", "0", "loginTimeout", "0", "ApplicationName", "business"));
        var properties = PgMetadataLoader.connectionProperties(configured);
        assertEquals("3", properties.getProperty("connectTimeout"));
        assertEquals("4", properties.getProperty("socketTimeout"));
        assertEquals("3", properties.getProperty("loginTimeout"));
        assertEquals("lingye-metadata", properties.getProperty("ApplicationName"));
        assertFalse(configured.toString().contains("never-print-this"));
    }

    @Test
    void stalledDatabaseHandshakeTimesOutAndReleasesMetadataCapacity() throws Exception {
        CountDownLatch accepted = new CountDownLatch(1);
        CountDownLatch closePeer = new CountDownLatch(1);
        try (ServerSocket server = new ServerSocket(0); var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var peer = threads.submit(() -> {
                try (var socket = server.accept()) {
                    accepted.countDown();
                    closePeer.await(10, TimeUnit.SECONDS);
                }
                return null;
            });
            MetadataSource source = new MetadataSource("stalled", 1, "127.0.0.1", server.getLocalPort(), "postgres", "public", "reader", "fixture-password", Map.of("sslmode", "disable", "socketTimeout", "0"));
            MutableClock clock = new MutableClock();
            try (MetadataService service = new MetadataService(id -> source, new PgMetadataLoader(), clock, Duration.ofSeconds(30), 128, 4, 1)) {
                long started = System.nanoTime();
                RuleException error = assertThrows(RuleException.class, () -> service.listTables("stalled", "", "", 50, 0, false));
                assertTrue(accepted.await(1, TimeUnit.SECONDS));
                assertEquals(504, error.status);
                assertTrue(Duration.ofNanos(System.nanoTime() - started).toSeconds() < 7, "handshake must have a hard socket deadline");
                closePeer.countDown();
                peer.get(2, TimeUnit.SECONDS);
                server.close();
                clock.now = clock.now.plusSeconds(5);
                assertNotEquals(429, assertThrows(RuleException.class, () -> service.listTables("stalled", "", "", 50, 0, false)).status);
            } finally { closePeer.countDown(); }
        }
    }

    @Test
    void catalogLockTimeoutDoesNotRetainFailedCacheOrConnection(@TempDir Path dir) throws Exception {
        try (IsolatedPostgres pg = new IsolatedPostgres(dir); Connection blocker = pg.connection()) {
            try (var statement = blocker.createStatement()) { statement.execute("CREATE TABLE metadata_timeout_probe(id integer)"); }
            blocker.setAutoCommit(false);
            try (var statement = blocker.createStatement()) { statement.execute("LOCK TABLE pg_catalog.pg_description IN ACCESS EXCLUSIVE MODE"); }
            MutableClock clock = new MutableClock();
            try (MetadataService service = new MetadataService(id -> source("s", 1, pg.port, "public", "lingye"), new PgMetadataLoader(), clock, Duration.ofSeconds(30), 128, 4, 1)) {
                long started = System.nanoTime();
                RuleException error = assertThrows(RuleException.class, () -> service.listTables("s", "public", "metadata_timeout_probe", 50, 0, false));
                assertEquals(504, error.status);
                assertTrue(Duration.ofNanos(System.nanoTime() - started).toMillis() < 3000);
                blocker.rollback();
                clock.now = clock.now.plusSeconds(5);
                assertEquals("metadata_timeout_probe", service.listTables("s", "public", "metadata_timeout_probe", 50, 0, false).tables().get(0).name());
            } finally { blocker.rollback(); }
        }
    }

    @Test
    void separateSourcesCanLoadWhileOneSourceIsBusy() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        var loader = new StubLoader() {
            @Override public MetadataService.TablePage listTables(MetadataSource source, String schema, String search, int limit, int offset) {
                if (source.id().equals("slow")) {
                    entered.countDown();
                    try { assertTrue(release.await(5, TimeUnit.SECONDS)); } catch (InterruptedException e) { throw new RuntimeException(e); }
                }
                return new MetadataService.TablePage(List.of(), false);
            }
        };
        try (var service = new MetadataService(id -> source(id, 1, 5432, "public", "reader"), loader, Clock.systemUTC(), Duration.ofSeconds(30), 10, 4, 1);
             var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var slow = threads.submit(() -> service.listTables("slow", "", "", 50, 0, false));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertEquals(429, assertThrows(RuleException.class, () -> service.listTables("slow", "", "another", 50, 0, false)).status);
            assertTrue(service.listTables("other", "", "", 50, 0, false).tables().isEmpty());
            release.countDown();
            slow.get(2, TimeUnit.SECONDS);
            assertTrue(service.listTables("slow", "", "another", 50, 0, false).tables().isEmpty());
        } finally { release.countDown(); }
    }

    @Test
    void largeCatalogSearchAvoidsPerTableCommentFunctionCalls(@TempDir Path dir) throws Exception {
        try (IsolatedPostgres pg = new IsolatedPostgres(dir)) {
            try (Connection connection = pg.connection(); var statement = connection.createStatement()) {
                statement.execute("""
                        CREATE SCHEMA catalog_bulk;
                        DO $$ BEGIN
                          FOR n IN 1..2000 LOOP
                            EXECUTE format('CREATE TABLE catalog_bulk.table_%s(id bigint)', n);
                            IF n % 37 = 0 THEN
                              EXECUTE format('COMMENT ON TABLE catalog_bulk.table_%s IS %L', n, '业务工单');
                            END IF;
                          END LOOP;
                        END $$;
                        CREATE TABLE catalog_bulk.ids_order(id bigint);
                        COMMENT ON TABLE catalog_bulk.ids_order IS '主工单';
                        ALTER ROLE lingye SET track_functions = 'all';
                        ALTER ROLE lingye SET enable_hashjoin = 'off';
                        ALTER ROLE lingye SET enable_mergejoin = 'off';
                        """);
            }
            // Reproduce a nested-loop catalog plan (as seen when production catalog estimates are low).
            // Statistics are reset only inside this disposable cluster, after fixture DDL has finished.
            try (Connection connection = pg.connection(); var statement = connection.createStatement()) {
                statement.execute("SELECT pg_catalog.pg_stat_reset()");
            }
            try (MetadataService service = new MetadataService(id -> source("bulk", 1, pg.port, "catalog_bulk", "lingye"))) {
                var byName = service.listTables("bulk", "catalog_bulk", "ids_order", 50, 0, true);
                assertEquals(List.of("ids_order"), byName.tables().stream().map(MetadataService.TableInfo::name).toList());
                assertEquals("主工单", byName.tables().get(0).comment());
                var byComment = service.listTables("bulk", "catalog_bulk", "业务工单", 2, 0, true);
                assertEquals(2, byComment.tables().size());
                assertTrue(byComment.hasMore());
                assertTrue(byComment.tables().stream().allMatch(table -> table.comment().equals("业务工单")));
                assertEquals(1, service.listTables("bulk", "", "ids_order", 50, 0, true).tables().size());
            }
            // Observe actual PostgreSQL function statistics: a catalog search must not invoke
            // obj_description for every candidate table (especially expensive over remote catalogs).
            try (Connection connection = pg.connection(); var statement = connection.createStatement();
                 var rows = statement.executeQuery("SELECT coalesce(sum(calls), 0) FROM pg_catalog.pg_stat_user_functions WHERE schemaname='pg_catalog' AND funcname='obj_description'")) {
                assertTrue(rows.next());
                assertEquals(0, rows.getLong(1), "search should read comment rows in one catalog join");
            }
            try (Connection connection = pg.connection(); var statement = connection.createStatement();
                 var rows = statement.executeQuery("SELECT coalesce(sum(idx_scan), 0) FROM pg_catalog.pg_stat_all_indexes WHERE schemaname='pg_catalog' AND relname='pg_description'")) {
                assertTrue(rows.next());
                long commentLookups = rows.getLong(1);
                assertTrue(commentLookups < 100, "comment projection must follow search filtering, actual index lookups=" + commentLookups);
            }
        }
    }

    private static MetadataSource source(String id, long revision, int port, String schema, String user) {
        return new MetadataSource(id, revision, "127.0.0.1", port, "postgres", schema, user, "fixture-password", Map.of());
    }
    private static class StubLoader implements MetadataService.Loader {
        public MetadataService.TablePage listTables(MetadataSource source, String schema, String search, int limit, int offset) { throw new UnsupportedOperationException(); }
        public MetadataService.TableStructure tableStructure(MetadataSource source, String schema, String name) { throw new UnsupportedOperationException(); }
    }
    private static class MutableClock extends Clock {
        Instant now = Instant.parse("2026-10-15T00:00:00Z");
        public ZoneId getZone() { return ZoneId.of("UTC"); }
        public Clock withZone(ZoneId zone) { return this; }
        public Instant instant() { return now; }
    }
}
