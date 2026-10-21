package com.lingye.server.contract;

import com.lingye.server.cache.InMemoryPublishedRouteCacheStore;
import com.lingye.server.cache.PublishedRouteCache;
import com.lingye.server.cache.PublishedRouteCacheConfig;
import com.lingye.server.datasource.SecretBox;
import com.lingye.server.http.InvocationChannel;
import com.lingye.server.support.IsolatedPostgres;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

/** 路由缓存里的旧载荷没有 transport 时按 https 放行，并且不把缓存标成失效。 */
class TransportRedisCacheTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void oldCachePayloadWithoutTransportActsAsHttps(@TempDir Path dir) throws Exception {
        Path data = dir.resolve("catalog");
        Files.createDirectories(data);
        var store = new InMemoryPublishedRouteCacheStore();
        var config = new PublishedRouteCacheConfig(PublishedRouteCacheConfig.Mode.REDIS, "redis://127.0.0.1:1", "transport:",
                Duration.ZERO, Duration.ofMillis(200), Duration.ofSeconds(2), Duration.ZERO, Duration.ZERO,
                50, Duration.ofSeconds(60), 16, Duration.ofHours(1));
        SecretBox secrets = SecretBox.load(data);
        Platform.routeCacheOverride.set(new PublishedRouteCache(config, secrets, json, store));
        try (IsolatedPostgres pg = new IsolatedPostgres(dir.resolve("pg"));
             Platform platform = Platform.openPostgres(data, "jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres", "lingye", "fixture-password")) {
            assertNotEquals(16332, pg.port);
            awaitHealthy(platform);
            String app = (String) platform.createApp(json.valueToTree(Map.of("name", "cache", "code", "cache"))).get("id");
            ObjectNode body = json.createObjectNode().put("name", "echo").put("path", "/echo").put("method", "POST")
                    .put("sql", "").put("responseScript", "return [ok: true]").put("transport", "http");
            String id = (String) platform.createEndpoint(app, body).get("id");
            assertEquals("passed", String.valueOf(platform.testEndpoint(app, id, json.createObjectNode()).get("outcome")));
            assertEquals(Boolean.TRUE, platform.publish(app, id).get("ok"));
            awaitHealthy(platform);
            var before = platform.openHttp(InvocationChannel.PUBLIC_HTTP, "POST", "/api/open/cache/echo", "{}", null, Map.of(), "127.0.0.1", "cache-before");
            assertEquals(200, before.status(), String.valueOf(before.body()));
            assertTrue(stripTransport(store, secrets), "cached route payload should contain transport before the old-payload simulation");
            long logs = ((Number) platform.listCallLogs(null, null, null, "20", "0").get("total")).longValue();
            var hidden = platform.openHttp(InvocationChannel.PUBLIC_HTTP, "POST", "/api/open/cache/echo", "{\"n\":1}", null,
                    Map.of("Idempotency-Key", "cache-key-0001"), "127.0.0.1", "cache-hidden");
            assertEquals(400, hidden.status(), String.valueOf(hidden.body()));
            assertEquals("VALIDATION", json.valueToTree(hidden.body()).path("code").asString());
            assertEquals("没有这个接口", json.valueToTree(hidden.body()).path("message").asString());
            assertEquals(logs, ((Number) platform.listCallLogs(null, null, null, "20", "0").get("total")).longValue());
            assertEquals("not_found", String.valueOf(platform.invocationStatus(json.valueToTree(Map.of(
                    "method", "POST", "path", "/api/open/cache/echo", "key", "cache-key-0001")), Map.of()).get("state")));
            var allowed = platform.openHttp(InvocationChannel.PUBLIC_HTTPS, "POST", "/api/open/cache/echo", "{}", null, Map.of(), "127.0.0.1", "cache-https");
            assertEquals(200, allowed.status(), String.valueOf(allowed.body()));
            Map<String, Object> status = platform.publishedRouteCacheStatus();
            assertEquals(Boolean.TRUE, status.get("healthy"), status.toString());
            assertEquals(Boolean.FALSE, status.get("recoveryPending"), status.toString());
        } finally {
            Platform.routeCacheOverride.remove();
        }
    }

    private boolean stripTransport(InMemoryPublishedRouteCacheStore store, SecretBox secrets) throws Exception {
        boolean stripped = false;
        var page = store.scan("transport:*", "0", 200);
        for (String key : page.keys()) {
            String raw = store.get(key).orElse(null);
            if (raw == null) continue;
            String plain;
            try { plain = secrets.decrypt(raw); }
            catch (RuntimeException error) { continue; }
            JsonNode node = json.readTree(plain);
            if (!node.isObject() || node.path("schema").asInt(-1) != 1 || !plain.contains("\"transport\"")) continue;
            strip(node);
            store.put(key, secrets.encrypt(json.writeValueAsString(node)), Duration.ZERO);
            stripped = true;
        }
        return stripped;
    }

    private static void strip(JsonNode node) {
        if (node instanceof ObjectNode object) {
            object.remove("transport");
            object.properties().forEach(entry -> strip(entry.getValue()));
        } else if (node != null && node.isArray()) node.forEach(TransportRedisCacheTest::strip);
    }

    private static void awaitHealthy(Platform platform) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        Map<String, Object> status = Map.of();
        while (System.nanoTime() < deadline) {
            status = platform.publishedRouteCacheStatus();
            if (Boolean.TRUE.equals(status.get("healthy"))) return;
            Thread.sleep(20);
        }
        fail(status.toString());
    }
}
