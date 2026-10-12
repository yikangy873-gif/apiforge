package com.lingye.server.api;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.lingye.server.http.LingyeServer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class HttpApiTest {
    @Test
    void httpKeepsFieldsOnFailureAndHidesPassword(@TempDir Path dir) throws Exception {
        BackendFlowTest.Harness harness = new BackendFlowTest.Harness(dir);
        harness.tester.fail = true;
        LingyeServer server = new LingyeServer(harness.sources, harness.apis);
        int port = server.start(0);
        try {
            HttpClient client = HttpClient.newHttpClient();
            String body = "{\"name\":\"main\",\"dbType\":\"PostgreSQL\",\"host\":\"127.0.0.1\",\"port\":5432,\"database\":\"app\",\"schema\":\"public\",\"username\":\"lingye\",\"password\":\"fixture-password-not-real\",\"options\":{}}";
            HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/data-sources/test")).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            assertTrue(response.statusCode() >= 400);
            assertTrue(response.body().contains("密码认证失败"));
            assertTrue(response.body().contains("127.0.0.1"));
            assertFalse(response.body().contains("fixture-password-not-real"));
            assertTrue(harness.audit.lines().stream().noneMatch(line -> line.contains("fixture-password-not-real")));
        } finally {
            server.stop();
        }
    }
}
