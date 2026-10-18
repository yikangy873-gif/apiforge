package com.lingye.server.contract;

import com.lingye.server.datasource.HikariBusinessDataSourcePool;
import com.lingye.server.support.IsolatedPostgres;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

class PublishedSourceRevisionCacheTest {
    @TempDir Path dir;
    final ObjectMapper json = new ObjectMapper();

    @Test void threePublishedFrozenSourcesRemainCallableWithoutIncreasingThePoolBudget() throws Exception {
        try (var pg = new IsolatedPostgres(dir);
             var platform = Platform.openPostgres(dir.resolve("catalog"), "jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres", "lingye", "fixture-password")) {
            try (var connection = pg.connection(); var statement = connection.createStatement()) {
                statement.execute("CREATE SCHEMA revision_two"); statement.execute("CREATE SCHEMA revision_three");
            }
            String app = (String) platform.createApp(json.createObjectNode().put("name", "frozen-cache").put("code", "frozen-cache")).get("id");
            ObjectNode sourceBody = json.createObjectNode().put("name", "frozen-source").put("host", "127.0.0.1").put("port", pg.port)
                    .put("database", "postgres").put("schema", "public").put("username", "lingye").put("password", "fixture-password");
            assertEquals(true, platform.testConnection(sourceBody).get("ok"));
            String source = (String) platform.createSource(sourceBody).get("id");
            var field = Platform.class.getDeclaredField("pools"); field.setAccessible(true);
            var registry = (HikariBusinessDataSourcePool.SimpleRegistry) field.get(platform);
            String[] schemas = { "public", "revision_two", "revision_three" };
            for (int revision = 1; revision <= 3; revision++) {
                if (revision > 1) {
                    ObjectNode changed = json.valueToTree(platform.getSource(source)); changed.put("schema", schemas[revision - 1]);
                    assertEquals(true, platform.testConnection(changed).get("ok")); platform.updateSource(source, changed);
                }
                Map<String,Object> endpoint = platform.createEndpoint(app, json.createObjectNode().put("name", "revision-" + revision)
                        .put("path", "/revision-" + revision).put("method", "GET").put("datasourceId", source)
                        .put("sql", "SELECT current_schema() AS schema, " + revision + " AS n"));
                String id = (String) endpoint.get("id");
                assertEquals("passed", platform.testEndpoint(app, id, json.createObjectNode()).get("outcome"));
                assertEquals(true, platform.publish(app, id, json.createObjectNode().put("expectedRevisionId", (String) endpoint.get("revisionId"))).get("ok"));
                // Start with a cold cache only after setup; every published snapshot stays live.
                registry.retainKeys(Set.of());
            }
            for (int round = 0; round < 3; round++) for (int revision = 1; revision <= 3; revision++) {
                var response = json.valueToTree(platform.openInvoke("GET", "frozen-cache/revision-" + revision, json.createObjectNode()));
                assertEquals(revision, response.path("rows").get(0).path("n").asInt());
                assertEquals(schemas[revision - 1], response.path("rows").get(0).path("schema").asString());
                assertTrue(registry.reservedCapacity(source) <= 16);
            }
        }
    }

