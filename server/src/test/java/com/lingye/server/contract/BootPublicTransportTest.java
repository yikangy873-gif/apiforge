package com.lingye.server.contract;

import com.lingye.server.bootstrap.LingyeApplication;
import com.lingye.server.bootstrap.web.PublicHttpConnector;
import com.lingye.server.bootstrap.web.PublicHttpsConnector;
import com.lingye.server.http.TestCertificates;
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
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

/** Boot 的两个对外连接器使用和旧入口相同的协议门禁。 */
class BootPublicTransportTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void bootChannelsEnforceTransportAndHideInfra(@TempDir Path dir) throws Exception {
        TestCertificates.Material material = TestCertificates.rsa(dir.resolve("certs"));
        Path catalog = dir.resolve("catalog");
        String app;
        String bothId;
        try (Platform platform = Platform.open(catalog)) {
            app = (String) platform.createApp(json.valueToTree(Map.of("name", "gate", "code", "gate"))).get("id");
            publish(platform, app, "https-only", "/https", null);
            publish(platform, app, "http-only", "/http", "http");
            bothId = publish(platform, app, "either", "/both", "both");
        }
        try (ConfigurableApplicationContext boot = SpringApplication.run(LingyeApplication.class,
                     "--server.port=0", "--server.address=127.0.0.1", "--spring.main.banner-mode=off",
                     "--lingye.data=" + catalog.toAbsolutePath(), "--spring.flyway.enabled=false",
                     "--spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
                     "--lingye.https.enabled=true", "--lingye.https.port=0", "--lingye.https.bind=127.0.0.1",
                     "--lingye.https.keystore=" + material.pkcs12().toAbsolutePath(),
                     "--lingye.https.keystore-password=" + TestCertificates.PASSWORD_TEXT,
                     "--lingye.public-http.enabled=true", "--lingye.public-http.port=0", "--lingye.public-http.bind=127.0.0.1");
             HttpClient secure = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                     .sslContext(TestCertificates.trust(material.pkcs12())).connectTimeout(Duration.ofSeconds(3)).build();
             HttpClient plain = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3)).build()) {
            int local = ((WebServerApplicationContext) boot).getWebServer().getPort();
            int httpsPort = boot.getBean(PublicHttpsConnector.class).port();
            int httpPort = boot.getBean(PublicHttpConnector.class).port();
            assertTrue(httpsPort > 0 && httpPort > 0);
            HttpResponse<String> httpsOnHttp = post(plain, "http://127.0.0.1:" + httpPort + "/api/open/gate/https", "{}");
            assertEquals(400, httpsOnHttp.statusCode(), httpsOnHttp.body());
            assertEquals("VALIDATION", json.readTree(httpsOnHttp.body()).path("code").asString());
            assertEquals("没有这个接口", json.readTree(httpsOnHttp.body()).path("message").asString());
            HttpResponse<String> httpOnHttps = post(secure, "https://127.0.0.1:" + httpsPort + "/api/open/gate/http", "{}");
            assertEquals(400, httpOnHttps.statusCode(), httpOnHttps.body());
            assertEquals("没有这个接口", json.readTree(httpOnHttps.body()).path("message").asString());
            assertEquals(200, post(secure, "https://127.0.0.1:" + httpsPort + "/api/open/gate/https", "{}").statusCode());
            assertEquals(200, post(plain, "http://127.0.0.1:" + httpPort + "/api/open/gate/http", "{}").statusCode());
            assertEquals(200, post(secure, "https://127.0.0.1:" + httpsPort + "/api/open/gate/both", "{}").statusCode());
            assertEquals(200, post(plain, "http://127.0.0.1:" + httpPort + "/api/open/gate/both", "{}").statusCode());
            assertEquals(200, post(plain, "http://127.0.0.1:" + local + "/api/open/gate/https", "{}").statusCode());
            assertEquals(200, post(plain, "http://127.0.0.1:" + local + "/api/open/gate/http", "{}").statusCode());
            HttpResponse<String> info = send(plain, "http://127.0.0.1:" + local + "/api/admin/infra/transport", "GET", null);
            assertEquals(200, info.statusCode(), info.body());
            JsonNode body = json.readTree(info.body());
            assertEquals(httpsPort, body.path("https").path("port").asInt());
            assertEquals("https://127.0.0.1:" + httpsPort, body.path("https").path("baseUrl").asString());
            assertEquals(httpPort, body.path("http").path("port").asInt());
            assertEquals("http://127.0.0.1:" + httpPort, body.path("http").path("baseUrl").asString());
            HttpResponse<String> detail = send(plain, "http://127.0.0.1:" + local + "/api/apps/" + app + "/endpoints/" + bothId, "GET", null);
            JsonNode both = json.readTree(detail.body());
            assertEquals("POST https://127.0.0.1:" + httpsPort + "/api/open/gate/both", both.path("callUrl").asString());
            assertEquals("POST http://127.0.0.1:" + httpPort + "/api/open/gate/both", both.path("callUrls").get(1).asString());
            for (int port : new int[] {httpsPort, httpPort}) {
                String scheme = port == httpsPort ? "https" : "http";
                HttpClient client = port == httpsPort ? secure : plain;
                HttpResponse<String> blocked = send(client, scheme + "://127.0.0.1:" + port + "/api/admin/infra/transport", "GET", null);
                assertEquals(404, blocked.statusCode(), blocked.body());
                assertEquals("NOT_FOUND", json.readTree(blocked.body()).path("code").asString());
            }
        }
    }

    @Test void bootRejectsPublicHttpPortConflictsAndIllegalPort(@TempDir Path dir) {
        String data = dir.resolve("catalog").toAbsolutePath().toString();
        RuntimeException sameLocal = assertThrows(RuntimeException.class, () -> SpringApplication.run(LingyeApplication.class,
                "--server.port=18092", "--server.address=127.0.0.1", "--spring.main.banner-mode=off",
                "--lingye.data=" + data, "--spring.flyway.enabled=false",
                "--spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
                "--lingye.public-http.enabled=true", "--lingye.public-http.port=18092", "--lingye.public-http.bind=127.0.0.1"));
        assertTrue(messages(sameLocal).contains("对外 HTTP 端口不能与本机端口相同"), messages(sameLocal));
        RuntimeException illegal = assertThrows(RuntimeException.class, () -> SpringApplication.run(LingyeApplication.class,
                "--server.port=0", "--server.address=127.0.0.1", "--spring.main.banner-mode=off",
                "--lingye.data=" + data, "--spring.flyway.enabled=false",
                "--spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
                "--lingye.public-http.enabled=true", "--lingye.public-http.port=70000"));
        assertTrue(messages(illegal).contains("对外 HTTP 端口必须是"), messages(illegal));
    }

    private String publish(Platform platform, String app, String name, String path, String transport) {
        ObjectNode body = json.createObjectNode().put("name", name).put("path", path).put("method", "POST")
                .put("sql", "").put("responseScript", "return [ok: true]");
        if (transport != null) body.put("transport", transport);
        String id = (String) platform.createEndpoint(app, body).get("id");
        assertEquals("passed", String.valueOf(platform.testEndpoint(app, id, json.createObjectNode()).get("outcome")));
        assertEquals(Boolean.TRUE, platform.publish(app, id).get("ok"));
        return id;
    }

    private static String messages(Throwable error) {
        StringBuilder text = new StringBuilder();
        for (Throwable current = error; current != null && current.getCause() != current; current = current.getCause()) {
            if (current.getMessage() != null) text.append(current.getMessage()).append('\n');
        }
        return text.toString();
    }

    private HttpResponse<String> post(HttpClient client, String url, String body) throws Exception {
        return send(client, url, "POST", body);
    }

    private HttpResponse<String> send(HttpClient client, String url, String method, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(8));
        if (body != null) request.header("Content-Type", "application/json");
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
