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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

/** Both Boot routing paths must preserve a published JSON null on the wire and in call logs. */
class BootNullResponseTest {
    private final ObjectMapper json = new ObjectMapper();
    @TempDir Path dir;

    @Test void customRouteKeepsNullResponseAndCallLogInAgreement() throws Exception {
        assertNullResponse("custom", "/null-response");
    }

    @Test void prefixedRouteKeepsNullResponseAndCallLogInAgreement() throws Exception {
        assertNullResponse("prefixed", "/null-response");
    }

    private void assertNullResponse(String pathMode, String path) throws Exception {
        try (var pg = new IsolatedPostgres(dir.resolve("cluster"));
             var boot = SpringApplication.run(LingyeApplication.class,
                     "--server.port=0", "--server.address=127.0.0.1", "--spring.main.banner-mode=off",
                     "--lingye.data=" + dir.resolve("catalog").toAbsolutePath(),
                     "--spring.datasource.url=jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres",
                     "--spring.datasource.username=lingye", "--spring.datasource.password=fixture-password",
                     "--spring.flyway.enabled=false");
             var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            Platform platform = boot.getBean(Platform.class);
            String app = (String) platform.createApp(json.valueToTree(Map.of("name", "null-responses", "code", "nulls"))).get("id");
            JsonNode source = json.valueToTree(Map.of("name", "isolated-fixture", "host", "127.0.0.1", "port", pg.port,
                    "database", "postgres", "schema", "public", "username", "lingye", "password", "fixture-password"));
            assertEquals(true, platform.testConnection(source).get("ok"));
            String sourceId = (String) platform.createSource(source).get("id");
            ObjectNode endpoint = json.createObjectNode().put("name", "nullable").put("method", "POST")
                    .put("pathMode", pathMode).put("path", path).put("datasourceId", sourceId)
                    .put("sql", "SELECT 1 AS n WHERE FALSE").put("responseEncoding", "structured")
                    .put("responseScript", "return rows.singleOrNull()");
            endpoint.putArray("params");
            String endpointId = (String) platform.createEndpoint(app, endpoint).get("id");
            assertEquals("passed", platform.testEndpoint(app, endpointId, json.createObjectNode()).get("outcome"));
            assertEquals(true, platform.publish(app, endpointId).get("ok"));
            String requestPath = String.valueOf(platform.getEndpoint(app, endpointId).get("requestPath"));
            assertEquals("custom".equals(pathMode) ? path : "/api/open/nulls" + path, requestPath);
            int port = ((WebServerApplicationContext) boot).getWebServer().getPort();
            String requestId = "boot-null-" + pathMode;
            HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + requestPath))
                    .timeout(Duration.ofSeconds(5)).header("Content-Type", "application/json").header("X-Request-Id", requestId)
                    .POST(HttpRequest.BodyPublishers.ofString("{}")).build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            HttpResponse<String> logs = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/admin/call-logs"))
                    .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, logs.statusCode(), logs.body());
            JsonNode items = json.readTree(logs.body()).path("items");
            assertEquals(1, items.size(), logs.body());
            JsonNode logged = items.get(0);
            assertAll(
                    () -> assertEquals(200, response.statusCode(), response.body()),
                    () -> assertEquals("null", response.body(), pathMode + " must send JSON null"),
                    () -> assertEquals(requestId, response.headers().firstValue("X-Request-Id").orElse("")),
                    () -> assertEquals(requestId, logged.path("requestId").asString()),
                    () -> assertEquals(response.statusCode(), logged.path("httpStatus").asInt()),
                    () -> assertTrue(logged.has("responseBody"), "captured null must remain present"),
                    () -> assertTrue(logged.path("responseBody").isNull(), logged.toString()),
                    () -> assertEquals(json.readTree(response.body()), logged.get("responseBody"), "wire body and call log must agree"));
        }
    }
}
