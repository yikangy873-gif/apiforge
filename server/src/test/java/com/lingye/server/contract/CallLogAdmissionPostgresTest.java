package com.lingye.server.contract;

import com.lingye.server.support.TestServer;
import com.lingye.server.datasource.PgConnectionTester;
import com.lingye.server.datasource.SourceAdmission;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.support.IsolatedPostgres;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

/** All business writes and lock observations belong to a fresh random-port PostgreSQL cluster. */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class CallLogAdmissionPostgresTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int APPEND_WAIT_MS = 20;
    private static final long SQL_LOCK = 30276018L;
    @TempDir static Path directory;
    private static IsolatedPostgres pg;

    @BeforeAll static void start() throws Exception {
        pg = new IsolatedPostgres(directory);
        try (var connection = pg.connection(); var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE call_log_admission_markers(id text PRIMARY KEY)");
        }
    }

    @AfterAll static void stop() throws Exception { if (pg != null) pg.close(); }

    @Test void actualHttpReleasesItsOnlyPublishedSlotWhileTheJournalIsStillPending() throws Exception {
        Path catalog = directory.resolve("http-catalog");
        String markerPrefix = "http-" + UUID.randomUUID() + "-";
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).version(HttpClient.Version.HTTP_1_1).build();
        try (var settings = settings().set("lingye.http.publishedLimit", 1).set("lingye.callLog.appendWaitMs", 50);
             var fixture = new Fixture(catalog, false); var server = new TestServer(fixture.platform)) {
            int port = server.start(0);
            try (var channel = FileChannel.open(catalog.resolve("open-calls.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var journalLock = channel.lock()) {
                long started = System.nanoTime();
                var first = httpInvoke(http, port, markerPrefix + "first", "tcp-pending-first");
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                assertEquals(200, first.statusCode(), first.body());
                assertTrue(elapsedMs < 1050, "actual HTTP must return within appendWait plus scheduling/pool allowance: " + elapsedMs);
                assertEquals(markerPrefix + "first", JSON.readTree(first.body()).path("rows").get(0).path("marker").asString());
                JsonNode firstPending = httpLogs(http, port);
                assertEquals(1, firstPending.path("persistence").path("pendingCount").asInt(), firstPending.toString());
                assertFalse(firstPending.path("items").get(0).path("durable").asBoolean(true));
                assertEquals(1, markerCount(markerPrefix));
                assertNoIdleTransaction();

                var second = httpInvoke(http, port, markerPrefix + "second", "tcp-pending-second");
                assertEquals(200, second.statusCode(), "the only published HTTP slot must be reusable while journal force waits: " + second.body());
                assertEquals(markerPrefix + "second", JSON.readTree(second.body()).path("rows").get(0).path("marker").asString());
                var management = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/apps"))
                        .timeout(Duration.ofSeconds(2)).GET().build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, management.statusCode(), management.body());
                assertEquals(1, JSON.readTree(management.body()).size());
                JsonNode pending = httpLogs(http, port);
                assertEquals(2, pending.path("total").asInt(), pending.toString());
                assertEquals(2, pending.path("persistence").path("pendingCount").asInt(), pending.toString());
                assertFalse(pending.path("persistence").path("durable").asBoolean(true));
                assertEquals(0, pending.path("persistence").path("droppedCount").asLong());
                assertEquals(2, markerCount(markerPrefix), "both HTTP requests commit exactly one INSERT");
                assertNoIdleTransaction();
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            JsonNode durable;
            do {
                durable = httpLogs(http, port);
                if (durable.path("persistence").path("durable").asBoolean()
                        && durable.path("persistence").path("pendingCount").asInt(-1) == 0) break;
                Thread.sleep(10);
            } while (System.nanoTime() < deadline);
            assertEquals(2, durable.path("total").asInt(), durable.toString());
            assertEquals(0, durable.path("persistence").path("pendingCount").asInt(-1), durable.toString());
            assertTrue(durable.path("persistence").path("durable").asBoolean(), durable.toString());
            var requestIds = new HashSet<String>();
            for (JsonNode row : durable.path("items")) {
                assertTrue(row.path("durable").asBoolean(), row.toString());
                assertTrue(requestIds.add(row.path("requestId").asString()), "persistence retries must not duplicate HTTP calls");
            }
            assertEquals(java.util.Set.of("tcp-pending-first", "tcp-pending-second"), requestIds);
            assertEquals(2, markerCount(markerPrefix));
        } finally {
            http.shutdown();
            if (!http.awaitTermination(Duration.ofSeconds(2))) {
                http.shutdownNow();
                assertTrue(http.awaitTermination(Duration.ofSeconds(2)), "the owned HTTP client must terminate");
            }
        }
        try (var settings = settings(); var restarted = Platform.open(catalog)) {
            JsonNode restored = awaitDurable(restarted, 2);
            assertEquals(2, restored.path("items").size());
            assertEquals(2, markerCount(markerPrefix), "journal recovery must not replay either HTTP request's SQL");
            assertNoIdleTransaction();
        }
    }

    private static HttpResponse<String> httpInvoke(HttpClient http, int port, String marker, String requestId) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/open/admission/write"))
                .timeout(Duration.ofSeconds(2)).header("Content-Type", "application/json").header("X-Request-Id", requestId)
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of("marker", marker)))).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode httpLogs(HttpClient http, int port) throws Exception {
        var response = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/admin/call-logs?limit=200&offset=0"))
                .timeout(Duration.ofSeconds(2)).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        return JSON.readTree(response.body());
    }

    @Test void fullPendingQueueRejectsBeforeTheNextInsertAndPreservesEveryAcceptedCall() throws Exception {
        Path catalog = directory.resolve("count-catalog");
        String markerPrefix = "count-" + UUID.randomUUID() + "-";
        try (var settings = settings(); var fixture = new Fixture(catalog, false)) {
            try (var channel = FileChannel.open(catalog.resolve("open-calls.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var journalLock = channel.lock()) {
                long started = System.nanoTime();
                var first = fixture.invoke(markerPrefix + 0, "pending-0");
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                assertEquals(200, first.status(), first.body().toString());
                assertTrue(elapsedMs < APPEND_WAIT_MS + 1000,
                        "a committed first write must return within appendWait plus scheduling/pool allowance; elapsed=" + elapsedMs);
                assertEquals(1, markerCount(markerPrefix), "the first accepted invocation commits exactly one INSERT");
                assertEquals(1, fixture.logs().path("persistence").path("pendingCount").asInt());
                assertEquals(0, fixture.logs().path("persistence").path("droppedCount").asLong());
                assertNoIdleTransaction();

                for (int index = 1; index < 100; index++) {
                    var accepted = fixture.invoke(markerPrefix + index, "pending-" + index);
                    assertEquals(200, accepted.status(), "accepted index=" + index + ": " + accepted.body());
                }
                JsonNode full = fixture.logs();
                assertEquals(100, full.path("persistence").path("pendingCount").asInt(), full.toString());
                assertEquals(100, full.path("total").asInt());
                assertFalse(full.path("persistence").path("durable").asBoolean(true));
                assertEquals(0, full.path("persistence").path("droppedCount").asLong());

                var rejected = fixture.invoke(markerPrefix + "rejected", "capacity-rejected");
                assertEquals(429, rejected.status(), rejected.body().toString());
                assertEquals("CALL_LOG_BUSY", JSON.valueToTree(rejected.body()).path("code").asString());
                assertEquals("capacity-rejected", JSON.valueToTree(rejected.body()).path("requestId").asString());
                assertEquals(100, markerCount(markerPrefix), "capacity rejection must happen before business SQL");
                assertEquals(100, fixture.logs().path("total").asInt(), "a capacity rejection cannot recursively enqueue a log");
                assertNoIdleTransaction();
            }
            JsonNode durable = awaitDurable(fixture.platform, 100);
            assertEquals(0, durable.path("persistence").path("droppedCount").asLong());
            var requestIds = new HashSet<String>();
            for (JsonNode row : durable.path("items")) {
                assertTrue(row.path("durable").asBoolean(), row.toString());
                assertTrue(requestIds.add(row.path("requestId").asString()), "retrying persistence must not duplicate a call");
            }
            assertEquals(100, requestIds.size());
        }
        try (var settings = settings(); var restarted = Platform.open(catalog)) {
            JsonNode restored = awaitDurable(restarted, 100);
            assertEquals(100, restored.path("items").size());
            assertEquals(100, markerCount(markerPrefix), "recovery must never replay business SQL");
        }
    }

    @Test void sqlCanOutliveAppendWaitAndCommitsOnceWhileTheJournalRemainsBlocked() throws Exception {
        String markerPrefix = "long-" + UUID.randomUUID() + "-";
        Path catalog = directory.resolve("long-catalog");
        try (var settings = settings(); var fixture = new Fixture(catalog, true);
             var executor = Executors.newVirtualThreadPerTaskExecutor(); var blocker = pg.connection()) {
            try (var statement = blocker.createStatement()) { statement.execute("SELECT pg_advisory_lock(" + SQL_LOCK + ")"); }
            try (var channel = FileChannel.open(catalog.resolve("open-calls.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var journalLock = channel.lock()) {
                var invocation = executor.submit(() -> fixture.invoke(markerPrefix + "first", "long-sql"));
                try {
                    awaitBlockedSql();
                    Thread.sleep(APPEND_WAIT_MS * 15L);
                    assertFalse(invocation.isDone(), "appendWait must not shorten the legal SQL execution deadline");
                    assertEquals(0, markerCount(markerPrefix), "the blocked transaction is still uncommitted");
                    assertEquals(1, fixture.platform.listApps().size(), "management can still serve while business SQL is blocked");
                } finally {
                    try (var statement = blocker.createStatement()) { statement.execute("SELECT pg_advisory_unlock_all()"); }
                }
                var response = invocation.get(4, TimeUnit.SECONDS);
                assertEquals(200, response.status(), response.body().toString());
                assertEquals(1, markerCount(markerPrefix));
                JsonNode pending = fixture.logs();
                assertEquals(1, pending.path("persistence").path("pendingCount").asInt(), pending.toString());
                assertFalse(pending.path("items").get(0).path("durable").asBoolean(true));
                assertNoIdleTransaction();
                var next = fixture.invoke(markerPrefix + "second", "after-long-sql");
                assertEquals(200, next.status(), next.body().toString());
                assertEquals(2, markerCount(markerPrefix));
                assertNoIdleTransaction();
            }
            awaitDurable(fixture.platform, 2);
        }
        try (var settings = settings(); var restarted = Platform.open(catalog)) {
            assertEquals(2, awaitDurable(restarted, 2).path("items").size());
            assertEquals(2, markerCount(markerPrefix));
        }
    }

    @Test void pendingByteBudgetIsReservedBeforeTheFirstBusinessTransactionFinishes() throws Exception {
        String markerPrefix = "reserved-" + UUID.randomUUID() + "-";
        Path catalog = directory.resolve("byte-catalog");
        try (var settings = settings().set("lingye.result.maxResponseBytes", 65_536)
                .set("lingye.callLog.pendingBytes", 280_000);
             var fixture = new Fixture(catalog, true);
             var executor = Executors.newVirtualThreadPerTaskExecutor(); var blocker = pg.connection()) {
            try (var statement = blocker.createStatement()) { statement.execute("SELECT pg_advisory_lock(" + SQL_LOCK + ")"); }
            try (var channel = FileChannel.open(catalog.resolve("open-calls.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var journalLock = channel.lock()) {
                var invocation = executor.submit(() -> fixture.invoke(markerPrefix + "first", "reserved-first"));
                try {
                    awaitBlockedSql();
                    JsonNode executing = fixture.logs();
                    assertEquals(0, executing.path("persistence").path("pendingCount").asInt(-1), executing.toString());
                    assertEquals(1, executing.path("persistence").path("reservedCount").asInt(-1), executing.toString());
                    var refused = fixture.invoke(markerPrefix + "rejected", "byte-rejected");
                    assertEquals(429, refused.status(), refused.body().toString());
                    assertEquals("CALL_LOG_BUSY", JSON.valueToTree(refused.body()).path("code").asString());
                    assertEquals("byte-rejected", JSON.valueToTree(refused.body()).path("requestId").asString());
                    assertEquals(0, markerCount(markerPrefix), "the first SQL is uncommitted and the refused SQL never starts");
                    assertFalse(invocation.isDone());
                } finally {
                    try (var statement = blocker.createStatement()) { statement.execute("SELECT pg_advisory_unlock_all()"); }
                }
                var accepted = invocation.get(4, TimeUnit.SECONDS);
                assertEquals(200, accepted.status(), accepted.body().toString());
                assertEquals(1, markerCount(markerPrefix));
                JsonNode pending = fixture.logs();
                assertEquals(0, pending.path("persistence").path("reservedCount").asInt(-1), pending.toString());
                assertEquals(1, pending.path("persistence").path("pendingCount").asInt(-1), pending.toString());
                assertNoIdleTransaction();
                var next = fixture.invoke(markerPrefix + "after", "reserved-reused");
                assertEquals(200, next.status(), "the completed small log must return unused reservation bytes: " + next.body());
                assertEquals(2, markerCount(markerPrefix));
            }
            JsonNode durable = awaitDurable(fixture.platform, 2);
            assertEquals(0, durable.path("persistence").path("reservedCount").asInt(-1), durable.toString());
            assertEquals(0, durable.path("persistence").path("droppedCount").asLong());
        }
    }

    @Test void sourceBusySqlTimeoutAndExplicitCancellationReleaseTheReservationForTheNextCall() throws Exception {
        String markerPrefix = "failure-" + UUID.randomUUID() + "-";
        Path catalog = directory.resolve("failure-catalog");
        try (var settings = settings().set("lingye.result.maxResponseBytes", 65_536)
                .set("lingye.callLog.pendingBytes", 280_000);
             var fixture = new Fixture(catalog, true, 2);
             var executor = Executors.newVirtualThreadPerTaskExecutor(); var blocker = pg.connection()) {
            var field = Platform.class.getDeclaredField("sourceAdmission");
            field.setAccessible(true);
            var admission = (SourceAdmission) field.get(fixture.platform);
            fixture.platform.configurePublishedCapacity(1);
            try (var occupied = admission.acquire(fixture.datasource, SourceAdmission.Kind.PUBLISHED,
                    System.nanoTime() + TimeUnit.SECONDS.toNanos(5))) {
                var busy = fixture.invoke(markerPrefix + "source-busy", "failure-source-busy");
                assertEquals(429, busy.status(), busy.body().toString());
                assertEquals("SOURCE_BUSY", JSON.valueToTree(busy.body()).path("code").asString());
                JsonNode logs = fixture.logs();
                assertNoReservations(logs);
                assertEquals(0, logs.path("persistence").path("pendingCount").asInt(-1), logs.toString());
                assertEquals(0, logs.path("persistence").path("pendingBytes").asLong(-1), logs.toString());
                assertEquals(0, logs.path("total").asInt(), "source admission refusal does not enter business SQL or append a log");
                assertEquals(0, markerCount(markerPrefix));
            } finally {
                fixture.platform.configurePublishedCapacity(16);
            }

            try (var channel = FileChannel.open(catalog.resolve("open-calls.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var journalLock = channel.lock()) {
                try (var statement = blocker.createStatement()) { statement.execute("SELECT pg_advisory_lock(" + SQL_LOCK + ")"); }
                try {
                    var timingOut = executor.submit(() -> fixture.invoke(markerPrefix + "timeout", "failure-timeout"));
                    awaitBlockedSql();
                    JsonNode executing = fixture.logs();
                    assertEquals(1, executing.path("persistence").path("reservedCount").asInt(-1), executing.toString());
                    long reservedBytes = executing.path("persistence").path("reservedBytes").asLong();
                    assertTrue(reservedBytes > 3L * 65_536, executing.toString());
                    var timedOut = timingOut.get(5, TimeUnit.SECONDS);
                    assertEquals(504, timedOut.status(), timedOut.body().toString());
                    assertEquals("TIMEOUT", JSON.valueToTree(timedOut.body()).path("code").asString());
                    JsonNode timeoutLogs = fixture.logs();
                    assertNoReservations(timeoutLogs);
                    assertEquals(1, timeoutLogs.path("persistence").path("pendingCount").asInt(-1), timeoutLogs.toString());
                    assertTrue(timeoutLogs.path("persistence").path("pendingBytes").asLong() > 0, timeoutLogs.toString());
                    assertTrue(timeoutLogs.path("persistence").path("pendingBytes").asLong() < reservedBytes,
                            "the failed response must replace its conservative reservation with only actual log bytes");
                    assertEquals("failed", timeoutLogs.path("items").get(0).path("outcome").asString());
                    assertEquals(0, markerCount(markerPrefix), "the SQL timeout rolls back its preceding INSERT");
                    assertNoIdleTransaction();

                    var cancelling = executor.submit(() -> fixture.invoke(markerPrefix + "cancelled", "failure-cancelled"));
                    awaitBlockedSql();
                    assertEquals(1, fixture.logs().path("persistence").path("reservedCount").asInt(-1));
                    cancelObservedBlockedSql();
                    var cancelled = cancelling.get(4, TimeUnit.SECONDS);
                    assertEquals(504, cancelled.status(), cancelled.body().toString());
                    assertEquals("TIMEOUT", JSON.valueToTree(cancelled.body()).path("code").asString());
                    JsonNode cancelledLogs = fixture.logs();
                    assertNoReservations(cancelledLogs);
                    assertEquals(2, cancelledLogs.path("persistence").path("pendingCount").asInt(-1), cancelledLogs.toString());
                    assertTrue(cancelledLogs.path("persistence").path("pendingBytes").asLong() < reservedBytes,
                            "two actual failure logs must leave enough bytes for the next full reservation");
                    for (JsonNode row : cancelledLogs.path("items")) assertEquals("failed", row.path("outcome").asString(), row.toString());
                    assertEquals(0, markerCount(markerPrefix), "explicit PostgreSQL cancellation also rolls back the INSERT");
                    assertNoIdleTransaction();
                } finally {
                    try (var statement = blocker.createStatement()) { statement.execute("SELECT pg_advisory_unlock_all()"); }
                }
                var healthy = fixture.invoke(markerPrefix + "healthy", "failure-recovered");
                assertEquals(200, healthy.status(), "failed calls must return reservation capacity: " + healthy.body());
                assertEquals(1, markerCount(markerPrefix), "only the later healthy call commits");
                assertNoReservations(fixture.logs());
                assertNoIdleTransaction();
            }
            JsonNode durable = awaitDurable(fixture.platform, 3);
            assertNoReservations(durable);
            assertEquals(0, durable.path("persistence").path("pendingBytes").asLong(-1), durable.toString());
            assertEquals(0, durable.path("persistence").path("droppedCount").asLong(), durable.toString());
        }
    }

    private static Settings settings() {
        return new Settings().set("lingye.callLog.appendWaitMs", APPEND_WAIT_MS)
                .set("lingye.callLog.closeWaitMs", 100)
                .set("lingye.callLog.pendingBytes", 160L * 1024 * 1024);
    }

    private static JsonNode awaitDurable(Platform platform, int expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        JsonNode logs;
        do {
            logs = JSON.valueToTree(platform.listCallLogs("", "", "", "200", "0"));
            if (logs.path("persistence").path("durable").asBoolean()
                    && logs.path("persistence").path("pendingCount").asInt(-1) == 0) break;
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        assertEquals(expected, logs.path("total").asInt(), logs.toString());
        assertEquals(0, logs.path("persistence").path("pendingCount").asInt(-1), logs.toString());
        assertTrue(logs.path("persistence").path("durable").asBoolean(), logs.toString());
        return logs;
    }

    private static int markerCount(String prefix) throws Exception {
        try (var connection = pg.connection(); var statement = connection.prepareStatement(
                "SELECT count(*) FROM call_log_admission_markers WHERE id LIKE ?")) {
            statement.setString(1, prefix + "%");
            try (var rows = statement.executeQuery()) { assertTrue(rows.next()); return rows.getInt(1); }
        }
    }

    private static void assertNoIdleTransaction() throws Exception {
        try (var connection = pg.connection(); var statement = connection.createStatement(); var rows = statement.executeQuery(
                "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND state LIKE 'idle in transaction%'")) {
            assertTrue(rows.next());
            assertEquals(0, rows.getInt(1), "pending call-log persistence must not retain a business transaction");
        }
    }

    private static void assertNoReservations(JsonNode logs) {
        assertEquals(0, logs.path("persistence").path("reservedCount").asInt(-1), logs.toString());
        assertEquals(0, logs.path("persistence").path("reservedBytes").asLong(-1), logs.toString());
    }

    private static void cancelObservedBlockedSql() throws Exception {
        // This connection can address only this test's random-port cluster. Require the
        // single observed advisory waiter before sending any cancellation signal.
        try (var connection = pg.connection(); var statement = connection.createStatement()) {
            int pid;
            try (var rows = statement.executeQuery("SELECT pid FROM pg_stat_activity WHERE datname = current_database()"
                    + " AND wait_event = 'advisory' AND query LIKE '%pg_advisory_xact_lock(" + SQL_LOCK + ")%'")) {
                assertTrue(rows.next(), "the owned SQL must still be blocked before explicit cancellation");
                pid = rows.getInt(1);
                assertFalse(rows.next(), "cancel only the one SQL invocation owned by this test");
            }
            try (var cancel = connection.prepareStatement("SELECT pg_cancel_backend(?)")) {
                cancel.setInt(1, pid);
                try (var rows = cancel.executeQuery()) {
                    assertTrue(rows.next());
                    assertTrue(rows.getBoolean(1), "PostgreSQL must acknowledge cancellation of the observed test SQL");
                }
            }
        }
    }

    private static void awaitBlockedSql() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        int blocked;
        do {
            try (Connection connection = pg.connection(); var statement = connection.createStatement(); var rows = statement.executeQuery(
                    "SELECT count(*) FROM pg_stat_activity WHERE wait_event = 'advisory' AND query LIKE '%pg_advisory_xact_lock(" + SQL_LOCK + ")%'")) {
                assertTrue(rows.next()); blocked = rows.getInt(1);
            }
            if (blocked == 1) return;
            Thread.sleep(5);
        } while (System.nanoTime() < deadline);
        fail("the synthetic invocation never reached its PostgreSQL advisory lock; blocked=" + blocked);
    }

    private static final class Fixture implements AutoCloseable {
        final Platform platform;
        final String datasource;

        Fixture(Path catalog, boolean slowSql) {
            this(catalog, slowSql, 10);
        }

        Fixture(Path catalog, boolean slowSql, int timeoutSec) {
            platform = new Platform(catalog, new PgConnectionTester(), new VersionRegistry(catalog.resolve("versions.json")), null);
            var source = JSON.createObjectNode().put("name", "synthetic-call-log").put("host", "127.0.0.1").put("port", pg.port)
                    .put("database", "postgres").put("schema", "public").put("username", "lingye").put("password", "fixture-password");
            assertEquals(true, platform.testConnection(source).get("ok"));
            datasource = (String) platform.createSource(source).get("id");
            String app = (String) platform.createApp(JSON.createObjectNode().put("name", "admission").put("code", "admission")).get("id");
            String sql = "INSERT INTO call_log_admission_markers(id) VALUES (:marker); SELECT :marker AS marker"
                    + (slowSql ? " FROM pg_advisory_xact_lock(" + SQL_LOCK + ")" : "");
            var config = JSON.createObjectNode().put("name", "write-once").put("path", "/write").put("method", "POST")
                    .put("datasourceId", datasource).put("sql", sql).put("timeoutSec", timeoutSec).put("maxAffectedRows", 2);
            config.set("params", JSON.valueToTree(List.of(Map.of("sourceKey", "marker", "name", "marker", "type", "string", "required", true))));
            String endpoint = (String) platform.createEndpoint(app, config).get("id");
            var tested = platform.testEndpoint(app, endpoint, JSON.valueToTree(Map.of("payload", Map.of("marker", "proof-" + UUID.randomUUID()))));
            assertEquals("passed", tested.get("outcome"), tested.toString());
            assertEquals(true, platform.publish(app, endpoint).get("ok"));
        }

        Platform.InvocationResponse invoke(String marker, String requestId) {
            return platform.openHttp("POST", "/api/open/admission/write", JSON.writeValueAsString(Map.of("marker", marker)),
                    null, Map.of(), "127.0.0.1", requestId);
        }

        JsonNode logs() { return JSON.valueToTree(platform.listCallLogs("", "", "", "200", "0")); }
        @Override public void close() { platform.close(); }
    }

    private static final class Settings implements AutoCloseable {
        private final Map<String, String> previous = new LinkedHashMap<>();
        Settings set(String key, long value) {
            if (!previous.containsKey(key)) previous.put(key, System.getProperty(key));
            System.setProperty(key, Long.toString(value));
            return this;
        }
        @Override public void close() {
            previous.forEach((key, value) -> {
                if (value == null) System.clearProperty(key);
                else System.setProperty(key, value);
            });
        }
    }
}
