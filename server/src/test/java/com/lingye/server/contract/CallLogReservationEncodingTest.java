package com.lingye.server.contract;

import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.sql.SqlSession;
import com.lingye.server.store.DurableCallLogStore;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class CallLogReservationEncodingTest {
    @TempDir Path dir;
    private final ObjectMapper json = new ObjectMapper();

    @Test void capacityRefusalKeepsItsCodeWhenThePublishedEndpointHasAFailureTemplate() throws Exception {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        try (var platform = new Platform(dir, request -> ConnectionTester.Probe.ok("16", 16, true), new VersionRegistry(dir.resolve("versions.json")),
                (source, secrets, timeout) -> new SqlSession() {
                    public void begin(int seconds) {}
                    public QueryResult execute(String sql, List<Object> values, int seconds, int maxRows) {
                        calls.incrementAndGet(); return new QueryResult(List.of("n"), List.of(List.of(1)), -1, true);
                    }
                    public void commit() {}
                    public boolean rollback() { return true; }
                    public void close() {}
                })) {
            String app = (String) platform.createApp(json.readTree("{\"name\":\"template\",\"code\":\"template\"}")).get("id");
            var source = json.readTree("{\"name\":\"synthetic\",\"host\":\"127.0.0.1\",\"database\":\"postgres\",\"schema\":\"public\",\"username\":\"lingye\",\"password\":\"fixture\"}");
            platform.testConnection(source);
            String ds = (String) platform.createSource(source).get("id");
            String ep = (String) platform.createEndpoint(app, json.valueToTree(Map.of("name", "response", "path", "/response", "method", "GET", "datasourceId", ds, "sql", "SELECT 1 AS n", "responseTemplate", "{\"code\":\"business\",\"message\":\"business\",\"data\":{{payload}}}"))).get("id");
            assertEquals("passed", platform.testEndpoint(app, ep, json.createObjectNode()).get("outcome"));
            assertEquals(true, platform.publish(app, ep).get("ok"));
            var field = Platform.class.getDeclaredField("callLogs"); field.setAccessible(true);
            var store = (DurableCallLogStore) field.get(platform);
            int before = calls.get();
            try (var full = store.reserve(((Number) store.status().get("pendingByteLimit")).longValue())) {
                assertNotNull(full);
                var refused = platform.openHttp("GET", "/api/open/template/response", "", null, Map.of(), "local", "template-busy");
                assertEquals(429, refused.status());
                var response = json.valueToTree(refused.body());
                assertEquals("CALL_LOG_BUSY", response.path("code").asString());
                assertEquals("template-busy", response.path("requestId").asString());
                assertEquals(before, calls.get(), "capacity refusal is before SQL");
                assertEquals(0, platform.listCallLogs("", "", "", "50", "0").get("total"));
            }
        }
    }

    @Test void aReservedLegalResponseStillFitsWhenMaskingExpandsAndStructuredCodeIsDuplicated() throws Exception {
        assertReservationFits(Map.of("code", Collections.nCopies(10_000, Map.of("pwd", 0, "pwd0", 0, "pwd1", 0))), true);
    }

    @Test void aReservedLegalResponseStillFitsWhenListCodeAddsSpacesDuringStringification() throws Exception {
        assertReservationFits(Map.of("code", Collections.nCopies(90_000, 0)), false);
    }

    private void assertReservationFits(Map<String, ?> body, boolean sensitiveFields) throws Exception {
        String previous = System.getProperty("lingye.result.maxResponseBytes");
        System.setProperty("lingye.result.maxResponseBytes", Integer.toString(json.writeValueAsBytes(body).length));
        var block = new AtomicBoolean(); var executing = new CountDownLatch(1); var release = new CountDownLatch(1);
        try (var platform = new Platform(dir, request -> ConnectionTester.Probe.ok("16", 16, true), new VersionRegistry(dir.resolve("versions.json")),
                (source, secrets, timeout) -> new SqlSession() {
                    public void begin(int seconds) {}
                    public QueryResult execute(String sql, List<Object> values, int seconds, int maxRows) {
                        if (block.get()) {
                            executing.countDown();
                            try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IllegalStateException(interrupted); }
                        }
                        return new QueryResult(List.of("code"), List.of(List.of(body.get("code"))), -1, true);
                    }
                    public void commit() {}
                    public boolean rollback() { return true; }
                    public void close() {}
                }); var pool = Executors.newSingleThreadExecutor()) {
            String app = (String) platform.createApp(json.readTree("{\"name\":\"encoding\",\"code\":\"encoding\"}")).get("id");
            var source = json.readTree("{\"name\":\"synthetic\",\"host\":\"127.0.0.1\",\"database\":\"postgres\",\"schema\":\"public\",\"username\":\"lingye\",\"password\":\"fixture\"}");
            platform.testConnection(source);
            String ds = (String) platform.createSource(source).get("id");
            String ep = (String) platform.createEndpoint(app, json.valueToTree(Map.of("name", "response", "path", "/response", "method", "GET", "datasourceId", ds, "sql", "SELECT 1 AS n", "responseShape", "object"))).get("id");
            assertEquals("passed", platform.testEndpoint(app, ep, json.createObjectNode()).get("outcome"));
            assertEquals(true, platform.publish(app, ep).get("ok"));
            var field = Platform.class.getDeclaredField("callLogs"); field.setAccessible(true);
            var store = (DurableCallLogStore) field.get(platform);
            block.set(true);
            var invocation = pool.submit(() -> platform.openHttp("GET", "/api/open/encoding/response", "", null, Map.of(), "local", "encoding-reservation"));
            try {
                assertTrue(executing.await(3, TimeUnit.SECONDS));
                long remaining = ((Number) store.status().get("pendingByteLimit")).longValue() - ((Number) store.status().get("reservedBytes")).longValue();
                try (var otherExecutingRequest = store.reserve(remaining)) {
                    assertNotNull(otherExecutingRequest, "another executing request may reserve all remaining bytes");
                    release.countDown();
                    var response = invocation.get(5, TimeUnit.SECONDS);
                    assertEquals(200, response.status());
                    assertEquals(json.valueToTree(body), json.valueToTree(response.body()));
                    var logs = json.valueToTree(platform.listCallLogs("", "", "", "50", "0"));
                    assertEquals(1, logs.path("total").asInt(), "a legal admitted response must fit its reservation without needing another request's bytes");
                    assertEquals(0, logs.path("persistence").path("droppedCount").asLong());
                    var row = logs.path("items").get(0);
                    if (sensitiveFields) {
                        assertEquals("***", row.path("responseBody").path("code").get(0).path("pwd").asString());
                        assertEquals(10_000, row.path("responseBody").path("code").size());
                    } else {
                        assertEquals(0, row.path("responseBody").path("code").get(0).asInt(-1));
                        assertEquals(90_000, row.path("responseBody").path("code").size());
                    }
                    assertTrue(row.path("resultCode").asString().length() > 200_000, "the existing full code field is preserved");
                }
            } finally { release.countDown(); }
        } finally {
            if (previous == null) System.clearProperty("lingye.result.maxResponseBytes"); else System.setProperty("lingye.result.maxResponseBytes", previous);
        }
    }
}
