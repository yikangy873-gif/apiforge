package com.lingye.server.calllog;

import com.lingye.server.contract.Platform;
import com.lingye.server.http.InvocationChannel;
import com.lingye.server.support.IsolatedPostgres;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

/** 正式调用经真实链路写入 call_log：来源入口、真实客户端 IP、User-Agent、traceparent、执行方式与平台错误码。 */
class CallLogDatabaseInvocationTest {
    private static final List<String> PROPERTIES = List.of("lingye.callLog.store", "lingye.callLog.dbUrl", "lingye.callLog.dbUser",
            "lingye.callLog.dbPassword", "lingye.callLog.instance", "lingye.callLog.onBufferFull", "lingye.callLog.spoolMaxBytes",
            "lingye.trustedProxies");
    private final ObjectMapper json = new ObjectMapper();

    @AfterEach void clear() { PROPERTIES.forEach(System::clearProperty); }

    /** 同一 JVM 里其他测试类留下的线程（如文件日志的 lingye-call-log-<uuid>）不算本用例泄漏。 */
    private java.util.Set<Thread> threadsBefore = java.util.Set.of();

    @org.junit.jupiter.api.BeforeEach void rememberThreads() { threadsBefore = java.util.Set.copyOf(Thread.getAllStackTraces().keySet()); }

    /** 每个用例结束后，写库相关的后台线程（发送、缓冲写入、连接池）都必须已退出。 */
    @org.junit.jupiter.api.AfterEach void noCallLogThreadsLeft() throws InterruptedException {
        long deadline = System.nanoTime() + 5_000_000_000L;
        java.util.List<String> alive;
        do {
            alive = Thread.getAllStackTraces().keySet().stream().filter(t -> t.isAlive() && !threadsBefore.contains(t)).map(Thread::getName)
                    .filter(name -> name.startsWith("lingye-call-log")).toList();
            if (alive.isEmpty()) return;
            Thread.sleep(50);
        } while (System.nanoTime() < deadline);
        fail("call-log threads still running: " + alive);
    }

    private static void enable(IsolatedPostgres pg) {
        System.setProperty("lingye.callLog.store", "postgres");
        System.setProperty("lingye.callLog.dbUrl", pg.url());
        System.setProperty("lingye.callLog.dbUser", "lingye");
        System.setProperty("lingye.callLog.dbPassword", "fixture-password");
        System.setProperty("lingye.callLog.instance", "node-a");
        System.setProperty("lingye.trustedProxies", "10.0.0.0/24");
    }

    private String publish(Platform platform) {
        String app = (String) platform.createApp(json.valueToTree(Map.of("name", "日志", "code", "logs"))).get("id");
        ObjectNode body = json.createObjectNode().put("name", "echo").put("path", "/echo").put("method", "POST").put("sql", "")
                .put("responseScript", """
                        class Handler {
                            def invoke(Map params, String currentEnv) {
                                if (params.fail) throw new IllegalArgumentException('参数不对')
                                return [ok: true]
                            }
                        }
                        """);
        String id = (String) platform.createEndpoint(app, body).get("id");
        assertEquals("passed", String.valueOf(platform.testEndpoint(app, id, json.createObjectNode()).get("outcome")));
        assertEquals(Boolean.TRUE, platform.publish(app, id).get("ok"));
        return id;
    }

