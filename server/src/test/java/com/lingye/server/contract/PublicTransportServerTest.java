package com.lingye.server.contract;

import com.lingye.server.support.TestServer;
import com.lingye.server.files.FileResourceProperties;
import com.lingye.server.http.HttpsSettings;
import com.lingye.server.http.PublicHttpSettings;
import com.lingye.server.http.RequestAdmission;
import com.lingye.server.http.TestCertificates;
import com.lingye.server.sqlagent.SqlAgentSettings;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

/** 旧入口上，发布协议只在重新发布后约束两个对外端口。 */
class PublicTransportServerTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void matrixLocalAndPublicPorts(@TempDir Path dir) throws Exception {
        TestCertificates.Material material = TestCertificates.rsa(dir.resolve("certs"));
        Platform platform = Platform.open(dir.resolve("catalog"));
        try (TestServer server = open(platform, https(material, "0", null), http("0", "127.0.0.1", null));
             HttpClient secure = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                     .sslContext(TestCertificates.trust(material.pkcs12())).connectTimeout(Duration.ofSeconds(3)).build();
             HttpClient plain = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3)).build()) {
            int local = server.start(0);
            int httpsPort = server.httpsPort();
            int httpPort = server.publicHttpPort();
            String app = app(platform);
            publish(platform, app, "https-only", "/https", null);
            publish(platform, app, "http-only", "/http", "http");
            String bothId = publish(platform, app, "either", "/both", "both");
            HttpResponse<String> missing = post(secure, "https://127.0.0.1:" + httpsPort + "/api/open/gate/missing", "{}", null);
            assertMiss(missing);
            long logs = logs(platform);
            HttpResponse<String> denied = post(plain, "http://127.0.0.1:" + httpPort + "/api/open/gate/https", "{}", "deny-key-0001");
            assertSameMiss(missing, denied);
            assertEquals(logs, logs(platform));
            assertEquals("not_found", status(plain, local, "POST", "/api/open/gate/https", "deny-key-0001"));
            HttpResponse<String> again = post(plain, "http://127.0.0.1:" + httpPort + "/api/open/gate/https", "{\"other\":true}", "deny-key-0001");
            assertSameMiss(missing, again);
            assertEquals("not_found", status(plain, local, "POST", "/api/open/gate/https", "deny-key-0001"));
            assertEquals(200, post(secure, "https://127.0.0.1:" + httpsPort + "/api/open/gate/https", "{}", null).statusCode());
            assertSameMiss(missing, post(secure, "https://127.0.0.1:" + httpsPort + "/api/open/gate/http", "{}", "deny-https-001"));
            assertEquals(200, post(plain, "http://127.0.0.1:" + httpPort + "/api/open/gate/http", "{}", null).statusCode());
            assertEquals(200, post(secure, "https://127.0.0.1:" + httpsPort + "/api/open/gate/both", "{}", null).statusCode());
            assertEquals(200, post(plain, "http://127.0.0.1:" + httpPort + "/api/open/gate/both", "{}", null).statusCode());
            for (String path : List.of("/api/open/gate/https", "/api/open/gate/http", "/api/open/gate/both"))
                assertEquals(200, post(plain, "http://127.0.0.1:" + local + path, "{}", null).statusCode(), path);
            HttpResponse<String> wrongMethod = send(secure, "https://127.0.0.1:" + httpsPort + "/api/open/gate/https", "GET", null, null);
            assertEquals(400, wrongMethod.statusCode(), wrongMethod.body());
            assertTrue(wrongMethod.body().contains("这个接口要用 POST 调用"), wrongMethod.body());
            assertSameMiss(missing, send(plain, "http://127.0.0.1:" + httpPort + "/api/open/gate/https", "GET", null, null));
            for (String path : List.of("/api/apps", "/api/admin/infra/transport", "/api/admin/call-logs", "/actuator/health", "/", "/error")) {
                assertNotFound(send(plain, "http://127.0.0.1:" + httpPort + path, "GET", null, null));
                assertNotFound(send(secure, "https://127.0.0.1:" + httpsPort + path, "GET", null, null));
            }
            assertNotFound(send(plain, "http://127.0.0.1:" + httpPort + "/api/open/gate/https", "HEAD", null, null));
            JsonNode info = json.readTree(send(plain, "http://127.0.0.1:" + local + "/api/admin/infra/transport", "GET", null, null).body());
            assertEquals(true, info.path("https").path("enabled").asBoolean());
            assertEquals(httpsPort, info.path("https").path("port").asInt());
            assertEquals("https://127.0.0.1:" + httpsPort, info.path("https").path("baseUrl").asString());
            assertEquals(true, info.path("http").path("enabled").asBoolean());
            assertEquals(httpPort, info.path("http").path("port").asInt());
            assertEquals("http://127.0.0.1:" + httpPort, info.path("http").path("baseUrl").asString());
            JsonNode both = json.readTree(send(plain, "http://127.0.0.1:" + local + "/api/apps/" + app + "/endpoints/" + bothId, "GET", null, null).body());
            assertEquals("POST https://127.0.0.1:" + httpsPort + "/api/open/gate/both", both.path("callUrl").asString());
            assertEquals(2, both.path("callUrls").size());
            assertEquals(both.path("callUrl").asString(), both.path("callUrls").get(0).asString());
        }
    }

    @Test void draftTransportDoesNotChangeLiveUntilPublishOrRollback(@TempDir Path dir) throws Exception {
        TestCertificates.Material material = TestCertificates.rsa(dir.resolve("certs"));
        Platform platform = Platform.open(dir.resolve("catalog"));
        try (TestServer server = open(platform, https(material, "0", null), http("0", "127.0.0.1", null));
             HttpClient secure = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                     .sslContext(TestCertificates.trust(material.pkcs12())).connectTimeout(Duration.ofSeconds(3)).build();
             HttpClient plain = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3)).build()) {
            server.start(0);
            int httpsPort = server.httpsPort();
            int httpPort = server.publicHttpPort();
            String app = app(platform);
            String id = publish(platform, app, "echo", "/echo", null);
            String first = (String) platform.getEndpoint(app, id).get("publishedRevisionId");
            assertEquals(200, post(secure, "https://127.0.0.1:" + httpsPort + "/api/open/gate/echo", "{}", null).statusCode());
            platform.updateEndpoint(app, id, edit(platform, app, id).put("transport", "http"));
            assertEquals("http", platform.getEndpoint(app, id).get("transport"));
            assertEquals("https", json.valueToTree(platform.getEndpoint(app, id).get("publishedContract")).path("transport").asString());
            assertEquals(true, platform.getEndpoint(app, id).get("draftDiffersFromPublished"));
            assertEquals(200, post(secure, "https://127.0.0.1:" + httpsPort + "/api/open/gate/echo", "{}", null).statusCode());
            assertEquals(400, post(plain, "http://127.0.0.1:" + httpPort + "/api/open/gate/echo", "{}", null).statusCode());
            assertEquals("passed", String.valueOf(platform.testEndpoint(app, id, json.createObjectNode()).get("outcome")));
            assertEquals(Boolean.TRUE, platform.publish(app, id).get("ok"));
            assertEquals(400, post(secure, "https://127.0.0.1:" + httpsPort + "/api/open/gate/echo", "{}", null).statusCode());
            assertEquals(200, post(plain, "http://127.0.0.1:" + httpPort + "/api/open/gate/echo", "{}", null).statusCode());
            Map<String, Object> rolled = platform.rollbackAndPublish(app, id, json.valueToTree(Map.of(
                    "revisionId", first, "rowVersion", ((Number) platform.getEndpoint(app, id).get("rowVersion")).longValue())));
            assertEquals(Boolean.TRUE, rolled.get("ok"), rolled.toString());
            assertEquals("https", json.valueToTree(platform.getEndpoint(app, id).get("publishedContract")).path("transport").asString());
            assertEquals(200, post(secure, "https://127.0.0.1:" + httpsPort + "/api/open/gate/echo", "{}", null).statusCode());
            assertEquals(400, post(plain, "http://127.0.0.1:" + httpPort + "/api/open/gate/echo", "{}", null).statusCode());
        }
    }

    @Test void conflictingOrIllegalPublicHttpFailsStartup(@TempDir Path dir) throws Exception {
        TestCertificates.Material material = TestCertificates.rsa(dir.resolve("certs"));
        var badPort = assertThrows(IllegalArgumentException.class, () -> PublicHttpSettings.from(Map.of(
                "LINGYE_PUBLIC_HTTP_ENABLED", "true", "LINGYE_PUBLIC_HTTP_PORT", "70000")));
        assertTrue(badPort.getMessage().contains("对外 HTTP 端口必须是"), badPort.getMessage());
        var badBind = assertThrows(IllegalArgumentException.class, () -> PublicHttpSettings.from(Map.of(
                "LINGYE_PUBLIC_HTTP_ENABLED", "true", "LINGYE_PUBLIC_HTTP_BIND", "bad host")));
        assertTrue(badBind.getMessage().contains("对外 HTTP 监听地址无效"), badBind.getMessage());
        String secret = "https://user:pw-public-9f3a@api.example.com";
        var badBase = assertThrows(IllegalArgumentException.class, () -> PublicHttpSettings.from(Map.of(
                "LINGYE_PUBLIC_HTTP_ENABLED", "true", "LINGYE_PUBLIC_HTTP_BASE_URL", secret)));
        assertTrue(badBase.getMessage().contains("只允许 http"), badBase.getMessage());
        assertFalse(badBase.getMessage().contains(secret), badBase.getMessage());
        assertFalse(badBase.getMessage().contains("pw-public-9f3a"), badBase.getMessage());
        PublicHttpSettings ignored = PublicHttpSettings.from(Map.of(
                "LINGYE_PUBLIC_HTTP_ENABLED", "false", "LINGYE_PUBLIC_HTTP_PORT", "70000",
                "LINGYE_PUBLIC_HTTP_BASE_URL", secret));
        assertFalse(ignored.enabled());
        assertNull(ignored.publicBaseUrl());
        int shared = ephemeral();
        Platform platform = Platform.open(dir.resolve("local"));
        TestServer sameLocal = open(platform, HttpsSettings.from(Map.of()), http(Integer.toString(shared), "127.0.0.1", null));
        try {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> sameLocal.start(shared));
            assertTrue(error.getMessage().contains("对外 HTTP 端口不能与本机端口相同"), error.getMessage());
            assertFalse(listening(shared));
        } finally { sameLocal.stop(); }
        Platform second = Platform.open(dir.resolve("pair"));
        TestServer samePublic = open(second, https(material, Integer.toString(shared), null), http(Integer.toString(shared), "0.0.0.0", null));
        try {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> samePublic.start(0));
            assertTrue(error.getMessage().contains("对外 HTTP 端口不能与 HTTPS 端口相同"), error.getMessage());
            assertFalse(listening(shared));
        } finally { samePublic.stop(); }
        TestCertificates.Material stopped = TestCertificates.rsa(dir.resolve("stop"));
        Platform third = Platform.open(dir.resolve("stop"));
        TestServer server = open(third, https(stopped, "0", null), http("0", "127.0.0.1", null));
        server.start(0);
        int httpPort = server.publicHttpPort();
        int httpsPort = server.httpsPort();
        server.stop();
        assertFalse(listening(httpPort));
        assertFalse(listening(httpsPort));
    }

    private TestServer open(Platform platform, HttpsSettings https, PublicHttpSettings http) {
        return new TestServer(platform, RequestAdmission.Limits.configured(), SqlAgentSettings.from(Map.of()),
                FileResourceProperties.from(Map.of()), https, http);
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

    private ObjectNode edit(Platform platform, String app, String id) {
        Map<String, Object> current = platform.getEndpoint(app, id);
        return json.createObjectNode().put("name", String.valueOf(current.get("name"))).put("path", String.valueOf(current.get("path")))
                .put("method", "POST").put("sql", "").put("responseScript", "return [ok: true]")
                .put("rowVersion", ((Number) current.get("rowVersion")).longValue());
    }

    private static String app(Platform platform) {
        return (String) platform.createApp(new ObjectMapper().valueToTree(Map.of("name", "gate", "code", "gate"))).get("id");
    }

    private long logs(Platform platform) {
        return ((Number) platform.listCallLogs(null, null, null, "20", "0").get("total")).longValue();
    }

    private void assertMiss(HttpResponse<String> response) throws Exception {
        assertEquals(400, response.statusCode(), response.body());
        JsonNode body = json.readTree(response.body());
        assertEquals("VALIDATION", body.path("code").asString(), response.body());
        assertEquals("没有这个接口", body.path("message").asString(), response.body());
        assertFalse(body.path("requestId").asString().isBlank(), response.body());
        assertFalse(body.has("field"), response.body());
    }

    private void assertSameMiss(HttpResponse<String> expected, HttpResponse<String> actual) throws Exception {
        assertMiss(actual);
        assertEquals(json.readTree(expected.body()).path("code").asString(), json.readTree(actual.body()).path("code").asString());
        assertEquals(json.readTree(expected.body()).path("message").asString(), json.readTree(actual.body()).path("message").asString());
        assertFalse(actual.body().contains("请重新发布"), actual.body());
        assertFalse(actual.body().contains("要用"), actual.body());
    }

    private void assertNotFound(HttpResponse<String> response) throws Exception {
        assertEquals(404, response.statusCode(), response.body());
        if ("HEAD".equals(response.request().method())) return;
        JsonNode body = json.readTree(response.body());
        assertEquals("NOT_FOUND", body.path("code").asString(), response.body());
        assertEquals("没有这个接口", body.path("message").asString(), response.body());
    }

    private String status(HttpClient client, int port, String method, String path, String key) throws Exception {
        HttpResponse<String> response = send(client, "http://127.0.0.1:" + port + "/api/admin/invocations/status", "POST",
                json.writeValueAsString(Map.of("method", method, "path", path, "key", key)), null);
        assertEquals(200, response.statusCode(), response.body());
        return json.readTree(response.body()).path("state").asString();
    }

    private HttpResponse<String> post(HttpClient client, String url, String body, String key) throws Exception {
        return send(client, url, "POST", body, key);
    }

    private HttpResponse<String> send(HttpClient client, String url, String method, String body, String key) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(8));
        if (body != null || "POST".equals(method)) request.header("Content-Type", "application/json");
        if (key != null) request.header("Idempotency-Key", key);
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpsSettings https(TestCertificates.Material material, String port, String base) {
        Map<String, String> values = new LinkedHashMap<>();
        values.put("LINGYE_HTTPS_ENABLED", "true");
        values.put("LINGYE_HTTPS_PORT", port);
        values.put("LINGYE_HTTPS_BIND", "127.0.0.1");
        values.put("LINGYE_HTTPS_CERT", material.certificatePem().toString());
        values.put("LINGYE_HTTPS_KEY", material.privateKeyPem().toString());
        if (base != null) values.put("LINGYE_HTTPS_BASE_URL", base);
        return HttpsSettings.from(values);
    }

    private static PublicHttpSettings http(String port, String bind, String base) {
        Map<String, String> values = new LinkedHashMap<>();
        values.put("LINGYE_PUBLIC_HTTP_ENABLED", "true");
        values.put("LINGYE_PUBLIC_HTTP_PORT", port);
        values.put("LINGYE_PUBLIC_HTTP_BIND", bind);
        if (base != null) values.put("LINGYE_PUBLIC_HTTP_BASE_URL", base);
        return PublicHttpSettings.from(values);
    }

    private static int ephemeral() throws IOException {
        try (ServerSocket socket = new ServerSocket()) {
            socket.bind(new InetSocketAddress("127.0.0.1", 0));
            return socket.getLocalPort();
        }
    }

    private static boolean listening(int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 400);
            return true;
        } catch (IOException error) {
            return false;
        }
    }
}
