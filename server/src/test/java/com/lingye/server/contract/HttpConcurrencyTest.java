package com.lingye.server.contract;

import com.lingye.server.support.TestServer;
import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.sql.SqlSession;
import com.lingye.server.http.RequestAdmission;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class HttpConcurrencyTest {
    @TempDir Path dir;
    final ObjectMapper json = new ObjectMapper();
    final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    @Test void slowPublishedCustomRouteDoesNotBlockManagementOrTestExecution() throws Exception {
        try (Fixture f = new Fixture()) {
            f.block.set(true);
            var published = call(f.port, "/partner/slow", "POST");
            assertTrue(f.entered.await(3, TimeUnit.SECONDS));
            try {
                assertPromptStatus(200, call(f.port, "/api/apps", "GET"));
                var test = call(f.port, f.testPath, "POST");
                assertTrue(f.twoEntered.await(2, TimeUnit.SECONDS), "test execution needs capacity independent of published calls");
                f.release.countDown();
                assertEquals(200, test.get(3, TimeUnit.SECONDS).statusCode());
                assertEquals(200, published.get(3, TimeUnit.SECONDS).statusCode());
            } finally { f.release.countDown(); }
        }
    }

    @Test void saturatedPublishedAndTestLanesRejectBeforeSqlAndRecover() throws Exception {
        try (Fixture f = new Fixture()) {
            f.block.set(true);
            var published = call(f.port, "/partner/slow", "POST");
            assertTrue(f.entered.await(3, TimeUnit.SECONDS));
            try {
                var refused = assertPromptStatus(429, call(f.port, "/partner/slow", "POST"));
                assertBusy(refused, "PUBLISHED_BUSY");
                assertEquals(1, f.executions.get(), "rejected published request must never execute SQL");
                var test = call(f.port, f.testPath, "POST");
                assertTrue(f.twoEntered.await(2, TimeUnit.SECONDS));
                assertBusy(assertPromptStatus(429, call(f.port, f.testPath, "POST")), "EXECUTION_BUSY");
                assertEquals(2, f.executions.get(), "rejected test request must never execute SQL");
                assertPromptStatus(200, call(f.port, "/api/apps", "GET"));
                assertPromptStatus(200, call(f.port, "/api/sql/tables", "POST", "{\"sql\":\"SELECT 1\"}"));
                f.release.countDown();
                assertEquals(200, published.get(3, TimeUnit.SECONDS).statusCode());
                assertEquals(200, test.get(3, TimeUnit.SECONDS).statusCode());
                assertStatusOnceFree(200, f.port, "/partner/slow", "POST", "{}");
                assertStatusOnceFree(200, f.port, f.testPath, "POST", "{}");
            } finally { f.release.countDown(); }
        }
    }

    @Test void failedInvocationReturnsItsPermit() throws Exception {
        try (Fixture f = new Fixture()) {
            f.fail.set(true);
            assertPromptStatus(500, call(f.port, "/partner/slow", "POST"));
            f.fail.set(false);
            assertStatusOnceFree(200, f.port, "/partner/slow", "POST", "{}");
            assertEquals(2, f.executions.get());
        }
    }

    @Test void stopDrainsAcceptedRequestBeforeClosingItsResources() throws Exception {
        try (Fixture f = new Fixture()) {
            f.block.set(true);
            var published = call(f.port, "/partner/slow", "POST");
            assertTrue(f.entered.await(3, TimeUnit.SECONDS));
            var stopping = CompletableFuture.runAsync(f.server::stop);
            try {
                Thread.sleep(100);
                assertFalse(stopping.isDone(), "shutdown must allow an accepted request to finish within its drain budget");
                f.release.countDown();
                assertEquals(200, published.get(3, TimeUnit.SECONDS).statusCode());
                stopping.get(3, TimeUnit.SECONDS);
            } finally { f.release.countDown(); }
        }
    }

    @Test void slowBodiesConsumeOnlyTheirOwnLaneAndDisconnectReturnsCapacity() throws Exception {
        try (Fixture f = new Fixture()) {
            Map<String, String> routes = Map.of("/partner/slow", "PUBLISHED_BUSY", f.testPath, "EXECUTION_BUSY",
                    "/api/apps", "MANAGEMENT_BUSY", "/api/sql/tables", "METADATA_BUSY");
            for (var route : routes.entrySet()) {
                try (var socket = incompleteBody(f.port, route.getKey())) {
                    Thread.sleep(100);
                    assertBusy(assertPromptStatus(429, call(f.port, route.getKey(), "POST")), route.getValue());
                    assertEquals(0, f.executions.get(), "body parsing and rejected calls must not run SQL");
                    socket.shutdownOutput();
                    socket.getInputStream().readAllBytes(); // incomplete bodies may terminate the transport without JSON
                }
            }
            assertStatusOnceFree(400, f.port, "/partner/slow", "POST", "{");
            assertStatusOnceFree(400, f.port, f.testPath, "POST", "{");
            assertStatusOnceFree(200, f.port, "/partner/slow", "POST", "{}");
            assertStatusOnceFree(200, f.port, f.testPath, "POST", "{}");
            assertStatusOnceFree(200, f.port, "/api/apps", "GET", null);
            assertStatusOnceFree(200, f.port, "/api/sql/tables", "POST", "{\"sql\":\"SELECT 1\"}");
        }
    }

    @Test void stopForcesBlockedBodyClosedAfterBoundedDrainAndIsIdempotent() throws Exception {
        try (Fixture f = new Fixture(Duration.ofMillis(100)); var socket = incompleteBody(f.port, "/partner/slow")) {
            Thread.sleep(100);
            assertBusy(assertPromptStatus(429, call(f.port, "/partner/slow", "POST")), "PUBLISHED_BUSY");
            assertTimeoutPreemptively(Duration.ofSeconds(2), f.server::stop);
            assertTimeoutPreemptively(Duration.ofMillis(100), f.server::stop);
            assertEquals(-1, socket.getInputStream().read());
            assertEquals(0, f.executions.get());
        }
    }

    private Socket incompleteBody(int port, String path) throws Exception {
        var socket = new Socket("127.0.0.1", port);
        socket.setSoTimeout(2000);
        socket.getOutputStream().write(("POST " + path + " HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\nContent-Length: 32\r\nConnection: close\r\n\r\n{").getBytes(StandardCharsets.UTF_8));
        socket.getOutputStream().flush();
        return socket;
    }

    private void assertBusy(HttpResponse<String> response, String code) {
        var body = json.readTree(response.body());
        assertEquals(code, body.path("code").asString(), response.body());
        assertFalse(body.path("requestId").asString().isBlank());
        assertEquals(response.headers().firstValue("X-Request-Id").orElseThrow(), body.path("requestId").asString());
        assertEquals(response.request().headers().firstValue("X-Request-Id").orElseThrow(), body.path("requestId").asString());
    }

    private HttpResponse<String> assertPromptStatus(int status, CompletableFuture<HttpResponse<String>> response) throws Exception {
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> { return response.get(); }, "HTTP requests should not queue behind slow SQL");
        var got = response.get();
        assertEquals(status, got.statusCode(), got.body());
        return got;
    }

    /**
     * A permit also covers writing the response, so a client can read the full reply just before that permit returns.
     * A follow-up on the same lane (limit 1) may therefore briefly see 429; a leaked permit would stay 429 past the window.
     */
    private HttpResponse<String> assertStatusOnceFree(int status, int port, String path, String method, String body) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        while (true) {
            var response = call(port, path, method, body == null ? "{}" : body);
            assertTimeoutPreemptively(Duration.ofSeconds(2), () -> { return response.get(); }, "HTTP requests should not queue behind slow SQL");
            var got = response.get();
            if (got.statusCode() == 429 && status != 429 && System.nanoTime() < end) { Thread.sleep(10); continue; }
            assertEquals(status, got.statusCode(), got.body());
            return got;
        }
    }

    private CompletableFuture<HttpResponse<String>> call(int port, String path, String method) { return call(port, path, method, "{}"); }
    private CompletableFuture<HttpResponse<String>> call(int port, String path, String method, String body) {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(8)).header("X-Request-Id", java.util.UUID.randomUUID().toString());
        if (method.equals("GET")) request.GET(); else request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        return http.sendAsync(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private final class Fixture implements AutoCloseable {
        final AtomicBoolean block = new AtomicBoolean(), fail = new AtomicBoolean();
        final AtomicInteger executions = new AtomicInteger();
        final CountDownLatch entered = new CountDownLatch(1), twoEntered = new CountDownLatch(2), release = new CountDownLatch(1);
        final Platform platform;
        final TestServer server;
        final int port;
        final String testPath;
        Fixture() throws Exception { this(Duration.ofSeconds(3)); }
        Fixture(Duration drainTimeout) throws Exception {
            platform = new Platform(dir, req -> ConnectionTester.Probe.ok("16", 16, true), new VersionRegistry(dir.resolve("versions.json")),
                    (source, secrets, timeout) -> new SqlSession() {
                public void begin(int timeout) {}
                public QueryResult execute(String sql, List<Object> values, int timeout, int rows) {
                    if (block.get() || fail.get()) {
                        executions.incrementAndGet(); entered.countDown(); twoEntered.countDown();
                        try { if (block.get()) assertTrue(release.await(8, TimeUnit.SECONDS)); }
                        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
                    } else executions.incrementAndGet();
                    if (fail.get()) throw new IllegalStateException("fixture SQL failure");
                    return new QueryResult(List.of("n"), List.of(List.of(1)), -1, true);
                }
                public void commit() {} public boolean rollback() { return true; } public void close() {}
            });
            String app = (String) platform.createApp(json.valueToTree(Map.of("name", "concurrency", "code", "concurrency"))).get("id");
            var source = json.valueToTree(ProofIsolationTest.source("fixture"));
            platform.testConnection(source);
            String ds = (String) platform.createSource(source).get("id");
            String ep = (String) platform.createEndpoint(app, json.valueToTree(Map.of("name", "slow", "path", "/partner/slow", "pathMode", "custom", "method", "POST", "datasourceId", ds, "sql", "SELECT 1 AS n"))).get("id");
            assertEquals("passed", platform.testEndpoint(app, ep, json.createObjectNode()).get("outcome"));
            assertEquals(true, platform.publish(app, ep).get("ok"));
            executions.set(0);
            testPath = "/api/apps/" + app + "/endpoints/" + ep + "/test";
            server = new TestServer(platform, new RequestAdmission.Limits(1, 1, 1, 1, drainTimeout)); port = server.start(0);
        }
        public void close() {
            release.countDown(); server.stop();
        }
    }
}