    @Test void publishedCallsReachTheDatabaseWithRequestFacts(@TempDir Path dir) throws Exception {
        try (IsolatedPostgres pg = new IsolatedPostgres(dir.resolve("pg"))) {
            enable(pg);
            Platform platform = Platform.open(dir.resolve("catalog"));
            try {
                String endpoint = publish(platform);
                Map<String, Object> viaNginx = Map.of("x-forwarded-for", "6.6.6.6, 198.51.100.7", "user-agent", "partner-client/2.1",
                        "traceparent", "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");
                assertEquals(200, platform.openHttp(InvocationChannel.PUBLIC_HTTPS, "POST", "/api/open/logs/echo", "{}", null, viaNginx, "10.0.0.5", "via-nginx").status());
                // 直连地址不在受信名单：伪造的 X-Forwarded-For 无效。
                assertEquals(200, platform.openHttp(InvocationChannel.LOCAL, "POST", "/api/open/logs/echo", "{\"password\":\"secret-1\"}", null,
                        Map.of("x-forwarded-for", "1.1.1.1"), "203.0.113.9", "direct").status());
                assertEquals(400, platform.openHttp(InvocationChannel.LOCAL, "POST", "/api/open/logs/echo", "{\"fail\":true}", null, Map.of(), "127.0.0.1", "failed").status());

                CallLogDatabase database = callLogDatabase(platform);
                assertTrue(database.awaitShipped(Duration.ofSeconds(30)), String.valueOf(database.status()));
                Map<?, ?> persistence = (Map<?, ?>) platform.listCallLogs(null, null, null, "20", "0").get("persistence");
                assertEquals(true, ((Map<?, ?>) persistence.get("database")).get("ready"));

                try (Connection c = pg.connection(); Statement s = c.createStatement(); ResultSet r = s.executeQuery(
                        "SELECT request_id, channel, client_ip, peer_address, user_agent, trace_id, mode, datasource_id, outcome, http_status, "
                                + "error_code, endpoint_id, server_instance, request_bytes FROM call_log.invocation ORDER BY called_at")) {
                    assertTrue(r.next());
                    assertEquals("via-nginx", r.getString(1));
                    assertEquals("public_https", r.getString(2));
                    assertEquals("198.51.100.7", r.getString(3));
                    assertEquals("10.0.0.5", r.getString(4));
                    assertEquals("partner-client/2.1", r.getString(5));
                    assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", r.getString(6));
                    assertEquals("groovy", r.getString(7));
                    assertNull(r.getString(8));
                    assertEquals("success", r.getString(9));
                    assertEquals(200, r.getInt(10));
                    assertNull(r.getString(11));
                    assertEquals(endpoint, r.getString(12));
                    assertEquals("node-a", r.getString(13));
                    assertEquals(2, r.getInt(14));
                    assertTrue(r.next());
                    assertEquals("direct", r.getString(1));
                    assertEquals("local", r.getString(2));
                    assertEquals("203.0.113.9", r.getString(3));
                    assertEquals("203.0.113.9", r.getString(4));
                    assertTrue(r.next());
                    assertEquals("failed", r.getString(1));
                    assertEquals("failed", r.getString(9));
                    assertEquals(400, r.getInt(10));
                    assertEquals("VALIDATION", r.getString(11));
                    assertFalse(r.next());
                }
                // 页面查询读日志库：列表只有摘要，“客户端”显示真实 IP；详情再读脱敏后的报文。
                JsonNode page = json.valueToTree(platform.listCallLogs(null, null, null, "20", "0"));
                assertEquals(3, page.path("total").asInt(), page.toString());
                assertTrue(page.path("range").path("defaulted").asBoolean());
                assertEquals("postgres", page.path("persistence").path("store").asString());
                JsonNode nginxRow = null, directRow = null;
                for (JsonNode item : page.path("items")) {
                    if ("via-nginx".equals(item.path("requestId").asString())) nginxRow = item;
                    if ("direct".equals(item.path("requestId").asString())) directRow = item;
                }
                assertNotNull(nginxRow, page.toString());
                assertEquals("198.51.100.7", nginxRow.path("clientAddress").asString());
                assertEquals("public_https", nginxRow.path("channel").asString());
                assertTrue(nginxRow.path("payloadDeferred").asBoolean());
                assertTrue(nginxRow.path("requestParams").isMissingNode(), "列表不带报文");
                JsonNode detail = json.valueToTree(platform.getCallLog(directRow.path("id").asString(), directRow.path("at").asString(), false));
                assertEquals("***", detail.path("requestParams").path("password").asString(), detail.toString());
                assertTrue(detail.path("responseBody").path("ok").asBoolean(), detail.toString());
                JsonNode byStatus = json.valueToTree(platform.searchCallLogs(new com.lingye.server.contract.CallLogSearch(null, null, null, null, null,
                        null, null, null, null, null, "400", null, null, null, null, null, null, null)));
                assertEquals(1, byStatus.path("total").asInt());
                assertEquals("failed", byStatus.path("items").get(0).path("requestId").asString());
                // 启用日志库后不再写 open-calls.jsonl。
                assertFalse(java.nio.file.Files.exists(dir.resolve("catalog").resolve("open-calls.jsonl")));
            } finally {
                platform.close();
            }
        }
    }

    @Test void rejectModeRefusesCallsOnlyWhileTheBufferIsFull(@TempDir Path dir) throws Exception {
        try (IsolatedPostgres pg = new IsolatedPostgres(dir.resolve("pg"))) {
            enable(pg);
            System.setProperty("lingye.callLog.onBufferFull", "reject");
            System.setProperty("lingye.callLog.spoolMaxBytes", String.valueOf(1 << 20));
            Platform platform = Platform.open(dir.resolve("catalog"));
            try {
                publish(platform);
                assertEquals(200, platform.openHttp(InvocationChannel.LOCAL, "POST", "/api/open/logs/echo", "{}", null, Map.of(), "127.0.0.1", "ok").status());
                CallLogDatabase database = callLogDatabase(platform);
                assertTrue(database.awaitShipped(Duration.ofSeconds(30)));
                pg.stop();
                String big = "{\"pad\":\"" + "x".repeat(200_000) + "\"}";
                int status = 200;
                for (int i = 0; i < 20 && status == 200; i++)
                    status = platform.openHttp(InvocationChannel.LOCAL, "POST", "/api/open/logs/echo", big, null, Map.of(), "127.0.0.1", "fill-" + i).status();
                assertEquals(429, status);
                var refused = platform.openHttp(InvocationChannel.LOCAL, "POST", "/api/open/logs/echo", "{}", null, Map.of(), "127.0.0.1", "refused");
                assertEquals(429, refused.status());
                assertEquals("CALL_LOG_BUSY", json.valueToTree(refused.body()).path("code").asString());
                pg.start();
                assertTrue(database.awaitShipped(Duration.ofSeconds(60)), String.valueOf(database.status()));
                assertEquals(200, platform.openHttp(InvocationChannel.LOCAL, "POST", "/api/open/logs/echo", "{}", null, Map.of(), "127.0.0.1", "again").status());
            } finally {
                platform.close();
            }
        }
    }

