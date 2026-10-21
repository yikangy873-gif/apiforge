package com.lingye.server.contract;

import com.lingye.server.support.TestServer;
import static org.junit.jupiter.api.Assertions.*;
import com.lingye.server.bootstrap.LingyeApplication;
import com.lingye.server.cache.InMemoryPublishedRouteCacheStore;
import com.lingye.server.cache.PublishedRouteCache;
import com.lingye.server.cache.PublishedRouteCacheConfig;
import com.lingye.server.datasource.SecretBox;
import com.lingye.server.support.IsolatedPostgres;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/** Pre-execution rejections must not permanently occupy an idempotency key. */
class IdempotencyRejectionHttpTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void unpublishedPathAndExecutedErrorStayOnTheOriginalContract(@TempDir Path dir) throws Exception {
        Path data = dir.resolve("catalog");
        try (var pg = new IsolatedPostgres(dir.resolve("pg"));
             var platform = Platform.open(data);
             var server = new TestServer(platform);
             var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()) {
            assertNotEquals(16332, pg.port);
            int mainPort = server.start(0);
            try (var boot = SpringApplication.run(LingyeApplication.class,
                    "--server.port=0", "--server.address=127.0.0.1", "--spring.main.banner-mode=off",
                    "--lingye.data=" + data, "--spring.flyway.enabled=false",
                    "--spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")) {
                int bootPort = ((WebServerApplicationContext) boot).getWebServer().getPort();
                String missing = "/api/open/rel/ok";
                var mainMissing = send(http, mainPort, "POST", missing, "release-key-0001", "{}");
                assertEquals(400, mainMissing.statusCode(), mainMissing.body());
                assertEquals("VALIDATION", json.readTree(mainMissing.body()).path("code").asString());
                assertEquals("没有这个接口", json.readTree(mainMissing.body()).path("message").asString());
                assertEquals("not_found", status(http, mainPort, "POST", missing, "release-key-0001").path("state").asString());
                var bootMissing = send(http, bootPort, "POST", missing, "release-key-0001", "{}");
                assertEquals(400, bootMissing.statusCode(), bootMissing.body());
                assertEquals("没有这个接口", json.readTree(bootMissing.body()).path("message").asString());
                assertEquals("not_found", status(http, bootPort, "POST", missing, "release-key-0001").path("state").asString());

                publish(platform, pg, "rel", "/ok", "SELECT 1 AS n", List.of(), json.createObjectNode());
                var executed = send(http, mainPort, "POST", missing, "release-key-0001", "{}");
                assertEquals(200, executed.statusCode(), executed.body());
                var replay = send(http, bootPort, "POST", missing, "release-key-0001", "{}");
                assertEquals(executed.statusCode(), replay.statusCode());
                assertEquals(executed.body(), replay.body());

                publish(platform, pg, "rel", "/boom", "SELECT 1 / :n::int AS n",
                        List.of(Map.of("sourceKey", "n", "name", "n", "type", "integer", "required", true)),
                        json.createObjectNode().set("payload", json.createObjectNode().put("n", 1)));
                var failed = send(http, mainPort, "POST", "/api/open/rel/boom", "boom-key-00001", "{\"n\":0}");
                assertEquals(500, failed.statusCode(), failed.body());
                long total = ((Number) platform.listCallLogs(null, null, null, "20", "0").get("total")).longValue();
                var failedReplay = send(http, bootPort, "POST", "/api/open/rel/boom", "boom-key-00001", "{\"n\":0}");
                assertEquals(failed.statusCode(), failedReplay.statusCode());
                assertEquals(json.readTree(failed.body()), json.readTree(failedReplay.body()));
                assertEquals(total, ((Number) platform.listCallLogs(null, null, null, "20", "0").get("total")).longValue());
            }
        }
    }

    @Test void cacheFenceRejectionReleasesTheKey(@TempDir Path dir) throws Exception {
        Path data = dir.resolve("catalog");
        Files.createDirectories(data);
        var store = new InMemoryPublishedRouteCacheStore();
        var config = new PublishedRouteCacheConfig(PublishedRouteCacheConfig.Mode.REDIS, "redis://127.0.0.1:1", "idem-release:",
                Duration.ZERO, Duration.ofMillis(200), Duration.ofSeconds(2), Duration.ZERO, Duration.ZERO,
                50, Duration.ofSeconds(60), 16, Duration.ofHours(1));
        var cache = new PublishedRouteCache(config, SecretBox.load(data), json, store);
        Platform.routeCacheOverride.set(cache);
        try (var pg = new IsolatedPostgres(dir.resolve("pg"));
             var platform = Platform.openPostgres(data, "jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres", "lingye", "fixture-password");
             var server = new TestServer(platform);
             var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()) {
            assertNotEquals(16332, pg.port);
            awaitHealthy(platform);
            publish(platform, pg, "cache", "/ok", "SELECT 1 AS n", List.of(), json.createObjectNode());
            awaitHealthy(platform);
            store.put("idem-release:sync-fence", "held", Duration.ZERO);
            int port = server.start(0);
            var rejected = send(http, port, "POST", "/api/open/cache/ok", "cache-key-0001", "{}");
            assertEquals(503, rejected.statusCode(), rejected.body());
            assertEquals("ROUTE_CACHE_UNAVAILABLE", json.readTree(rejected.body()).path("code").asString());
            assertEquals("not_found", status(http, port, "POST", "/api/open/cache/ok", "cache-key-0001").path("state").asString());
            store.delete("idem-release:sync-fence");
            var executed = send(http, port, "POST", "/api/open/cache/ok", "cache-key-0001", "{}");
            assertEquals(200, executed.statusCode(), executed.body());
        } finally {
            Platform.routeCacheOverride.remove();
        }
    }

    private void publish(Platform platform, IsolatedPostgres pg, String code, String path, String sql, List<Map<String, Object>> params, ObjectNode testBody) {
        if (platform.listSources().isEmpty()) {
            var source = json.valueToTree(Map.of("name", "fixture", "host", "127.0.0.1", "port", pg.port,
                    "database", "postgres", "schema", "public", "username", "lingye", "password", "fixture-password"));
            assertEquals(true, platform.testConnection(source).get("ok"), source.toString());
            platform.createSource(source);
        }
        String sourceId = (String) platform.listSources().getFirst().get("id");
        String appId = platform.listApps().stream().filter(app -> code.equals(app.get("code"))).map(app -> (String) app.get("id")).findFirst().orElseGet(() ->
                (String) platform.createApp(json.valueToTree(Map.of("name", code, "code", code))).get("id"));
        var config = json.createObjectNode().put("name", path.replace("/", "")).put("method", "POST").put("path", path)
                .put("pathMode", "prefixed").put("datasourceId", sourceId).put("sql", sql);
        config.set("params", json.valueToTree(params));
        String id = (String) platform.createEndpoint(appId, config).get("id");
        var tested = platform.testEndpoint(appId, id, testBody);
        assertEquals("passed", tested.get("outcome"), tested.toString());
        var published = platform.publish(appId, id);
        assertEquals(true, published.get("ok"), published.toString());
    }

    private HttpResponse<String> send(HttpClient http, int port, String method, String path, String key, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json").header("Idempotency-Key", key)
                .method(method, HttpRequest.BodyPublishers.ofString(body)).build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private tools.jackson.databind.JsonNode status(HttpClient http, int port, String method, String path, String key) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/admin/invocations/status"))
                .header("Content-Type", "application/json").timeout(Duration.ofSeconds(5))
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("method", method, "path", path, "key", key))))
                .build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        return json.readTree(response.body());
    }

    private static void awaitHealthy(Platform platform) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        Map<String, Object> status = Map.of();
        while (System.nanoTime() < deadline) {
            status = platform.publishedRouteCacheStatus();
            if (Boolean.TRUE.equals(status.get("healthy"))) return;
            Thread.sleep(20);
        }
        fail(String.valueOf(status));
    }
}
