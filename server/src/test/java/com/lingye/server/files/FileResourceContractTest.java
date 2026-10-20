package com.lingye.server.files;

import com.lingye.server.contract.ContractServer;
import com.lingye.server.contract.Platform;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.datasource.PgConnectionTester;
import com.lingye.server.http.RequestAdmission;
import com.lingye.server.sqlagent.SqlAgentSettings;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class FileResourceContractTest {
    @TempDir Path dir;

    @Test void environmentConfigurationHasSharedDefaultsAndValidatesLimits() {
        var defaults = FileResourceProperties.from(Map.of());
        assertEquals(10 * 1024 * 1024, defaults.getMaxBytes());
        assertEquals(dir.resolve("files"), defaults.resolveStorage(dir));
        assertEquals("", defaults.getAccessToken());
        var configured = FileResourceProperties.from(Map.of("LINGYE_FILE_MAX_BYTES", "16", "LINGYE_FILE_ACCESS_TOKEN", "fixture",
                "LINGYE_FILE_STORAGE_DIR", dir.resolve("custom").toString()));
        assertEquals(16, configured.getMaxBytes());
        assertEquals("fixture", configured.getAccessToken());
        assertEquals(dir.resolve("custom"), configured.resolveStorage(dir));
        for (String invalid : new String[]{"0", "-1", "invalid", Long.toString(Long.MAX_VALUE)})
            assertThrows(IllegalArgumentException.class, () -> FileResourceProperties.from(Map.of("LINGYE_FILE_MAX_BYTES", invalid)));
    }

    @Test void contractServerRoutesIndependentFilesAndKeepsManagementWorking() throws Exception {
        var config = FileResourceProperties.from(Map.of("LINGYE_FILE_MAX_BYTES", "16", "LINGYE_FILE_ACCESS_TOKEN", "fixture"));
        try (var server = new ContractServer(platform(), RequestAdmission.Limits.configured(), SqlAgentSettings.from(Map.of()), config);
             var client = HttpClient.newHttpClient()) {
            String base = "http://127.0.0.1:" + server.start(0);
            assertTrue(RequestAdmission.management("/api/files"));
            assertTrue(RequestAdmission.management("/api/files/id"));
            assertEquals(401, client.send(HttpRequest.newBuilder(URI.create(base + "/api/files/id")).GET().build(), HttpResponse.BodyHandlers.ofString()).statusCode());
            String body = "--x\r\nContent-Disposition: form-data; name=\"file\"; filename=\"sample.txt\"\r\nContent-Type: text/plain\r\n\r\nhello\r\n--x--\r\n";
            var result = client.send(HttpRequest.newBuilder(URI.create(base + "/api/files")).timeout(Duration.ofSeconds(5))
                    .header("Authorization", "Bearer fixture").header("Content-Type", "multipart/form-data; boundary=x")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(201, result.statusCode(), result.body());
            String location = result.headers().firstValue("Location").orElseThrow();
            var downloaded = client.send(HttpRequest.newBuilder(URI.create(base + location)).header("Authorization", "Bearer fixture").GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, downloaded.statusCode());
            assertEquals("hello", downloaded.body());
            assertEquals(200, client.send(HttpRequest.newBuilder(URI.create(base + "/api/apps")).GET().build(), HttpResponse.BodyHandlers.ofString()).statusCode());
            try (var paths = Files.list(dir.resolve("files"))) { assertEquals(2, paths.filter(path -> !path.getFileName().toString().startsWith(".")).count()); }
        }
    }

    @Test void defaultContractServerLeavesFileAccessDisabled() throws Exception {
        try (var server = new ContractServer(platform(), RequestAdmission.Limits.configured(), SqlAgentSettings.from(Map.of()), FileResourceProperties.from(Map.of()));
             var client = HttpClient.newHttpClient()) {
            String base = "http://127.0.0.1:" + server.start(0);
            var result = client.send(HttpRequest.newBuilder(URI.create(base + "/api/files/id")).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(503, result.statusCode());
            assertTrue(result.body().contains("FILE_STORAGE_NOT_CONFIGURED"));
        }
    }

    private Platform platform() { return new Platform(dir, new PgConnectionTester(), new VersionRegistry(dir.resolve("versions.json")), null); }
}