    @Test void replaysAreLoggedAndRejectionsAreCounted(@TempDir Path dir) throws Exception {
        try (IsolatedPostgres pg = new IsolatedPostgres(dir.resolve("pg"))) {
            enable(pg);
            Platform platform = Platform.open(dir.resolve("catalog"));
            try {
                String endpoint = publish(platform);
                Map<String, Object> keyed = Map.of("idempotency-key", "order-key-0001");
                var first = platform.openHttp(InvocationChannel.LOCAL, "POST", "/api/open/logs/echo", "{\"n\":1}", null, keyed, "127.0.0.1", "first");
                var replay = platform.openHttp(InvocationChannel.LOCAL, "POST", "/api/open/logs/echo", "{\"n\":1}", null, keyed, "127.0.0.1", "replay");
                assertEquals(200, first.status());
                assertEquals(200, replay.status());
                // 拒绝不逐条记录：不存在、方法不对、协议不符（接口只发布了 HTTPS）、幂等冲突。
                assertEquals(404, platform.openHttp(InvocationChannel.LOCAL, "POST", "/api/open/logs/missing", "{}", null, Map.of(), "127.0.0.1", "nf").status());
                assertEquals(405, platform.openHttp(InvocationChannel.LOCAL, "GET", "/api/open/logs/echo", null, null, Map.of(), "127.0.0.1", "wm").status());
                assertEquals(404, platform.openHttp(InvocationChannel.PUBLIC_HTTP, "POST", "/api/open/logs/echo", "{}", null, Map.of(), "127.0.0.1", "pm").status());
                assertEquals(409, platform.openHttp(InvocationChannel.LOCAL, "POST", "/api/open/logs/echo", "{\"n\":2}", null, keyed, "127.0.0.1", "conflict").status());

                CallLogDatabase database = callLogDatabase(platform);
                assertTrue(database.awaitShipped(Duration.ofSeconds(30)), String.valueOf(database.status()));
                database.flushRejectionsNow();
                try (Connection c = pg.connection(); Statement s = c.createStatement()) {
                    try (ResultSet r = s.executeQuery("SELECT request_id, replayed, idempotency_key_hash, http_status, endpoint_id "
                            + "FROM call_log.invocation ORDER BY called_at")) {
                        assertTrue(r.next());
                        assertEquals("first", r.getString(1));
                        assertFalse(r.getBoolean(2));
                        String hash = r.getString(3);
                        assertEquals(64, hash.length(), "存幂等键的 SHA-256，不存原值");
                        assertFalse(hash.contains("order-key"));
                        assertTrue(r.next());
                        assertEquals("replay", r.getString(1));
                        assertTrue(r.getBoolean(2), "重放补记一条并标明");
                        assertEquals(hash, r.getString(3), "与第一次调用按幂等键对上");
                        assertEquals(200, r.getInt(4));
                        assertEquals(endpoint, r.getString(5));
                        assertFalse(r.next(), "拒绝不写调用日志");
                    }
                    Map<String, Long> counts = new java.util.HashMap<>();
                    try (ResultSet r = s.executeQuery("SELECT channel || '/' || reason || '/' || endpoint_id, sum(count) FROM call_log.rejection_minute GROUP BY 1")) {
                        while (r.next()) counts.put(r.getString(1), r.getLong(2));
                    }
                    assertEquals(Map.of("local/NOT_FOUND/", 1L, "local/METHOD_NOT_ALLOWED/" + endpoint, 1L,
                            "public_http/PROTOCOL_MISMATCH/", 1L, "local/IDEMPOTENCY_CONFLICT/", 1L), counts);
                }
                // 页面查询也带回重放标记与幂等键摘要。
                JsonNode replayRow = json.valueToTree(platform.searchCallLogs(new com.lingye.server.contract.CallLogSearch(null, null, null, null, null,
                        null, null, null, null, null, null, null, null, null, "replay", null, null, null))).path("items").get(0);
                assertTrue(replayRow.path("replayed").asBoolean(), replayRow.toString());
                assertEquals(64, replayRow.path("idempotencyKeyHash").asString().length(), replayRow.toString());
                Map<?, ?> stats = platform.callLogStats(null, null);
                assertEquals(4L, ((Number) ((Map<?, ?>) stats.get("rejections")).get("total")).longValue());
            } finally {
                platform.close();
            }
        }
    }

    private static CallLogDatabase callLogDatabase(Platform platform) throws Exception {
        var servicesField = Platform.class.getDeclaredField("services");
        servicesField.setAccessible(true);
        Object services = servicesField.get(platform);
        var field = services.getClass().getDeclaredField("callLogDatabase");
        field.setAccessible(true);
        return (CallLogDatabase) field.get(services);
    }
}
