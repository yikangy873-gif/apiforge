package com.lingye.server.files;

import com.lingye.server.bootstrap.LingyeApplication;
import com.lingye.server.contract.EndpointRoutePolicy;
import com.lingye.server.RuleException;
import java.net.URI;
import java.net.Socket;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class FileResourceBootTest {
    @TempDir Path dir;
    @Test void reservedNamespace() {
        assertThrows(RuleException.class, () -> EndpointRoutePolicy.validatePath("custom", "/api/files"));
        assertThrows(RuleException.class, () -> EndpointRoutePolicy.validatePath("custom", "/api/files/item"));
        assertDoesNotThrow(() -> EndpointRoutePolicy.validatePath("custom", "/api/files-other"));
    }

    @Test void realMultipartAndAuthBeforeBody() throws Exception {
        try (var boot = SpringApplication.run(LingyeApplication.class,
                "--server.port=0", "--server.address=127.0.0.1", "--spring.main.banner-mode=off",
                "--lingye.data=" + dir.resolve("catalog"), "--spring.flyway.enabled=false",
                "--lingye.files.max-bytes=16", "--lingye.files.access-token=fixture-token",
                "--spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration");
             var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()) {
            int port = ((WebServerApplicationContext) boot).getWebServer().getPort();
            String base = "http://127.0.0.1:" + port;
            var uploaded = upload(client, base, "hello", "file", "fixture-token");
            assertEquals(201, uploaded.statusCode(), uploaded.body());
            String url = uploaded.headers().firstValue("location").orElseThrow();
            var json = new ObjectMapper().readTree(uploaded.body());
            assertEquals(5, json.path("size").asInt());
            var request = HttpRequest.newBuilder(URI.create(base + url)).header("Authorization", "Bearer fixture-token").GET().build();
            var downloaded = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, downloaded.statusCode(), downloaded.body());
            assertEquals("hello", downloaded.body());
            assertTrue(downloaded.headers().firstValue("content-disposition").orElseThrow().contains("attachment"));
            assertEquals("5", downloaded.headers().firstValue("content-length").orElseThrow());
            assertEquals(401, client.send(HttpRequest.newBuilder(URI.create(base + url)).GET().build(), HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(401, upload(client, base, "hello", "file", "wrong").statusCode());
            assertEquals(201, upload(client, base, "1234567890123456", "file", "fixture-token").statusCode());
            var oversized = upload(client, base, "12345678901234567", "file", "fixture-token");
            assertEquals(413, oversized.statusCode(), oversized.body());
            assertTrue(oversized.body().contains("FILE_TOO_LARGE"), oversized.body());
            assertEquals(400, upload(client, base, "hello", "wrong", "fixture-token").statusCode());
            assertEquals(400, upload(client, base, "", "file", "fixture-token").statusCode());
            var malformed = client.send(HttpRequest.newBuilder(URI.create(base + "/api/files"))
                    .header("Authorization", "Bearer fixture-token").header("Content-Type", "multipart/form-data")
                    .POST(HttpRequest.BodyPublishers.ofString("missing boundary")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(400, malformed.statusCode(), malformed.body());
            assertTrue(malformed.body().contains("INVALID_FILE_UPLOAD"), malformed.body());
            assertEquals(200, client.send(HttpRequest.newBuilder(URI.create(base + "/api/apps")).GET().build(), HttpResponse.BodyHandlers.ofString()).statusCode());
            try (Socket socket = new Socket("127.0.0.1", port)) {
                socket.setSoTimeout(2000);
                socket.getOutputStream().write(("POST /api/files HTTP/1.1\r\nHost: localhost\r\nContent-Type: multipart/form-data; boundary=x\r\nContent-Length: 1000000\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                socket.getOutputStream().flush();
                String firstLine = new java.io.BufferedReader(new java.io.InputStreamReader(socket.getInputStream())).readLine();
                assertTrue(firstLine.contains("401"), firstLine);
            }
            try (var paths = Files.list(dir.resolve("catalog/files"))) {
                assertEquals(4, paths.filter(path -> !path.getFileName().toString().startsWith(".")).count(), "only two successful uploads should persist");
            }
            var status = client.send(HttpRequest.newBuilder(URI.create(base + "/api/files/storage/status"))
                    .header("Authorization", "Bearer fixture-token").GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, status.statusCode(), status.body());
            assertEquals(21, new ObjectMapper().readTree(status.body()).path("usedBytes").asLong());
            assertEquals(200, client.send(HttpRequest.newBuilder(URI.create(base + url)).header("Authorization", "Bearer fixture-token")
                    .DELETE().build(), HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(404, client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode());
        }
    }
    @Test void storageQuotaRejectsBeforeMultipartBodyIsRead() throws Exception {
        try (var boot = SpringApplication.run(LingyeApplication.class,
                "--server.port=0", "--server.address=127.0.0.1", "--spring.main.banner-mode=off",
                "--lingye.data=" + dir.resolve("quota"), "--spring.flyway.enabled=false",
                "--lingye.files.max-count=0", "--lingye.files.access-token=fixture-token",
                "--spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")) {
            int port = ((WebServerApplicationContext) boot).getWebServer().getPort();
            try (Socket socket = new Socket("127.0.0.1", port)) {
                socket.setSoTimeout(2000);
                socket.getOutputStream().write(("POST /api/files HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer fixture-token\r\n"
                        + "Content-Type: multipart/form-data; boundary=x\r\nContent-Length: 1000000\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                socket.getOutputStream().flush();
                String line = new java.io.BufferedReader(new java.io.InputStreamReader(socket.getInputStream())).readLine();
                assertTrue(line.contains("503"), line);
            }
            try (var paths = Files.list(dir.resolve("quota/files/.multipart"))) { assertEquals(0, paths.count()); }
        }
    }
    private HttpResponse<String> upload(HttpClient client, String base, String data, String field, String token) throws Exception {
        String body = "--fixture\r\nContent-Disposition: form-data; name=\"" + field + "\"; filename=\"sample.txt\"\r\nContent-Type: text/plain\r\n\r\n" + data + "\r\n--fixture--\r\n";
        return client.send(HttpRequest.newBuilder(URI.create(base + "/api/files")).timeout(Duration.ofSeconds(5))
                .header("Content-Type", "multipart/form-data; boundary=fixture").header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }
}
