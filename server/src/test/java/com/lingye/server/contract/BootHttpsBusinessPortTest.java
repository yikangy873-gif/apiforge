package com.lingye.server.contract;

import com.lingye.server.bootstrap.LingyeApplication;
import com.lingye.server.bootstrap.web.PublicHttpsConnector;
import com.lingye.server.http.TestCertificates;
import com.lingye.server.support.IsolatedPostgres;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

class BootHttpsBusinessPortTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void httpsExposesPublishedCallAndRejectsEverythingElse(@TempDir Path dir) throws Exception {
        TestCertificates.Material material = TestCertificates.rsa(dir.resolve("certs"));
        Path catalog = dir.resolve("catalog");
        String app;
        String endpoint;
        try (Platform platform = Platform.open(catalog)) {
            app = (String) platform.createApp(json.valueToTree(Map.of("name", "https", "code", "httpsapp"))).get("id");
            ObjectNode config = json.createObjectNode().put("name", "echo").put("path", "/echo").put("method", "POST")
                    .put("sql", "").put("responseScript", "return [ok: true]");
            endpoint = (String) platform.createEndpoint(app, config).get("id");
            assertEquals("passed", String.valueOf(platform.testEndpoint(app, endpoint, json.createObjectNode()).get("outcome")));
            assertEquals(Boolean.TRUE, platform.publish(app, endpoint).get("ok"));
        }
        try (IsolatedPostgres pg = new IsolatedPostgres(dir);
             ConfigurableApplicationContext boot = SpringApplication.run(LingyeApplication.class,
                     "--server.port=0", "--server.address=127.0.0.1", "--spring.main.banner-mode=off",
                     "--lingye.data=" + catalog.toAbsolutePath(),
                     "--spring.datasource.url=jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres",
                     "--spring.datasource.username=lingye", "--spring.datasource.password=fixture-password",
                     "--spring.flyway.enabled=false",
                     "--lingye.https.enabled=true", "--lingye.https.port=0", "--lingye.https.bind=127.0.0.1",
                     "--lingye.https.keystore=" + material.pkcs12().toAbsolutePath(),
                     "--lingye.https.keystore-password=" + TestCertificates.PASSWORD_TEXT,
                     "--lingye.https.base-url=https://api.example.com:18443/");
             HttpClient https = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                     .sslContext(TestCertificates.trust(material.pkcs12())).connectTimeout(Duration.ofSeconds(3)).build();
             HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3)).build()) {
            int httpPort = ((WebServerApplicationContext) boot).getWebServer().getPort();
            int httpsPort = boot.getBean(PublicHttpsConnector.class).port();
            assertTrue(httpsPort > 0);
            HttpResponse<String> secure = send(https, "https://127.0.0.1:" + httpsPort + "/api/open/httpsapp/echo", "POST", "{}");
            HttpResponse<String> plain = send(http, "http://127.0.0.1:" + httpPort + "/api/open/httpsapp/echo", "POST", "{}");
            assertEquals(200, secure.statusCode(), secure.body());
            assertEquals(plain.statusCode(), secure.statusCode());
            assertEquals(plain.body(), secure.body());
            for (String path : List.of("/api/apps", "/actuator/health", "/", "/error")) {
                HttpResponse<String> blocked = send(https, "https://127.0.0.1:" + httpsPort + path, "GET", null);
                assertEquals(404, blocked.statusCode(), path + " " + blocked.body());
                JsonNode body = json.readTree(blocked.body());
                assertEquals("NOT_FOUND", body.path("code").asString(), blocked.body());
                assertEquals("没有这个接口", body.path("message").asString(), blocked.body());
                assertFalse(body.path("requestId").asString().isBlank(), blocked.body());
            }
            HttpResponse<String> apps = send(http, "http://127.0.0.1:" + httpPort + "/api/apps", "GET", null);
            assertEquals(200, apps.statusCode(), apps.body());
            assertTrue(apps.body().contains("httpsapp"), apps.body());
            HttpResponse<String> health = send(http, "http://127.0.0.1:" + httpPort + "/actuator/health", "GET", null);
            assertEquals(200, health.statusCode(), health.body());
            HttpResponse<String> detail = send(http, "http://127.0.0.1:" + httpPort + "/api/apps/" + app + "/endpoints/" + endpoint, "GET", null);
            assertEquals(200, detail.statusCode(), detail.body());
            assertEquals("POST https://api.example.com:18443/api/open/httpsapp/echo", json.readTree(detail.body()).path("callUrl").asString());
        }
    }

    @Test void bootRejectsEnabledHttpsWithoutCertificate(@TempDir Path dir) {
        RuntimeException error = assertThrows(RuntimeException.class, () -> SpringApplication.run(LingyeApplication.class,
                "--server.port=0", "--server.address=127.0.0.1", "--spring.main.banner-mode=off",
                "--lingye.data=" + dir.resolve("catalog").toAbsolutePath(), "--spring.flyway.enabled=false",
                "--spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
                "--lingye.https.enabled=true"));
        String message = messages(error);
        assertTrue(message.contains("必须配置"), message);
        assertFalse(message.contains("BEGIN PRIVATE KEY"), message);
        assertFalse(message.contains(TestCertificates.PASSWORD_TEXT), message);
    }

    private static String messages(Throwable error) {
        StringBuilder text = new StringBuilder();
        for (Throwable current = error; current != null && current.getCause() != current; current = current.getCause()) {
            if (current.getMessage() != null) text.append(current.getMessage()).append('\n');
        }
        return text.toString();
    }

    private HttpResponse<String> send(HttpClient client, String url, String method, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(8));
        if (body != null) request.header("Content-Type", "application/json");
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
