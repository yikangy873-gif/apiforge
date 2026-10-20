package com.lingye.server.files;

import com.lingye.server.http.ResponseIoGuard;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class FileResourceLegacyHttpTest {
    @TempDir Path temporary;

    @Test void storageStatusAndExplicitDeletionAreAuthenticated() throws Exception {
        try (Fixture fixture = new Fixture("token")) {
            String status = "/api/files/storage/status";
            assertEquals(401, fixture.send(HttpRequest.newBuilder(fixture.uri(status)).GET().build()).statusCode());
            var uploaded = fixture.upload("x", "text/plain", "test", false, "Bearer token");
            String location = uploaded.headers().firstValue("Location").orElseThrow();
            var before = fixture.send(HttpRequest.newBuilder(fixture.uri(status)).header("Authorization", "Bearer token").GET().build());
            assertEquals(200, before.statusCode(), before.body());
            assertEquals(4, new ObjectMapper().readTree(before.body()).path("usedBytes").asLong());
            assertFalse(before.body().contains(fixture.root.toString()));
            assertEquals(401, fixture.send(HttpRequest.newBuilder(fixture.uri(location)).DELETE().build()).statusCode());
            assertEquals(200, fixture.send(HttpRequest.newBuilder(fixture.uri(location)).header("Authorization", "Bearer token").DELETE().build()).statusCode());
            assertEquals(404, fixture.send(HttpRequest.newBuilder(fixture.uri(location)).header("Authorization", "Bearer token").GET().build()).statusCode());
        }
    }

    @Test void uploadsAndDownloadsCompleteAndChunkedBodies() throws Exception {
        try (Fixture fixture = new Fixture("token")) {
            for (boolean chunked : new boolean[]{false, true}) {
                var response = fixture.upload("中文.txt", "*/*", "1234567890123456", chunked, "Bearer token");
                assertEquals(201, response.statusCode(), response.body());
                var metadata = new ObjectMapper().readTree(response.body());
                assertEquals(16, metadata.path("size").asInt());
                assertEquals("中文.txt", metadata.path("filename").asString());
                String location = response.headers().firstValue("Location").orElseThrow();
                var download = fixture.send(HttpRequest.newBuilder(fixture.uri(location)).header("Authorization", "Bearer token").GET().build());
                assertEquals(200, download.statusCode());
                assertEquals("1234567890123456", download.body());
                assertEquals("application/octet-stream", download.headers().firstValue("Content-Type").orElseThrow());
                assertEquals("16", download.headers().firstValue("Content-Length").orElseThrow());
                assertTrue(download.headers().firstValue("Content-Disposition").orElseThrow().contains("filename*="));
                assertEquals("nosniff", download.headers().firstValue("X-Content-Type-Options").orElseThrow());
                assertEquals("no-store", download.headers().firstValue("Cache-Control").orElseThrow());
                assertEquals("legacy-test", download.headers().firstValue("X-Request-Id").orElseThrow());
                assertEquals(401, fixture.send(HttpRequest.newBuilder(fixture.uri(location)).GET().build()).statusCode());
            }
            assertEquals(4, fixture.storedCount());
            assertEquals(0, fixture.multipartCount());
        }
    }

    @Test void rejectsOversizeMissingEmptyAndMalformedBodiesAndCleansTemporaryFiles() throws Exception {
        try (Fixture fixture = new Fixture("token")) {
            for (boolean chunked : new boolean[]{false, true}) {
                var result = fixture.upload("test.bin", "application/octet-stream", "12345678901234567", chunked, "Bearer token");
                assertEquals(413, result.statusCode(), result.body());
                assertTrue(result.body().contains("FILE_TOO_LARGE"));
            }
            assertEquals(400, fixture.upload("test.bin", "text/plain", "", false, "Bearer token").statusCode());
            assertEquals(400, fixture.rawMultipart(part("bad" + (char) 0 + "name", "text/plain", "a") + "--boundary--\r\n").statusCode());
            assertEquals(400, fixture.rawMultipart("--boundary\r\nContent-Disposition: form-data; name=\"other\"\r\n\r\nvalue\r\n--boundary--\r\n").statusCode());
            assertEquals(400, fixture.rawMultipart("--boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"broken.txt\"\r\n\r\nincomplete").statusCode());
            assertEquals(400, fixture.rawMultipart(part("one.txt", "text/plain", "a") + part("two.txt", "text/plain", "b") + "--boundary--\r\n").statusCode());
            assertEquals(404, fixture.send(HttpRequest.newBuilder(fixture.uri("/api/files/00000000-0000-0000-0000-000000000000")).header("Authorization", "Bearer token").GET().build()).statusCode());
            assertEquals(0, fixture.storedCount());
            assertEquals(0, fixture.multipartCount());
        }
    }

    @Test void rejectsBeforeReadingUnsentRequestBodyAndRejectsDuplicateCredentials() throws Exception {
        try (Fixture fixture = new Fixture("token")) {
            assertEarlyError(fixture, "", 401);
            assertEarlyError(fixture, "Authorization: Bearer wrong\r\n", 401);
            assertEarlyError(fixture, "Authorization: Bearer token\r\nAuthorization: Bearer token\r\n", 401);
            assertEarlyError(fixture, "Authorization: Bearer token\r\n", 413);
            assertEquals(0, fixture.storedCount());
            assertEquals(0, fixture.multipartCount());
        }
    }

    @Test void streamedLimitRejectsWithoutWaitingForTerminalChunk() throws Exception {
        try (Fixture fixture = new Fixture("token");
             Socket socket = new Socket("127.0.0.1", fixture.server.getAddress().getPort())) {
            socket.setSoTimeout(2000);
            byte[] chunk = part("large.bin", "application/octet-stream", "x".repeat(9000)).getBytes(StandardCharsets.UTF_8);
            socket.getOutputStream().write(("POST /api/files HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer token\r\n"
                    + "Content-Type: multipart/form-data; boundary=boundary\r\nTransfer-Encoding: chunked\r\n\r\n"
                    + Integer.toHexString(chunk.length) + "\r\n").getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().write(chunk);
            socket.getOutputStream().write("\r\n".getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            String firstLine = new java.io.BufferedReader(new java.io.InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII)).readLine();
            assertTrue(firstLine.contains(" 413 "), firstLine);
            assertEquals(0, fixture.storedCount());
            assertEquals(0, fixture.multipartCount());
        }
    }

    @Test void disabledTokenFailsClosedBeforeReadingBody() throws Exception {
        try (Fixture fixture = new Fixture("")) { assertEarlyError(fixture, "", 503); }
    }

    private static void assertEarlyError(Fixture fixture, String headers, int status) throws Exception {
        try (Socket socket = new Socket("127.0.0.1", fixture.server.getAddress().getPort())) {
            socket.setSoTimeout(2000);
            socket.getOutputStream().write(("POST /api/files HTTP/1.1\r\nHost: localhost\r\n" + headers
                    + "Content-Type: multipart/form-data; boundary=boundary\r\nContent-Length: 2000000\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            String firstLine = new java.io.BufferedReader(new java.io.InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII)).readLine();
            assertTrue(firstLine.contains(" " + status + " "), firstLine);
        }
    }

    private static String part(String filename, String type, String content) {
        return "--boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + filename
                + "\"\r\nContent-Type: " + type + "\r\n\r\n" + content + "\r\n";
    }

    private final class Fixture implements AutoCloseable {
        final Path root = temporary.resolve(java.util.UUID.randomUUID().toString());
        final Path multipart = temporary.resolve(java.util.UUID.randomUUID().toString());
        final ResponseIoGuard guard = new ResponseIoGuard(new ResponseIoGuard.Settings(2000, 100, 1024, 8));
        final java.util.concurrent.ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        final HttpServer server;
        final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        Fixture(String token) throws Exception {
            Files.createDirectories(multipart);
            var adapter = new FileResourceLegacyHttp(new FileResourceService(new FileResourceProperties(root, 16, token)), guard, multipart);
            assertTrue(adapter.matches("/api/files"));
            assertTrue(adapter.matches("/api/files/id"));
            assertFalse(adapter.matches("/api/files-other"));
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(executor);
            server.createContext("/api/files", exchange -> adapter.handle(exchange, "legacy-test"));
            server.start();
        }
        URI uri(String path) { return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path); }
        HttpResponse<String> send(HttpRequest request) throws Exception { return client.send(request, HttpResponse.BodyHandlers.ofString()); }
        HttpResponse<String> upload(String filename, String type, String content, boolean chunked, String auth) throws Exception {
            byte[] body = (part(filename, type, content) + "--boundary--\r\n").getBytes(StandardCharsets.UTF_8);
            var publisher = chunked ? HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(body)) : HttpRequest.BodyPublishers.ofByteArray(body);
            return send(HttpRequest.newBuilder(uri("/api/files")).timeout(Duration.ofSeconds(5)).header("Content-Type", "multipart/form-data; boundary=boundary").header("Authorization", auth).POST(publisher).build());
        }
        HttpResponse<String> rawMultipart(String body) throws Exception {
            return send(HttpRequest.newBuilder(uri("/api/files")).timeout(Duration.ofSeconds(5)).header("Content-Type", "multipart/form-data; boundary=boundary").header("Authorization", "Bearer token").POST(HttpRequest.BodyPublishers.ofString(body)).build());
        }
        long storedCount() throws Exception { try (var paths = Files.list(root)) { return paths.filter(path -> !path.getFileName().toString().startsWith(".")).count(); } }
        long multipartCount() throws Exception { try (var paths = Files.list(multipart)) { return paths.filter(path -> !path.getFileName().toString().startsWith(".")).count(); } }
        public void close() { server.stop(0); guard.close(); executor.close(); client.close(); }
    }
}