    @Test void retirementBetweenLookupAndBorrowRetriesOnlyBeforeSql() throws Exception {
        try (var pg = new IsolatedPostgres(dir);
             var platform = Platform.openPostgres(dir.resolve("catalog"), "jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres", "lingye", "fixture-password");
             var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            String app = (String) platform.createApp(json.createObjectNode().put("name", "retirement").put("code", "retirement")).get("id");
            var sourceBody = json.createObjectNode().put("name", "retirement-source").put("host", "127.0.0.1").put("port", pg.port)
                    .put("database", "postgres").put("schema", "public").put("username", "lingye").put("password", "fixture-password");
            assertEquals(true, platform.testConnection(sourceBody).get("ok"));
            String source = (String) platform.createSource(sourceBody).get("id");
            var endpoint = platform.createEndpoint(app, json.createObjectNode().put("name", "once").put("path", "/once").put("method", "POST")
                    .put("datasourceId", source).put("sql", "INSERT INTO retirement_calls(id) VALUES (1); SELECT count(*) AS n FROM retirement_calls"));
            try (var connection = pg.connection()) { connection.createStatement().execute("CREATE TABLE retirement_calls(id int)"); }
            String id = (String) endpoint.get("id");
            assertEquals("passed", platform.testEndpoint(app, id, json.createObjectNode()).get("outcome"));
            assertEquals(true, platform.publish(app, id, json.createObjectNode().put("expectedRevisionId", (String) endpoint.get("revisionId"))).get("ok"));
            platform.openInvoke("POST", "retirement/once", json.createObjectNode());
            try (var connection = pg.connection()) { connection.createStatement().execute("TRUNCATE retirement_calls"); }
            var field = Platform.class.getDeclaredField("pools"); field.setAccessible(true);
            var registry = (HikariBusinessDataSourcePool.SimpleRegistry) field.get(platform);
            var sequence = HikariBusinessDataSourcePool.SimpleRegistry.class.getDeclaredField("accessSequence"); sequence.setAccessible(true);
            var pool = registry.get(source + "@1").orElseThrow();
            var config = new com.lingye.server.datasource.BusinessDataSourcePool.PoolConfig("jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres", "lingye", "fixture-password", "public", 8, 0, 1000);
            java.util.concurrent.Future<Object> invocation;
            synchronized (pool) {
                long before; synchronized (registry) { before = sequence.getLong(registry); }
                invocation = executor.submit(() -> platform.openInvoke("POST", "retirement/once", json.createObjectNode()));
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
                boolean lookedUp = false;
                while (!lookedUp && System.nanoTime() < deadline) {
                    synchronized (registry) { lookedUp = sequence.getLong(registry) > before; }
                    if (!lookedUp) Thread.sleep(2);
                }
                assertTrue(lookedUp, "The call must fetch its pool before the test retires it");
                registry.getOrCreate(source, source + "@2", config);
                registry.getOrCreate(source, source + "@3", config);
            }
            var response = json.valueToTree(invocation.get(3, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(1, response.path("rows").get(0).path("n").asInt(), "Before-SQL cache retry executes the write exactly once");
            try (var connection = pg.connection(); var rows = connection.createStatement().executeQuery("SELECT count(*) FROM retirement_calls")) {
                assertTrue(rows.next()); assertEquals(1, rows.getInt(1));
            }
            assertTrue(registry.reservedCapacity(source) <= 16);
        }
    }

    @Test void failedTemporaryBorrowDoesNotWaitForItsPoolCleanup() throws Exception {
        var fixture = new PublishOnlySnapshotTest();
        var closing = new java.util.concurrent.CountDownLatch(1); var finish = new java.util.concurrent.CountDownLatch(1);
        try (var platform = fixture.filePlatform(dir); var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            String source = fixture.source(platform);
            var snapshot = Platform.class.getDeclaredMethod("sourceSnapshot", String.class); snapshot.setAccessible(true);
            var savedSource = (Platform.Source) snapshot.invoke(platform, source);
            var field = Platform.class.getDeclaredField("pools"); field.setAccessible(true);
            var registry = (HikariBusinessDataSourcePool.SimpleRegistry) field.get(platform);
            var config = new com.lingye.server.datasource.BusinessDataSourcePool.PoolConfig("jdbc:postgresql://127.0.0.1:1/postgres", "lingye", "fixture-password", "public", 8, 0, 1000);
            var pool = registry.getOrCreate(source, source + "@1", config);
            var datasource = HikariBusinessDataSourcePool.class.getDeclaredField("ds"); datasource.setAccessible(true);
            ((com.zaxxer.hikari.HikariDataSource) datasource.get(pool)).close();
            datasource.set(pool, new com.zaxxer.hikari.HikariDataSource() {
                @Override public java.sql.Connection getConnection() throws java.sql.SQLException { throw new java.sql.SQLException("fixture connection failure"); }
                @Override public void close() {
                    closing.countDown();
                    try { assertTrue(finish.await(3, java.util.concurrent.TimeUnit.SECONDS)); }
                    catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
                }
            });
            var open = Platform.class.getDeclaredMethod("openPooled", Platform.Source.class, long.class, boolean.class, com.lingye.server.datasource.SourceAdmission.Kind.class); open.setAccessible(true);
            var request = executor.submit(() -> {
                try { open.invoke(platform, savedSource, System.nanoTime() + 2_000_000_000L, true, com.lingye.server.datasource.SourceAdmission.Kind.PUBLISHED); throw new AssertionError("The connection must fail before SQL"); }
                catch (java.lang.reflect.InvocationTargetException error) { return error.getCause(); }
            });
            try {
                assertTrue(closing.await(2, java.util.concurrent.TimeUnit.SECONDS));
                var failure = assertInstanceOf(com.lingye.server.RuleException.class, request.get(500, java.util.concurrent.TimeUnit.MILLISECONDS));
                assertEquals(503, failure.status);
                assertEquals(8, registry.reservedCapacity(source), "The failed temporary pool remains charged until physical cleanup completes");
            } finally { finish.countDown(); }
        } finally { finish.countDown(); }
    }
}
