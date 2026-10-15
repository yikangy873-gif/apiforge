package com.lingye.server.contract;

import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.sql.SqlSession;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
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
}
