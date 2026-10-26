package com.lingye.server.store;

import com.lingye.server.RuleException;
import com.lingye.server.contract.Platform;
import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.support.IsolatedPostgres;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

class MetadataSourceIsolationTest {
    @TempDir Path dir;
    private final ObjectMapper json = new ObjectMapper();

    @Test void sourceReadDoesNotWaitForGlobalCatalogLockOrReadUnrelatedTables() throws Exception {
        try (IsolatedPostgres pg = new IsolatedPostgres(dir); Platform platform = platform(pg, "");
             Connection blocker = pg.connection(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            String id = (String) platform.createSource(source("first-password")).get("id");
            blocker.setAutoCommit(false);
            try (var statement = blocker.createStatement()) {
                statement.execute("SELECT pg_advisory_xact_lock(721906124111)");
                statement.execute("LOCK TABLE ly_endpoint IN ACCESS EXCLUSIVE MODE");
            }
            var reading = executor.submit(() -> platform.metadataSource(id));
            try {
                var snapshot = assertDoesNotThrow(() -> reading.get(1, TimeUnit.SECONDS),
                        "auxiliary source lookup must bypass the global catalog lock and unrelated entities");
                assertEquals(id, snapshot.id());
                assertEquals("first-password", snapshot.password());
            } finally { blocker.rollback(); }
            assertTrue(platform.listApps().isEmpty());
        }
    }

    @Test void sourceReadDoesNotAcquireSharedPlatformMonitor() throws Exception {
        try (IsolatedPostgres pg = new IsolatedPostgres(dir); Platform platform = platform(pg, "");
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            String id = (String) platform.createSource(source("first-password")).get("id");
            synchronized (platform) {
                var reading = executor.submit(() -> platform.metadataSource(id));
                assertDoesNotThrow(() -> reading.get(1, TimeUnit.SECONDS),
                        "catalog-backed metadata lookup must not wait for ordinary management operations");
            }
        }
    }

    @Test void sourceReadSeesAnotherPlatformsLatestActiveRevisionAndCredential() throws Exception {
        try (IsolatedPostgres pg = new IsolatedPostgres(dir); Platform reader = platform(pg, "");
             Platform writer = platform(pg, "")) {
            String id = (String) writer.createSource(source("first-password")).get("id");
            var first = reader.metadataSource(id);
            writer.updateSource(id, source("second-password").put("rowVersion", ((Number)writer.getSource(id).get("rowVersion")).longValue()).put("host", "192.0.2.45")
                    .put("port", 6543).put("database", "current_database").put("schema", "current_schema")
                    .put("username", "current_reader").put("options", "sslmode=require"));
            var changed = reader.metadataSource(id);
            assertTrue(changed.revision() > first.revision());
            assertEquals("192.0.2.45", changed.host());
            assertEquals(6543, changed.port());
            assertEquals("current_database", changed.database());
            assertEquals("current_schema", changed.schema());
            assertEquals("current_reader", changed.username());
            assertEquals("require", changed.options().get("sslmode"));
            assertEquals("second-password", changed.password());
            writer.deleteSource(id, true);
            assertEquals(404, assertThrows(RuleException.class, () -> reader.metadataSource(id)).status);
        }
    }

    @Test void sourceTableLockHasDeadlineEvenWhenCatalogUrlDisablesTimeouts() throws Exception {
        String unbounded = "?connectTimeout=0&loginTimeout=0&socketTimeout=0&options=-c%20statement_timeout%3D0%20-c%20lock_timeout%3D0";
        try (IsolatedPostgres pg = new IsolatedPostgres(dir); Platform platform = platform(pg, unbounded);
             Connection blocker = pg.connection(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            String id = (String) platform.createSource(source("first-password")).get("id");
            blocker.setAutoCommit(false);
            try (var statement = blocker.createStatement()) { statement.execute("LOCK TABLE ly_datasource_active IN ACCESS EXCLUSIVE MODE"); }
            var reading = executor.submit(() -> assertThrows(RuleException.class, () -> platform.metadataSource(id)));
            try {
                var error = assertDoesNotThrow(() -> reading.get(2, TimeUnit.SECONDS), "source lookup must have a hard lock/query deadline");
                assertEquals(504, error.status);
                assertEquals("METADATA_TIMEOUT", error.code);
                assertFalse(error.getMessage().contains("first-password"));
            } finally { blocker.rollback(); }
            assertEquals(id, platform.metadataSource(id).id());
            // 客户端关闭后服务端进程异步退出，pg_stat_activity 可能短暂仍列出；泄漏的连接会一直在。
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            int open;
            while ((open = metadataConnections(blocker)) > 0 && System.nanoTime() < end) Thread.sleep(20);
            assertEquals(0, open, "metadata source connections must close after failure and success");
        }
    }

    @Test void sourceLookupsHaveIndependentFailFastConnectionBudget() throws Exception {
        try (IsolatedPostgres pg = new IsolatedPostgres(dir); Platform platform = platform(pg, "");
             Connection blocker = pg.connection(); Connection observer = pg.connection();
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            String id = (String) platform.createSource(source("first-password")).get("id");
            blocker.setAutoCommit(false);
            try (var statement = blocker.createStatement()) { statement.execute("LOCK TABLE ly_datasource_active IN ACCESS EXCLUSIVE MODE"); }
            var first = executor.submit(() -> assertThrows(RuleException.class, () -> platform.metadataSource(id)));
            var second = executor.submit(() -> assertThrows(RuleException.class, () -> platform.metadataSource(id)));
            try {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                int waiting = 0;
                while (waiting < 2 && System.nanoTime() < deadline) {
                    try (var statement = observer.createStatement(); var rows = statement.executeQuery(
                            "SELECT count(*) FROM pg_stat_activity WHERE application_name='lingye-metadata-source' AND wait_event_type='Lock'")) {
                        rows.next(); waiting = rows.getInt(1);
                    }
                    if (waiting < 2) Thread.sleep(5);
                }
                assertEquals(2, waiting, "both metadata source slots must be occupied before overload check");
                var busy = assertThrows(RuleException.class, () -> platform.metadataSource(id));
                assertEquals(429, busy.status);
                assertEquals("METADATA_BUSY", busy.code);
                assertEquals(504, first.get(2, TimeUnit.SECONDS).status);
                assertEquals(504, second.get(2, TimeUnit.SECONDS).status);
            } finally { blocker.rollback(); }
            assertEquals(id, platform.metadataSource(id).id(), "failure must release source lookup slots");
        }
    }

    @Test void missingActiveCredentialDoesNotFallBackToDatasourceEntityPassword() throws Exception {
        try (IsolatedPostgres pg = new IsolatedPostgres(dir); Platform platform = platform(pg, "");
             Connection connection = pg.connection()) {
            String id = (String) platform.createSource(source("first-password")).get("id");
            try (var statement = connection.prepareStatement(
                    "UPDATE ly_datasource_revision SET runtime_json=runtime_json-'passwordCipher' WHERE datasource_id=?")) {
                statement.setObject(1, java.util.UUID.fromString(id));
                assertEquals(1, statement.executeUpdate());
            }
            var error = assertThrows(RuleException.class, () -> platform.metadataSource(id));
            assertEquals(503, error.status);
            assertEquals("METADATA_UNAVAILABLE", error.code);
        }
    }

    private Platform platform(IsolatedPostgres pg, String suffix) {
        var repo = new PostgresCatalogRepository("jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres" + suffix,
                "lingye", "fixture-password");
        ConnectionTester tester = request -> ConnectionTester.Probe.ok("16.14", 16, true);
        return new Platform(dir.resolve("catalog"), tester, new VersionRegistry(dir.resolve("versions.json")), null, repo);
    }

    private ObjectNode source(String password) {
        return json.createObjectNode().put("name", "metadata-fixture").put("dbType", "PostgreSQL")
                .put("host", "127.0.0.1").put("port", 5432).put("database", "postgres")
                .put("schema", "public").put("username", "fixture_reader").put("password", password);
    }

    private static int metadataConnections(Connection connection) throws Exception {
        try (var statement = connection.createStatement(); var rows = statement.executeQuery(
                "SELECT count(*) FROM pg_stat_activity WHERE application_name='lingye-metadata-source'")) {
            assertTrue(rows.next());
            return rows.getInt(1);
        } finally {
            // 活动统计在一个事务内只取一次快照，每次查完结束事务才能看到最新状态。
            if (!connection.getAutoCommit()) connection.rollback();
        }
    }
}
