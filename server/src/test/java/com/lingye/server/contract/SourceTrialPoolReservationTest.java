package com.lingye.server.contract;

import com.lingye.server.datasource.HikariBusinessDataSourcePool;
import com.lingye.server.support.IsolatedPostgres;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

class SourceTrialPoolReservationTest {
    @TempDir Path dir;
    private static final long LOCK = 29108474;
    private final ObjectMapper json = new ObjectMapper();

    @Test void twoHistoricalTestsLeavePoolCapacityForTheCurrentPublishedRevision() throws Exception {
        exerciseHistoricalTests(16, false, false);
    }

    @Test void twoTrialsOfTheSameHistoricalRevisionFitAlongsidePublishedAtMinimumCapacity() throws Exception {
        exerciseHistoricalTests(10, true, false);
    }

    @Test void simultaneousTrialsOfTheSameHistoricalRevisionUseSeparateTemporaryConnections() throws Exception {
        exerciseHistoricalTests(10, true, true);
    }

    private void exerciseHistoricalTests(int capacity, boolean sameRevision, boolean simultaneous) throws Exception {
        try (var pg = new IsolatedPostgres(dir);
             var platform = platform(pg, capacity);
             var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
             var blocker = pg.connection()) {
            try (var statement = blocker.createStatement()) {
                statement.execute("CREATE SCHEMA revision_two");
                statement.execute("CREATE SCHEMA revision_three");
            }
            String app = (String) platform.createApp(json.createObjectNode().put("name", "trial-reservation").put("code", "trial-reservation")).get("id");
            ObjectNode sourceBody = json.createObjectNode().put("name", "trial-source").put("host", "127.0.0.1").put("port", pg.port)
                    .put("database", "postgres").put("schema", "public").put("username", "lingye").put("password", "fixture-password");
            assertEquals(true, platform.testConnection(sourceBody).get("ok"));
            String source = (String) platform.createSource(sourceBody).get("id");
            String endpoint = null;
            String[] revisions = new String[3];
            String[] schemas = { "public", "revision_two", "revision_three" };
            for (int revision = 0; revision < 3; revision++) {
                if (revision > 0) {
                    ObjectNode changed = json.valueToTree(platform.getSource(source));
                    changed.put("schema", schemas[revision]);
                    assertEquals(true, platform.testConnection(changed).get("ok"));
                    platform.updateSource(source, changed);
                }
                String sql = revision < 2 ? "SELECT " + (revision + 1) + " AS n FROM pg_advisory_xact_lock(" + LOCK + ")" : "SELECT 3 AS n";
                Map<String, Object> saved;
                if (endpoint == null) {
                    saved = platform.createEndpoint(app, json.createObjectNode().put("name", "trial-reservation").put("path", "/current")
                            .put("method", "GET").put("datasourceId", source).put("sql", sql).put("timeoutSec", 10));
                    endpoint = (String) saved.get("id");
                } else {
                    ObjectNode changed = json.valueToTree(platform.getEndpoint(app, endpoint));
                    changed.put("sql", sql);
                    saved = platform.updateEndpoint(app, endpoint, changed);
                }
                revisions[revision] = (String) saved.get("revisionId");
                assertEquals("passed", platform.testEndpoint(app, endpoint, json.createObjectNode()).get("outcome"));
                assertEquals(true, platform.publish(app, endpoint, json.createObjectNode().put("expectedRevisionId", revisions[revision])).get("ok"));
            }
            assertEquals(false, platform.getRevision(app, endpoint, revisions[0]).get("currentDraft"));
            assertEquals(false, platform.getRevision(app, endpoint, revisions[1]).get("currentDraft"));
            var field = Platform.class.getDeclaredField("pools"); field.setAccessible(true);
            var registry = (HikariBusinessDataSourcePool.SimpleRegistry) field.get(platform);
            registry.retainKeys(Set.of());
            long cleanupDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (registry.reservedCapacity(source) != 0 && System.nanoTime() < cleanupDeadline) Thread.sleep(5);
            assertEquals(0, registry.reservedCapacity(source));

            blocker.createStatement().execute("SELECT pg_advisory_lock(" + LOCK + ")");
            var held = new ArrayList<Future<Map<String, Object>>>();
            String frozenEndpoint = endpoint;
            var start = new java.util.concurrent.CountDownLatch(simultaneous ? 1 : 0);
            boolean completed = false;
            try {
                for (int revision = 0; revision < 2; revision++) {
                    String frozenRevision = revisions[sameRevision ? 0 : revision];
                    held.add(executor.submit(() -> {
                        start.await();
                        return platform.testRevision(app, frozenEndpoint, frozenRevision, json.createObjectNode());
                    }));
                    if (!simultaneous) awaitBlocked(pg, revision + 1);
                }
                start.countDown();
                if (simultaneous) awaitBlocked(pg, 2);
                assertTrue(registry.reservedCapacity(source) <= capacity);
                assertTrue(registry.reservedTestCapacity(source) <= capacity - 8, "Held and retired TEST pools must leave one full published pool's reservation unused");
                Object response = assertDoesNotThrow(() -> platform.openInvoke("GET", "trial-reservation/current", json.createObjectNode()),
                        "Two TEST history revisions must leave physical pool capacity for a distinct PUBLISHED revision");
                assertEquals(3, json.valueToTree(response).path("rows").get(0).path("n").asInt());
                assertEquals(8, registry.get(source + "@3").orElseThrow().stats().max(), "The formal revision must retain its original full-size pool");
                assertTrue(registry.reservedCapacity(source) <= capacity, "Published protection must not enlarge the source's total pool budget");
                completed = true;
            } finally {
                start.countDown();
                blocker.createStatement().execute("SELECT pg_advisory_unlock_all()");
                for (var request : held) {
                    if (completed) assertEquals("passed", request.get(4, TimeUnit.SECONDS).get("outcome"));
                    else try { request.get(4, TimeUnit.SECONDS); } catch (java.util.concurrent.ExecutionException ignored) { }
                }
            }
        }
    }

    private Platform platform(IsolatedPostgres pg, int capacity) {
        if (capacity == 16) return Platform.openPostgres(dir.resolve("catalog"), "jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres", "lingye", "fixture-password");
        var limits = new com.lingye.server.datasource.SourceAdmission.Limits(6, 4, 2, 2, java.time.Duration.ofMillis(200));
        var settings = new com.lingye.server.datasource.BusinessExecutionSettings(limits, 8, 0, 1000, capacity);
        return new Platform(dir.resolve("catalog"), new com.lingye.server.datasource.PgConnectionTester(),
                new com.lingye.server.datasource.VersionRegistry(dir.resolve("versions.json")), null,
                new com.lingye.server.store.PostgresCatalogRepository("jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres", "lingye", "fixture-password"), settings);
    }

    private void awaitBlocked(IsolatedPostgres pg, int expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        int blocked = 0;
        do {
            try (var connection = pg.connection(); var rows = connection.createStatement().executeQuery(
                    "SELECT count(*) FROM pg_stat_activity WHERE wait_event='advisory' AND query LIKE 'SELECT % AS n FROM pg_advisory_xact_lock(" + LOCK + ")%'")) {
                assertTrue(rows.next()); blocked = rows.getInt(1);
            }
            if (blocked < expected) Thread.sleep(5);
        } while (blocked < expected && System.nanoTime() < deadline);
        assertEquals(expected, blocked, "Each historical TEST must hold its own frozen source revision connection");
    }
}
