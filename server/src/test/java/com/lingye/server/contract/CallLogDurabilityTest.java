package com.lingye.server.contract;

import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.sql.SqlSession;
import com.lingye.server.store.DurableCallLogStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class CallLogDurabilityTest {
    private final ObjectMapper json = new ObjectMapper();
    @TempDir Path dir;

    @Test void failedLogWriteIsVisibleWithoutChangingCommittedResultAndCanRecover() throws Exception {
        Files.createDirectory(dir.resolve("open-calls.jsonl"));
        try (Platform platform = platform()) {
            publish(platform);
            var response = platform.openHttp("GET", "/api/open/durable/query", "", null, Map.of(), "local", "durability-request");
            assertEquals(200, response.status());
            var degraded = json.valueToTree(platform.listCallLogs("", "", "", "50", "0"));
            assertTrue(degraded.has("persistence"), degraded.toString());
            assertFalse(degraded.path("persistence").path("durable").asBoolean(true));
            assertEquals(1, degraded.path("persistence").path("pendingCount").asInt());
            assertFalse(degraded.path("items").get(0).path("durable").asBoolean(true));
            assertEquals("durability-request", degraded.path("items").get(0).path("requestId").asString());
            Files.delete(dir.resolve("open-calls.jsonl"));
            var recovered = json.valueToTree(platform.listCallLogs("", "", "", "50", "0"));
            assertTrue(recovered.path("persistence").path("durable").asBoolean());
            assertEquals(0, recovered.path("persistence").path("pendingCount").asInt(-1));
        }
        try (Platform restored = platform()) {
            var logs = json.valueToTree(restored.listCallLogs("", "", "", "50", "0"));
            assertEquals(1, logs.path("total").asInt());
            assertEquals("durability-request", logs.path("items").get(0).path("requestId").asString());
            assertTrue(logs.path("items").get(0).path("durable").asBoolean());
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void journalFaultStillServesPublishedCallsUntilThePendingBudgetIsFull() throws Exception {
        String previousFree = System.getProperty("lingye.callLog.minFreeBytes");
        System.setProperty("lingye.callLog.minFreeBytes", "0");
        var calls = new AtomicInteger();
        try {
            Files.createDirectory(dir.resolve("open-calls.jsonl"));
            try (Platform platform = countingPlatform(calls)) {
                publish(platform);
                int baseline = calls.get();
                var accepted = platform.openHttp("GET", "/api/open/durable/query", "", null, Map.of(), "local", "journal-fault-accepted");
                assertEquals(200, accepted.status());
                assertEquals(baseline + 1, calls.get());
                var pending = json.valueToTree(platform.listCallLogs("", "", "", "50", "0"));
                assertEquals(1, pending.path("persistence").path("pendingCount").asInt());
                assertEquals("", pending.path("persistence").path("storagePressureReason").asString());
                assertFalse(pending.path("persistence").path("storagePressure").asBoolean());
                assertFalse(pending.path("persistence").path("storageSampledAt").asString().isBlank());
                assertTrue(pending.path("persistence").path("usableSpaceBytes").asLong() > 0);
                var field = Platform.class.getDeclaredField("callLogs");
                field.setAccessible(true);
                var store = (DurableCallLogStore) field.get(platform);
                int limit = ((Number) store.status().get("pendingLimit")).intValue();
                while (((Number) store.status().get("pendingCount")).intValue() < limit) {
                    int before = ((Number) store.status().get("pendingCount")).intValue();
                    assertFalse(store.append(Map.of("id", "fill-" + before)));
                    assertEquals(before + 1, ((Number) store.status().get("pendingCount")).intValue());
                }
                var refused = platform.openHttp("GET", "/api/open/durable/query", "", null, Map.of(), "local", "journal-fault-full");
                assertEquals(429, refused.status());
                assertEquals("CALL_LOG_BUSY", json.valueToTree(refused.body()).path("code").asString());
                assertEquals(baseline + 1, calls.get(), "a full pending budget is refused before SQL");
                var full = json.valueToTree(platform.listCallLogs("", "", "", "200", "0"));
                assertEquals(limit, full.path("persistence").path("pendingCount").asInt());
                assertEquals("", full.path("persistence").path("storagePressureReason").asString());
            }
        } finally {
            if (previousFree == null) System.clearProperty("lingye.callLog.minFreeBytes");
            else System.setProperty("lingye.callLog.minFreeBytes", previousFree);
        }
    }

    private void publish(Platform platform) {
        String app = (String) platform.createApp(json.readTree("{\"name\":\"durable\",\"code\":\"durable\"}")).get("id");
        var source = json.readTree("{\"name\":\"probe\",\"host\":\"127.0.0.1\",\"database\":\"postgres\",\"schema\":\"public\",\"username\":\"lingye\",\"password\":\"fixture-password\"}");
        platform.testConnection(source);
        String ds = (String) platform.createSource(source).get("id");
        String ep = (String) platform.createEndpoint(app, json.valueToTree(Map.of("name", "query", "path", "/query", "method", "GET", "datasourceId", ds, "sql", "SELECT 1 AS n"))).get("id");
        platform.testEndpoint(app, ep, json.createObjectNode());
        assertEquals(true, platform.publish(app, ep).get("ok"));
    }

    private Platform platform() {
        return new Platform(dir, request -> ConnectionTester.Probe.ok("16",16,true), new VersionRegistry(dir.resolve("versions.json")),
                (source, secrets, timeout) -> new SqlSession() {
                    public void begin(int seconds) {}
                    public QueryResult execute(String sql, List<Object> values, int seconds, int maxRows) { return new QueryResult(List.of("n"), List.of(List.of(1)), -1, true); }
                    public void commit() {}
                    public boolean rollback() { return true; }
                    public void close() {}
                });
    }

    private Platform countingPlatform(AtomicInteger calls) {
        return new Platform(dir, request -> ConnectionTester.Probe.ok("16",16,true), new VersionRegistry(dir.resolve("versions.json")),
                (source, secrets, timeout) -> new SqlSession() {
                    public void begin(int seconds) {}
                    public QueryResult execute(String sql, List<Object> values, int seconds, int maxRows) {
                        calls.incrementAndGet();
                        return new QueryResult(List.of("n"), List.of(List.of(1)), -1, true);
                    }
                    public void commit() {}
                    public boolean rollback() { return true; }
                    public void close() {}
                });
    }
}
