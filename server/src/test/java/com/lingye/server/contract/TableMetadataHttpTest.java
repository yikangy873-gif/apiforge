package com.lingye.server.contract;

import com.lingye.server.support.TestServer;
import java.net.URI;
import java.net.ServerSocket;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class TableMetadataHttpTest {
    final ObjectMapper json = new ObjectMapper();
    final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    @TempDir Path dir;

    @Test void sqlTablesEndpointIsStaticAndDoesNotRequireDatabase() throws Exception {
        var fixture = new PublishOnlySnapshotTest();
        try (var platform = fixture.filePlatform(dir)) {
            var server = new TestServer(platform); int port = server.start(0);
            try {
                var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/sql/tables"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"sql\":\"SELECT * FROM ids_order io LEFT JOIN co_order co ON io.order_id=co.co_order_id\"}")).build();
                var response = http.send(req, HttpResponse.BodyHandlers.ofString());
                assertEquals(200, response.statusCode(), response.body());
                assertEquals(2, json.readTree(response.body()).path("tables").size());
            } finally { server.stop(); }
        }
    }

    @Test void slowMetadataConnectionDoesNotBlockExistingManagementRequests() throws Exception {
        var fixture = new PublishOnlySnapshotTest();
        var connected = new CountDownLatch(1);
        try (var stalled = new ServerSocket(0); var executor = Executors.newSingleThreadExecutor(); var platform = fixture.filePlatform(dir)) {
            stalled.setSoTimeout(6000);
            var body = json.valueToTree(Map.of("name", "stalled", "dbType", "postgresql", "host", "127.0.0.1", "port", stalled.getLocalPort(), "database", "postgres", "schema", "public", "username", "reader", "password", "fixture-password"));
            platform.testConnection(body); String ds = (String) platform.createSource(body).get("id");
            var server = new TestServer(platform); int port = server.start(0);
            executor.submit(() -> { try (var socket = stalled.accept()) { connected.countDown(); socket.getInputStream().read(); Thread.sleep(4500); } catch (Exception ignored) {} });
            try {
                var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/datasources/" + ds + "/tables")).timeout(Duration.ofSeconds(8)).GET().build();
                var pending = http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
                assertTrue(connected.await(3, TimeUnit.SECONDS), "metadata endpoint should open an independent connection");
                var apps = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/apps")).timeout(Duration.ofSeconds(1)).GET().build();
                assertEquals(200, http.send(apps, HttpResponse.BodyHandlers.ofString()).statusCode());
                assertTrue(pending.get(8, TimeUnit.SECONDS).statusCode() >= 400);
            } finally { server.stop(); stalled.close(); executor.shutdownNow(); }
        }
    }
}
