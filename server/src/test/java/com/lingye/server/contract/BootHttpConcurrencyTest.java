package com.lingye.server.contract;

import com.lingye.server.bootstrap.LingyeApplication;
import com.lingye.server.support.IsolatedPostgres;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import tools.jackson.databind.ObjectMapper;
import static com.lingye.server.support.PermitRelease.afterRelease;
import static org.junit.jupiter.api.Assertions.*;

class BootHttpConcurrencyTest {
    @TempDir Path dir;
    final ObjectMapper json = new ObjectMapper();
    final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    @Test void incompleteBodyTimesOutAndOverloadDoesNotDrainRejectedBodies() throws Exception {
        try (var pg = new IsolatedPostgres(dir);
             var boot = SpringApplication.run(LingyeApplication.class,
                     "--server.port=0", "--server.address=127.0.0.1", "--spring.main.banner-mode=off",
                     "--lingye.data=" + dir.resolve("transport").toAbsolutePath(),
                     "--spring.datasource.url=jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres",
                     "--spring.datasource.username=lingye", "--spring.datasource.password=fixture-password",
                     "--spring.flyway.enabled=false", "--lingye.http.management-limit=1",
                     "--lingye.http.read-timeout-seconds=1")) {
            int port = ((WebServerApplicationContext) boot).getWebServer().getPort();
            try (var first = incompleteBody(port)) {
                Thread.sleep(100);
                try (var rejected = incompleteBody(port)) {
                    rejected.setSoTimeout(700);
                    String response = new String(rejected.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                    assertTrue(response.startsWith("HTTP/1.1 429"), response);
                    assertTrue(response.contains("MANAGEMENT_BUSY"), response);
                    assertTrue(response.contains("transport-boot"), response);
                }
                first.setSoTimeout(4000);
                first.getInputStream().readAllBytes(); // incomplete admitted body must release its permit
                assertEquals(200, afterRelease(() -> prompt(call(port, "/api/apps", "GET", null))).statusCode());
            }
        }
    }

    private static java.net.Socket incompleteBody(int port) throws Exception {
        var socket = new java.net.Socket("127.0.0.1", port);
        socket.getOutputStream().write(("POST /api/apps HTTP/1.1\r\nHost: localhost\r\nX-Request-Id: transport-boot\r\n"
                + "Content-Type: application/json\r\nContent-Length: 32\r\nConnection: close\r\n\r\n{")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        socket.getOutputStream().flush();
        return socket;
    }

    @Test void customAndPrefixedPublishedCallsShareBoundedCapacityWithoutBlockingManagementOrTests() throws Exception {
        try (var pg = new IsolatedPostgres(dir); var platform = Platform.open(dir.resolve("catalog"))) {
            var source = json.valueToTree(Map.of("name", "pg", "dbType", "postgresql", "host", "127.0.0.1", "port", pg.port,
                    "database", "postgres", "schema", "public", "username", "lingye", "password", "fixture-password"));
            assertEquals(true, platform.testConnection(source).get("ok"));
            String ds = (String) platform.createSource(source).get("id");
            String app = (String) platform.createApp(json.valueToTree(Map.of("name", "isolated", "code", "isolation"))).get("id");
            String endpoint = publish(platform, app, ds, "/partner/slow", "custom");
            publish(platform, app, ds, "/prefixed", "prefixed");
            String url = "jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres";
            try (var boot = SpringApplication.run(LingyeApplication.class,
                    "--server.port=0", "--server.address=127.0.0.1", "--spring.main.banner-mode=off",
                    "--lingye.data=" + dir.resolve("catalog").toAbsolutePath(),
                    "--spring.datasource.url=" + url, "--spring.datasource.username=lingye", "--spring.datasource.password=fixture-password",
                    "--spring.flyway.enabled=false", "--lingye.http.published-limit=1", "--lingye.http.execution-limit=1");
                 var blocker = pg.connection()) {
                int port = ((WebServerApplicationContext) boot).getWebServer().getPort();
                blocker.createStatement().execute("SELECT pg_advisory_lock(784249)");
                var published = call(port, "/partner/slow", "POST", "{}");
                String testPath = "/api/apps/" + app + "/endpoints/" + endpoint + "/test";
                try {
                    awaitBlocked(pg, 1);
                    assertBusy(prompt(call(port, "/api/open/isolation/prefixed", "POST", "{}")), "PUBLISHED_BUSY");
                    var test = call(port, testPath, "POST", "{}");
                    awaitBlocked(pg, 2);
                    assertBusy(prompt(call(port, testPath, "POST", "{}")), "EXECUTION_BUSY");
                    assertBusy(prompt(call(port, testPath.replace("/test", "/%74est"), "POST", "{}")), "EXECUTION_BUSY");
                    assertEquals(200, prompt(call(port, "/api/apps", "GET", null)).statusCode());
                    assertEquals(200, prompt(call(port, "/api/sql/tables", "POST", "{\"sql\":\"SELECT 1\"}")).statusCode());
                    assertEquals(2, blocked(pg), "overloaded requests must never start SQL");
                    blocker.createStatement().execute("SELECT pg_advisory_unlock(784249)");
                    assertEquals(200, published.get(3, TimeUnit.SECONDS).statusCode());
                    assertEquals(200, test.get(3, TimeUnit.SECONDS).statusCode());
                    assertEquals(400, afterRelease(() -> prompt(call(port, "/partner/slow", "POST", "{"))).statusCode());
                    assertEquals(200, afterRelease(() -> prompt(call(port, "/partner/slow", "POST", "{}"))).statusCode());
                    assertEquals(200, afterRelease(() -> prompt(call(port, testPath, "POST", "{}"))).statusCode());
                } finally { blocker.createStatement().execute("SELECT pg_advisory_unlock_all()"); }
            }
        }
    }

    @Test void slowSourceIsClampedToThreeSlotsSoAnotherSourceRemainsAvailable() throws Exception {
        try (var pg = new IsolatedPostgres(dir); var platform = Platform.open(dir.resolve("source-catalog"))) {
            var source = json.valueToTree(Map.of("name", "source-a", "host", "127.0.0.1", "port", pg.port,
                    "database", "postgres", "schema", "public", "username", "lingye", "password", "fixture-password",
                    "options", "ApplicationName=boot-source-a"));
            assertEquals(true, platform.testConnection(source).get("ok"));
            String first = (String) platform.createSource(source).get("id");
            source = json.valueToTree(Map.of("name", "source-b", "host", "127.0.0.1", "port", pg.port,
                    "database", "postgres", "schema", "public", "username", "lingye", "password", "fixture-password",
                    "options", "ApplicationName=boot-source-b"));
            assertEquals(true, platform.testConnection(source).get("ok"));
            String second = (String) platform.createSource(source).get("id");
            String app = (String) platform.createApp(json.valueToTree(Map.of("name", "boot-source-isolation", "code", "boot-source-isolation"))).get("id");
            publish(platform, app, first, "/partner/source-a", "custom");
            String fast = (String) platform.createEndpoint(app, json.valueToTree(Map.of("name", "fast", "path", "/partner/source-b", "pathMode", "custom", "method", "POST", "datasourceId", second, "sql", "SELECT 2 AS n"))).get("id");
            assertEquals("passed", platform.testEndpoint(app, fast, json.createObjectNode()).get("outcome"));
            assertEquals(true, platform.publish(app, fast).get("ok"));
            try (var boot = SpringApplication.run(LingyeApplication.class,
                    "--server.port=0", "--server.address=127.0.0.1", "--spring.main.banner-mode=off",
                    "--lingye.data=" + dir.resolve("source-catalog").toAbsolutePath(),
                    "--spring.datasource.url=jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres",
                    "--spring.datasource.username=lingye", "--spring.datasource.password=fixture-password",
                    "--spring.flyway.enabled=false", "--lingye.http.published-limit=4"); var blocker = pg.connection()) {
                int port = ((WebServerApplicationContext) boot).getWebServer().getPort();
                blocker.createStatement().execute("SELECT pg_advisory_lock(784249)");
                var held = new java.util.ArrayList<CompletableFuture<HttpResponse<String>>>();
                try {
                    for (int i = 0; i < 3; i++) held.add(call(port, "/partner/source-a", "POST", "{}"));
                    awaitBlocked(pg, 3);
                    assertBusy(prompt(call(port, "/partner/source-a", "POST", "{}")), "SOURCE_BUSY");
                    assertEquals(3, blocked(pg), "The fourth source request must not start SQL or wait in the published HTTP lane");
                    assertEquals(200, prompt(call(port, "/partner/source-b", "POST", "{}")).statusCode());
                    assertEquals(200, prompt(call(port, "/api/apps", "GET", null)).statusCode());
                } finally {
                    blocker.createStatement().execute("SELECT pg_advisory_unlock_all()");
                    for (var request : held) assertEquals(200, request.get(3, TimeUnit.SECONDS).statusCode());
                }
                assertEquals(200, prompt(call(port, "/partner/source-a", "POST", "{}")).statusCode());
            }
        }
    }

    private String publish(Platform platform, String app, String source, String path, String pathMode) {
        String id = (String) platform.createEndpoint(app, json.valueToTree(Map.of("name", pathMode, "path", path,
                "pathMode", pathMode, "method", "POST", "datasourceId", source,
                "sql", "SELECT 1 AS n FROM pg_advisory_xact_lock(784249)", "timeoutSec", 20))).get("id");
        var tested = platform.testEndpoint(app, id, json.createObjectNode());
        assertEquals("passed", tested.get("outcome"), tested.toString());
        assertEquals(true, platform.publish(app, id).get("ok"));
        return id;
    }

    private void awaitBlocked(IsolatedPostgres pg, int expected) throws Exception {
        long end = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        while (blocked(pg) < expected && System.nanoTime() < end) Thread.sleep(20);
        assertEquals(expected, blocked(pg));
    }
    private int blocked(IsolatedPostgres pg) throws Exception {
        try (var connection = pg.connection(); var rows = connection.createStatement().executeQuery("SELECT count(*) FROM pg_stat_activity WHERE wait_event = 'advisory'")) {
            assertTrue(rows.next()); return rows.getInt(1);
        }
    }
    private HttpResponse<String> prompt(CompletableFuture<HttpResponse<String>> response) {
        return assertTimeoutPreemptively(Duration.ofSeconds(2), () -> { return response.get(); }, "overload must return without queuing behind SQL");
    }
    private void assertBusy(HttpResponse<String> response, String code) {
        assertEquals(429, response.statusCode(), response.body());
        var body = json.readTree(response.body());
        assertEquals(code, body.path("code").asString());
        assertFalse(body.path("requestId").asString().isBlank());
        assertEquals(response.headers().firstValue("X-Request-Id").orElseThrow(), body.path("requestId").asString());
        assertEquals(response.request().headers().firstValue("X-Request-Id").orElseThrow(), body.path("requestId").asString());
    }
    private CompletableFuture<HttpResponse<String>> call(int port, String path, String method, String body) {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(8)).header("X-Request-Id", java.util.UUID.randomUUID().toString());
        if (method.equals("GET")) request.GET(); else request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        return http.sendAsync(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
