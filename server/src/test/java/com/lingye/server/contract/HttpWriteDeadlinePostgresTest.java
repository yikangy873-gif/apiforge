package com.lingye.server.contract;

import com.lingye.server.bootstrap.LingyeApplication;
import com.lingye.server.http.RequestAdmission;
import com.lingye.server.support.IsolatedPostgres;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

/** Real sockets and an owned temporary PostgreSQL cluster; no running application is contacted. */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class HttpWriteDeadlinePostgresTest {
    @TempDir static Path directory;
    static IsolatedPostgres pg;
    static final ObjectMapper JSON = new ObjectMapper();
    static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    @BeforeAll static void startPostgres() throws Exception { pg = new IsolatedPostgres(directory); }
    @AfterAll static void stopPostgres() throws Exception { if (pg != null) pg.close(); }

    @Test void jdkSlowReaderReturnsPublishedPermitAfterWriteDeadline() throws Exception { slowReader(false); }
    @Test void bootSlowReaderReturnsPublishedPermitAfterWriteDeadline() throws Exception { slowReader(true); }
    @Test void jdkRejectedDelayedOrdinaryBodyReceivesComplete429() throws Exception { delayedBody(false); }
    @Test void bootRejectedDelayedOrdinaryBodyReceivesComplete429() throws Exception { delayedBody(true); }
    @Test void jdkSqlLongerThanWriteDeadlineStillSucceeds() throws Exception { longSql(false); }
    @Test void bootSqlLongerThanWriteDeadlineStillSucceeds() throws Exception { longSql(true); }
    @Test void jdkCompletedResponsesKeepTheirConnectionAfterTheOldDeadline() throws Exception { keepAlive(false); }
    @Test void bootCompletedResponsesKeepTheirConnectionAfterTheOldDeadline() throws Exception { keepAlive(true); }
    @Test void jdkStopAbortsBlockedResponseBeforeItsWriteDeadline() throws Exception { stopSlowReader(false); }
    @Test void bootStopAbortsBlockedResponseBeforeItsWriteDeadline() throws Exception { stopSlowReader(true); }
    @Test void jdkRejectedTrickleBodyClosesWithinDrainBudget() throws Exception { trickleBody(false); }
    @Test void bootRejectedTrickleBodyClosesWithinDrainBudget() throws Exception { trickleBody(true); }
    @Test void jdkRejectedOversizedBodyClosesWithoutUnboundedSwallow() throws Exception { oversizedBody(false); }
    @Test void bootRejectedOversizedBodyClosesWithoutUnboundedSwallow() throws Exception { oversizedBody(true); }

    @Test void bootDeadlineStartsBeforeTheConverterWritesItsFirstByte() throws Exception {
        SlowJsonBody.entered = new java.util.concurrent.CountDownLatch(1);
        try (var fixture = new Fixture(true); var socket = socket(fixture.port)) {
            send(socket, "GET /api/admin/infra/deadline-serialization HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n");
            assertTrue(SlowJsonBody.entered.await(3, TimeUnit.SECONDS), "The real JSON converter must enter the getter before writing bytes");
            socket.setSoTimeout(900);
            try { assertEquals(-1, socket.getInputStream().read(), "No success bytes may be written after serialization expires"); }
            catch (java.net.SocketException closed) { /* A timed-out transport can close with reset. */ }
            Thread.sleep(50);
            assertEquals(200, call(fixture.port, "/api/apps", null).statusCode(), "The timed-out serializer must return its management permit");
        }
    }

    @org.springframework.web.bind.annotation.RestController
    public static final class SlowJsonController {
        @org.springframework.web.bind.annotation.GetMapping("/api/admin/infra/deadline-serialization")
        public SlowJsonBody body() { return new SlowJsonBody(); }
    }
    public static final class SlowJsonBody {
        static volatile java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        @com.fasterxml.jackson.annotation.JsonValue public String value() {
            entered.countDown();
            try { Thread.sleep(5000); } catch (InterruptedException expired) { /* Return into the guarded output checkpoint. */ }
            return "late";
        }
    }

    private void oversizedBody(boolean boot) throws Exception {
        try (var fixture = new Fixture(boot); var held = socket(fixture.port)) {
            send(held, "POST /api/apps HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\nContent-Length: 32\r\n\r\n{");
            awaitBusy(fixture);
            try (var rejected = socket(fixture.port)) {
                send(rejected, "POST /api/apps HTTP/1.1\r\nHost: localhost\r\nContent-Length: 2000000\r\nConnection: close\r\n\r\n{");
                assertTrue(headers(rejected).startsWith("HTTP/1.1 429"));
                Thread uploader = Thread.ofPlatform().start(() -> {
                    try {
                        byte[] bytes = new byte[8192];
                        for (int count = 0; count < 245; count++) rejected.getOutputStream().write(bytes);
                        rejected.getOutputStream().flush();
                    } catch (Exception closed) { /* Oversized bodies can be reset once the byte/time bound is reached. */ }
                });
                long start = System.nanoTime();
                try {
                    try { rejected.getInputStream().readAllBytes(); }
                    catch (java.net.SocketTimeoutException unbounded) { fail("Oversized input cannot keep the rejected connection alive", unbounded); }
                    catch (java.net.SocketException closed) { /* A bounded close can reset a sender with pending bytes. */ }
                    assertTrue(System.nanoTime() - start < Duration.ofMillis(900).toNanos());
                } finally { rejected.close(); uploader.interrupt(); uploader.join(1000); assertFalse(uploader.isAlive()); }
            }
        }
    }

    private void keepAlive(boolean boot) throws Exception {
        try (var fixture = new Fixture(boot); var socket = socket(fixture.port)) {
            for (int index = 0; index < 3; index++) {
                send(socket, request("/partner/large", "{\"size\":1}").replace("Connection: close", "Connection: keep-alive"));
                String headers = headers(socket);
                assertTrue(headers.startsWith("HTTP/1.1 200"), headers);
                assertEquals("x", JSON.readTree(responseBody(socket, headers)).path("rows").get(0).path("payload").asString());
                Thread.sleep(250); // A finished response's old timer must not close this reused connection.
            }
        }
    }

    private void stopSlowReader(boolean boot) throws Exception {
        try (var fixture = new Fixture(boot, 15_000); var socket = new Socket()) {
            socket.setReceiveBufferSize(1024); socket.connect(new InetSocketAddress("127.0.0.1", fixture.port)); socket.setSoTimeout(2000);
            send(socket, request("/partner/large", "{\"size\":800000}"));
            assertTrue(headers(socket).startsWith("HTTP/1.1 200"));
            assertEquals(429, call(fixture.port, "/partner/large", "{\"size\":1}").statusCode());
            var stopping = java.util.concurrent.CompletableFuture.runAsync(fixture::close);
            try {
                assertTimeoutPreemptively(Duration.ofSeconds(2), () -> stopping.get(), "Stop must abort blocked I/O after its configured drain, without waiting 15 seconds");
            } finally {
                socket.close(); stopping.get(5, TimeUnit.SECONDS);
            }
        }
    }

    private void trickleBody(boolean boot) throws Exception {
        try (var fixture = new Fixture(boot); var held = socket(fixture.port)) {
            send(held, "POST /api/apps HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\nContent-Length: 32\r\n\r\n{");
            awaitBusy(fixture);
            try (var rejected = socket(fixture.port)) {
                send(rejected, "POST /api/apps HTTP/1.1\r\nHost: localhost\r\nContent-Length: 2000000\r\nConnection: close\r\n\r\n{");
                Thread uploader = Thread.ofPlatform().start(() -> {
                    try {
                        while (!Thread.currentThread().isInterrupted()) { send(rejected, " "); Thread.sleep(10); }
                    } catch (Exception closed) { /* The bounded rejection must stop this sender. */ }
                });
                long start = System.nanoTime();
                try {
                    assertTrue(headers(rejected).startsWith("HTTP/1.1 429"));
                    try { rejected.getInputStream().readAllBytes(); }
                    catch (java.net.SocketTimeoutException unbounded) { fail("A trickling body must not keep the rejected transport alive", unbounded); }
                    catch (java.net.SocketException closed) { /* A continuing sender can observe reset after the bound. */ }
                    assertTrue(System.nanoTime() - start < Duration.ofMillis(900).toNanos(), "The 250ms drain must be elapsed-time bounded");
                } finally { rejected.close(); uploader.interrupt(); uploader.join(1000); assertFalse(uploader.isAlive()); }
            }
        }
    }

    private void slowReader(boolean boot) throws Exception {
        try (var fixture = new Fixture(boot); var slow = new Socket()) {
            // Set before connect so the advertised TCP window cannot absorb the whole response.
            slow.setReceiveBufferSize(1024);
            slow.connect(new InetSocketAddress("127.0.0.1", fixture.port));
            slow.setSoTimeout(3000);
            send(slow, request("/partner/large", "{\"size\":800000}"));
            assertTrue(headers(slow).startsWith("HTTP/1.1 200"));
            assertEquals(429, call(fixture.port, "/partner/large", "{\"size\":1}").statusCode(),
                    "The large response must actually occupy its lane before the deadline releases it");
            // Reading stops at the header boundary. The legal 3.2 MiB result cannot drain to this peer.
            Thread.sleep(700);
            var recovered = call(fixture.port, "/partner/large", "{\"size\":1}");
            assertEquals(200, recovered.statusCode(), "A client that does not read must return the published permit: " + recovered.body());
            assertEquals("x", JSON.readTree(recovered.body()).path("rows").get(0).path("payload").asString());
            assertEquals(200, call(fixture.port, "/api/apps", null).statusCode());
        }
    }

    private void delayedBody(boolean boot) throws Exception {
        try (var fixture = new Fixture(boot); var held = socket(fixture.port)) {
            send(held, "POST /api/apps HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\nContent-Length: 32\r\n\r\n{");
            awaitBusy(fixture);
            String body = "{\"padding\":\"" + "x".repeat(65536) + "\"}";
            for (int attempt = 0; attempt < 4; attempt++) {
                try (var rejected = socket(fixture.port)) {
                    send(rejected, "POST /api/apps HTTP/1.1\r\nHost: localhost\r\nX-Request-Id: delayed-body\r\nContent-Type: application/json\r\nContent-Length: "
                            + body.getBytes(StandardCharsets.UTF_8).length + "\r\nConnection: close\r\n\r\n" + body.substring(0, 16384));
                    Thread.sleep(40);
                    send(rejected, body.substring(16384));
                    String response = new String(rejected.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                    assertTrue(response.startsWith("HTTP/1.1 429"), response);
                    var value = JSON.readTree(body(response));
                    assertEquals("MANAGEMENT_BUSY", value.path("code").asString());
                    assertEquals("delayed-body", value.path("requestId").asString());
                }
            }
        }
    }

    private void longSql(boolean boot) throws Exception {
        try (var fixture = new Fixture(boot); var blocker = pg.connection()) {
            blocker.createStatement().execute("SELECT pg_advisory_lock(784256)");
            try {
                var future = HTTP.sendAsync(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + fixture.port + "/partner/locked"))
                        .timeout(Duration.ofSeconds(5)).POST(HttpRequest.BodyPublishers.ofString("{}"))
                        .header("Content-Type", "application/json").build(), HttpResponse.BodyHandlers.ofString());
                long end = System.nanoTime() + Duration.ofSeconds(3).toNanos();
                boolean blocked = false;
                while (System.nanoTime() < end) {
                    try (var connection = pg.connection(); var rows = connection.createStatement().executeQuery(
                            "SELECT EXISTS(SELECT 1 FROM pg_stat_activity WHERE wait_event = 'advisory')")) {
                        rows.next(); blocked = rows.getBoolean(1);
                    }
                    if (blocked) break;
                    Thread.sleep(10);
                }
                assertTrue(blocked, "The real business SQL must hold the request before response serialization");
                Thread.sleep(650); // More than three 200 ms write budgets.
                assertFalse(future.isDone(), "The response deadline must not run while SQL is executing");
                assertEquals(200, call(fixture.port, "/api/apps", null).statusCode());
                blocker.createStatement().execute("SELECT pg_advisory_unlock(784256)");
                var response = future.get(3, TimeUnit.SECONDS);
                assertEquals(200, response.statusCode(), response.body());
                assertEquals(1, JSON.readTree(response.body()).path("rows").get(0).path("n").asInt());
            } finally { blocker.createStatement().execute("SELECT pg_advisory_unlock_all()"); }
        }
    }

    private static void awaitBusy(Fixture fixture) throws Exception {
        // No earlier HTTP request exists in this fixture. Wait for the held POST itself;
        // a GET probe can otherwise win admission first and reject the intended holder.
        Object owner = fixture.server != null ? fixture.server
                : fixture.context.getBean(com.lingye.server.bootstrap.web.RequestAdmissionFilter.class);
        var admissionField = owner.getClass().getDeclaredField("admission");
        admissionField.setAccessible(true);
        var admission = (RequestAdmission) admissionField.get(owner);
        var activeField = RequestAdmission.class.getDeclaredField("active");
        activeField.setAccessible(true);
        long end = System.nanoTime() + Duration.ofSeconds(2).toNanos();
        boolean held = false;
        while (System.nanoTime() < end) {
            synchronized (admission) {
                held = ((int[]) activeField.get(admission))[RequestAdmission.Lane.MANAGEMENT.ordinal()] == 1;
            }
            if (held) break;
            Thread.sleep(10);
        }
        assertTrue(held, "The held management request did not acquire its permit");
        assertEquals(429, call(fixture.port, "/api/apps", null).statusCode(), "The occupied lane must reject a real HTTP probe");
    }

    private static HttpResponse<String> call(int port, String path, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(3));
        if (body == null) request.GET(); else request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
    private static Socket socket(int port) throws Exception {
        var socket = new Socket("127.0.0.1", port); socket.setSoTimeout(2000); return socket;
    }
    private static void send(Socket socket, String data) throws Exception {
        socket.getOutputStream().write(data.getBytes(StandardCharsets.UTF_8)); socket.getOutputStream().flush();
    }
    private static String request(String path, String body) {
        return "POST " + path + " HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\nContent-Length: "
                + body.getBytes(StandardCharsets.UTF_8).length + "\r\nConnection: close\r\n\r\n" + body;
    }
    private static String headers(Socket socket) throws Exception {
        var bytes = new ByteArrayOutputStream();
        int end = 0;
        while (end < 4 && bytes.size() < 8192) {
            int value = socket.getInputStream().read(); assertNotEquals(-1, value, bytes.toString(StandardCharsets.UTF_8));
            bytes.write(value);
            end = switch (end) { case 0 -> value == '\r' ? 1 : 0; case 1 -> value == '\n' ? 2 : 0;
                case 2 -> value == '\r' ? 3 : 0; default -> value == '\n' ? 4 : 0; };
        }
        assertEquals(4, end); return bytes.toString(StandardCharsets.UTF_8);
    }

    private static byte[] responseBody(Socket socket, String headers) throws Exception {
        if (headers.toLowerCase(java.util.Locale.ROOT).contains("transfer-encoding: chunked")) {
            var bytes = new ByteArrayOutputStream();
            while (true) {
                StringBuilder line = new StringBuilder();
                while (!line.toString().endsWith("\r\n")) {
                    int value = socket.getInputStream().read(); assertNotEquals(-1, value); line.append((char) value);
                }
                int count = Integer.parseInt(line.toString().trim(), 16);
                byte[] chunk = socket.getInputStream().readNBytes(count); assertEquals(count, chunk.length); bytes.write(chunk);
                assertEquals('\r', socket.getInputStream().read()); assertEquals('\n', socket.getInputStream().read());
                if (count == 0) return bytes.toByteArray();
            }
        }
        String length = headers.lines().filter(line -> line.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:"))
                .findFirst().orElseThrow().split(":", 2)[1].trim();
        byte[] body = socket.getInputStream().readNBytes(Integer.parseInt(length)); assertEquals(Integer.parseInt(length), body.length); return body;
    }

    private static String body(String response) {
        int boundary = response.indexOf("\r\n\r\n");
        String body = response.substring(boundary + 4);
        if (!response.substring(0, boundary).toLowerCase(java.util.Locale.ROOT).contains("transfer-encoding: chunked")) return body;
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        var decoded = new ByteArrayOutputStream();
        int offset = 0;
        while (true) {
            int line = offset;
            while (line + 1 < bytes.length && !(bytes[line] == '\r' && bytes[line + 1] == '\n')) line++;
            assertTrue(line + 1 < bytes.length, "A complete chunk header is required");
            int size = Integer.parseInt(new String(bytes, offset, line - offset, StandardCharsets.US_ASCII), 16);
            offset = line + 2;
            if (size == 0) {
                assertTrue(bytes.length >= offset + 2 && bytes[offset] == '\r' && bytes[offset + 1] == '\n');
                return decoded.toString(StandardCharsets.UTF_8);
            }
            assertTrue(bytes.length >= offset + size + 2, "A complete chunk body is required");
            decoded.write(bytes, offset, size);
            assertEquals('\r', bytes[offset + size]); assertEquals('\n', bytes[offset + size + 1]);
            offset += size + 2;
        }
    }

    private static final class Fixture implements AutoCloseable {
        final String oldTimeout = System.getProperty("lingye.http.writeTimeoutMs");
        final ContractServer server;
        final ConfigurableApplicationContext context;
        final int port;
        Fixture(boolean boot) throws Exception { this(boot, 200); }
        Fixture(boolean boot, int writeTimeout) throws Exception {
            System.setProperty("lingye.http.writeTimeoutMs", Integer.toString(writeTimeout));
            Path data = directory.resolve(java.util.UUID.randomUUID().toString());
            Platform platform = Platform.open(data);
            var source = JSON.valueToTree(Map.of("name", "pg", "host", "127.0.0.1", "port", pg.port,
                    "database", "postgres", "schema", "public", "username", "lingye", "password", "fixture-password"));
            assertEquals(true, platform.testConnection(source).get("ok"));
            String ds = (String) platform.createSource(source).get("id");
            String app = (String) platform.createApp(JSON.valueToTree(Map.of("name", "writing", "code", "writing"))).get("id");
            publish(platform, app, ds, "/partner/large", "SELECT repeat('x', :size::integer) AS payload FROM generate_series(1,4)", true);
            publish(platform, app, ds, "/partner/locked", "SELECT 1 AS n FROM pg_advisory_xact_lock(784256)", false);
            if (boot) {
                platform.close(); server = null;
                context = new SpringApplication(LingyeApplication.class, SlowJsonController.class).run("--server.port=0", "--server.address=127.0.0.1",
                        "--spring.main.banner-mode=off", "--lingye.data=" + data.toAbsolutePath(),
                        "--spring.datasource.url=jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres",
                        "--spring.datasource.username=lingye", "--spring.datasource.password=fixture-password", "--spring.flyway.enabled=false",
                        "--lingye.http.management-limit=1", "--lingye.http.published-limit=1", "--lingye.http.write-timeout-ms=" + writeTimeout,
                        "--lingye.http.drain-timeout-ms=50");
                port = ((WebServerApplicationContext) context).getWebServer().getPort();
            } else {
                context = null; server = new ContractServer(platform, new RequestAdmission.Limits(1, 1, 1, 1, Duration.ofMillis(50)));
                port = server.start(0);
            }
        }
        private static void publish(Platform platform, String app, String source, String path, String sql, boolean parameter) {
            var body = JSON.valueToTree(Map.of("name", path.substring(path.lastIndexOf('/') + 1), "path", path, "pathMode", "custom", "method", "POST",
                    "datasourceId", source, "sql", sql, "timeoutSec", 20,
                    "params", parameter ? List.of(Map.of("name", "size", "sourceKey", "size", "type", "integer", "required", true)) : List.of()));
            String endpoint = (String) platform.createEndpoint(app, body).get("id");
            var tested = platform.testEndpoint(app, endpoint, JSON.valueToTree(Map.of("payload", parameter ? Map.of("size", 1) : Map.of())));
            assertEquals("passed", tested.get("outcome"), tested.toString());
            assertEquals(true, platform.publish(app, endpoint).get("ok"));
        }
        @Override public void close() {
            try { if (server != null) server.stop(); if (context != null) context.close(); }
            finally { if (oldTimeout == null) System.clearProperty("lingye.http.writeTimeoutMs"); else System.setProperty("lingye.http.writeTimeoutMs", oldTimeout); }
        }
    }
}
