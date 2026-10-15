package com.lingye.server.store;

import com.lingye.server.contract.Platform;
import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.sql.SqlSession;
import com.lingye.server.support.IsolatedPostgres;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

class MetadataIsolationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path dir;

    private static ObjectNode source() {
        return (ObjectNode) JSON.readTree("{\"name\":\"probe\",\"host\":\"127.0.0.1\",\"database\":\"postgres\",\"schema\":\"public\",\"username\":\"lingye\",\"password\":\"fixture-password\"}");
    }

    private static SqlSession session() {
        return new SqlSession() {
            public void begin(int timeout) {}
            public QueryResult execute(String sql, List<Object> values, int timeout, int maxRows) {
                return new QueryResult(List.of("n"), List.of(List.of(1)), -1, true);
            }
            public void commit() {}
            public boolean rollback() { return true; }
            public void close() {}
        };
    }

    @Test void slowConnectionProbeDoesNotBlockReadersWritersOrPublishedCalls() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var block = new AtomicBoolean(false);
        ConnectionTester tester = request -> {
            if (block.get()) {
                entered.countDown();
                try { assertTrue(release.await(8, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { throw new RuntimeException(e); }
            }
            return ConnectionTester.Probe.ok("16", 16, true);
        };
        try (var pg = new IsolatedPostgres(dir);
             var first = platform(pg, tester);
             var second = platform(pg, r -> ConnectionTester.Probe.ok("16", 16, true));
             var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            String app = (String) first.createApp(JSON.readTree("{\"name\":\"probe\",\"code\":\"probe\"}")).get("id");
            first.testConnection(source());
            String ds = (String) first.createSource(source()).get("id");
            String ep = (String) first.createEndpoint(app, JSON.valueToTree(Map.of("name", "query", "path", "/query", "method", "GET", "datasourceId", ds, "sql", "SELECT 1 AS n"))).get("id");
            first.testEndpoint(app, ep, JSON.createObjectNode());
            assertEquals(true, first.publish(app, ep).get("ok"));
            block.set(true);
            Future<?> probe = workers.submit(() -> first.testConnection(source()));
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            try {
                assertEquals(1, workers.submit(first::listApps).get(1, TimeUnit.SECONDS).size());
                assertEquals(1, workers.submit(second::listApps).get(1, TimeUnit.SECONDS).size());
                assertNotNull(workers.submit(() -> second.createApp(JSON.readTree("{\"name\":\"other\",\"code\":\"other\"}"))).get(1, TimeUnit.SECONDS));
                assertEquals(200, workers.submit(() -> second.openHttp("GET", "/api/open/probe/query", "", null, Map.of(), "local", "isolation")).get(1, TimeUnit.SECONDS).status());
            } finally { release.countDown(); }
            probe.get(2, TimeUnit.SECONDS);
        } finally { release.countDown(); }
    }

    @Test void readOnlyCatalogDoesNotWaitForTheGlobalWriteLock() throws Exception {
        try (var pg = new IsolatedPostgres(dir);
             var platform = platform(pg, r -> ConnectionTester.Probe.ok("16",16,true));
             var lock = pg.connection();
             var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            platform.createApp(JSON.readTree("{\"name\":\"visible\",\"code\":\"visible\"}"));
            lock.setAutoCommit(false);
            try (var statement = lock.createStatement()) { statement.execute("SELECT pg_advisory_xact_lock(721906124111)"); }
            Future<?> read = workers.submit(platform::listApps);
            try { assertNotNull(read.get(1, TimeUnit.SECONDS)); }
            finally { lock.rollback(); }
        }
    }

    @Test void invocationDoesNotHydrateUnrelatedBrokenDrafts() throws Exception {
        try (var pg = new IsolatedPostgres(dir);
             var platform = platform(pg, r -> ConnectionTester.Probe.ok("16",16,true))) {
            String app = (String) platform.createApp(JSON.readTree("{\"name\":\"probe\",\"code\":\"probe\"}")).get("id");
            platform.testConnection(source());
            String ds = (String) platform.createSource(source()).get("id");
            ObjectNode config = JSON.valueToTree(Map.of("name", "query", "path", "/query", "method", "GET", "datasourceId", ds, "sql", "SELECT 1 AS n"));
            String ep = (String) platform.createEndpoint(app, config).get("id");
            platform.testEndpoint(app, ep, JSON.createObjectNode());
            platform.publish(app, ep);
            String unrelated = (String) platform.createEndpoint(app, config.deepCopy().put("name", "other").put("path", "/other")).get("id");
            try (var connection = pg.connection(); var statement = connection.prepareStatement("DELETE FROM ly_endpoint_draft_state WHERE endpoint_id=?")) {
                statement.setObject(1, java.util.UUID.fromString(unrelated));
                statement.executeUpdate();
            }
            assertTrue(platform.hasPublishedRoute("GET", "/api/open/probe/query"));
            assertEquals(200, platform.openHttp("GET", "/api/open/probe/query", "", null, Map.of(), "local", "target-only").status());
        }
    }

    @Test void revisionTrialReadsDoNotWaitForTheGlobalWriteLock() throws Exception {
        try (var pg = new IsolatedPostgres(dir);
             var platform = platform(pg, r -> ConnectionTester.Probe.ok("16",16,true));
             var lock = pg.connection();
             var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            String app = (String) platform.createApp(JSON.readTree("{\"name\":\"trial\",\"code\":\"trial\"}")).get("id");
            platform.testConnection(source());
            String ds = (String) platform.createSource(source()).get("id");
            String ep = (String) platform.createEndpoint(app, JSON.valueToTree(Map.of("name", "query", "path", "/query", "method", "GET", "datasourceId", ds, "sql", "SELECT 1 AS n"))).get("id");
            platform.testEndpoint(app, ep, JSON.createObjectNode());
            platform.publish(app, ep);
            String revision = (String) platform.getEndpoint(app, ep).get("publishedRevisionId");
            lock.setAutoCommit(false);
            try (var statement = lock.createStatement()) { statement.execute("SELECT pg_advisory_xact_lock(721906124111)"); }
            try {
                var result = workers.submit(() -> platform.testRevision(app, ep, revision, JSON.createObjectNode())).get(800, TimeUnit.MILLISECONDS);
                assertEquals("passed", result.get("outcome"));
            } finally { lock.rollback(); }
        }
    }

    private Platform platform(IsolatedPostgres pg, ConnectionTester tester) {
        return new Platform(dir.resolve("catalog"), tester, new VersionRegistry(dir.resolve("versions.json")),
                (source, secrets, timeout) -> session(),
                new PostgresCatalogRepository("jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres", "lingye", "fixture-password"));
    }
}
