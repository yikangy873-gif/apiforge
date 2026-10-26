package com.lingye.server.contract;

import com.lingye.server.support.TestServer;
import com.lingye.server.files.FileResourceProperties;
import com.lingye.server.http.HttpsSettings;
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
import javax.net.ssl.SSLSocket;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

class ContractHttpsServerTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void disabledDoesNotOpenHttps(@TempDir Path dir) throws Exception {
        Map<String, String> values = new LinkedHashMap<>();
        values.put("LINGYE_HTTPS_ENABLED", "false");
        values.put("LINGYE_HTTPS_PORT", "70000");
        values.put("LINGYE_HTTPS_CERT", dir.resolve("missing.pem").toString());
        try (TestServer server = open(dir, HttpsSettings.from(values))) {
            int port = server.start(0);
            assertThrows(IllegalStateException.class, server::httpsPort);
            HttpResponse<String> apps = http(port, "GET", "/api/apps", null, null);
            assertEquals(200, apps.statusCode(), apps.body());
            assertEquals("[]", apps.body());
        }
    }

    @Test void publishedPemCallMatchesHttpAndRecordsLoopback(@TempDir Path dir) throws Exception {
        TestCertificates.Material material = TestCertificates.rsa(dir.resolve("certs"));
        try (TestServer server = open(dir, HttpsSettings.from(pem(material)));
             HttpClient https = client(TestCertificates.trust(material.pkcs12()))) {
            int httpPort = server.start(0);
            String secureCall = "POST https://127.0.0.1:" + server.httpsPort() + "/api/open/httpsapp/echo";
            Published published = publish(serverPlatform(server), secureCall);
            HttpResponse<String> secure = https(https, server.httpsPort(), "POST", "/api/open/httpsapp/echo", "{}", "https-echo-1");
            assertEquals(200, secure.statusCode(), secure.body());
            HttpResponse<String> logs = http(httpPort, "GET", "/api/admin/call-logs", null, null);
            assertEquals(200, logs.statusCode(), logs.body());
            JsonNode items = json.readTree(logs.body()).path("items");
            boolean found = false;
            for (JsonNode item : items) {
                if (!"https-echo-1".equals(item.path("requestId").asString())) continue;
                assertEquals("127.0.0.1", item.path("clientAddress").asString(), item.toString());
                found = true;
            }
            assertTrue(found, logs.body());
            HttpResponse<String> plain = http(httpPort, "POST", "/api/open/httpsapp/echo", "{}", "http-echo-1");
            assertEquals(secure.statusCode(), plain.statusCode());
            assertEquals(secure.body(), plain.body());
            assertEquals(secureCall, published.callUrl());
        }
    }

    @Test void publishedPkcs12CallMatchesHttp(@TempDir Path dir) throws Exception {
        TestCertificates.Material material = TestCertificates.rsa(dir.resolve("certs"));
        try (TestServer server = open(dir, HttpsSettings.from(pkcs12(material.pkcs12())));
             HttpClient https = client(TestCertificates.trust(material.pkcs12()))) {
            int httpPort = server.start(0);
            publish(serverPlatform(server), "POST https://127.0.0.1:" + server.httpsPort() + "/api/open/httpsapp/echo");
            HttpResponse<String> secure = https(https, server.httpsPort(), "POST", "/api/open/httpsapp/echo", "{}", null);
            HttpResponse<String> plain = http(httpPort, "POST", "/api/open/httpsapp/echo", "{}", null);
            assertEquals(200, secure.statusCode(), secure.body());
            assertEquals(plain.statusCode(), secure.statusCode());
            assertEquals(plain.body(), secure.body());
        }
    }

    @Test void httpsRejectsManagementWhileHttpRemains(@TempDir Path dir) throws Exception {
        TestCertificates.Material material = TestCertificates.rsa(dir.resolve("certs"));
        try (TestServer server = open(dir, HttpsSettings.from(pem(material)));
             HttpClient https = client(TestCertificates.trust(material.pkcs12()))) {
            int httpPort = server.start(0);
            int httpsPort = server.httpsPort();
            publish(serverPlatform(server), "POST https://127.0.0.1:" + httpsPort + "/api/open/httpsapp/echo");
            int before = json.readTree(http(httpPort, "GET", "/api/apps", null, null).body()).size();
            HttpResponse<String> sneak = https(https, httpsPort, "POST", "/api/apps", "{\"name\":\"sneak\",\"code\":\"sneak\"}", "sneak-1");
            assertNotFound(sneak);
            assertEquals(before, json.readTree(http(httpPort, "GET", "/api/apps", null, null).body()).size());
            for (var probe : List.of(
                    new Probe("GET", "/api/apps", null, 200),
                    new Probe("GET", "/api/datasources", null, 200),
                    new Probe("GET", "/api/admin/call-logs", null, 200),
                    new Probe("POST", "/api/admin/invocations/status", "{\"method\":\"POST\",\"path\":\"/api/open/httpsapp/echo\",\"key\":\"missing-key\"}", 200),
                    new Probe("POST", "/api/admin/invocations/resolve", "{\"method\":\"POST\",\"path\":\"/api/open/httpsapp/echo\",\"key\":\"missing-key\"}", 400),
                    new Probe("POST", "/api/admin/infra/idempotency/capacity", "{}", 400),
                    new Probe("GET", "/api/sql/agent/status", null, 200),
                    new Probe("GET", "/api/files", null, 503),
                    new Probe("GET", "/api/cache/published/status", null, 200),
                    // Boot 在本机端口提供健康检查；对外 HTTPS 端口仍为 404。
                    new Probe("GET", "/actuator/health", null, 200))) {
                HttpResponse<String> blocked = https(https, httpsPort, probe.method(), probe.path(), probe.body(), "gate-1");
                assertNotFound(blocked);
                HttpResponse<String> allowed = http(httpPort, probe.method(), probe.path(), probe.body(), null);
                assertEquals(probe.httpStatus(), allowed.statusCode(), probe.path() + " " + allowed.body());
            }
            assertEquals("UP", json.readTree(http(httpPort, "GET", "/actuator/health", null, null).body()).path("status").asString());
            assertNotFound(https(https, httpsPort, "HEAD", "/api/open/httpsapp/echo", null, "head-1"));
            assertNotFound(https(https, httpsPort, "OPTIONS", "/api/open/httpsapp/echo", null, "options-1"));
            assertNotFound(https(https, httpsPort, "GET", "/api/open/%2e%2e/api/apps", null, "encoded-1"));
        }
    }

    @Test void clientAuthNoneSucceedsAndNeedRequiresClientCertificate(@TempDir Path dir) throws Exception {
        TestCertificates.Material material = TestCertificates.rsa(dir.resolve("certs"));
        TestCertificates.ClientIdentity clientIdentity = TestCertificates.client(dir.resolve("client"));
        Map<String, String> mutual = pkcs12(material.pkcs12());
        mutual.put("LINGYE_HTTPS_CLIENT_AUTH", "need");
        mutual.put("LINGYE_HTTPS_CLIENT_CA", clientIdentity.caPem().toString());
        try (TestServer server = open(dir, HttpsSettings.from(mutual))) {
            int httpPort = server.start(0);
            int httpsPort = server.httpsPort();
            publish(serverPlatform(server), "POST https://127.0.0.1:" + httpsPort + "/api/open/httpsapp/echo");
            try (HttpClient anonymous = client(TestCertificates.trust(material.pkcs12()))) {
                assertThrows(IOException.class, () -> https(anonymous, httpsPort, "POST", "/api/open/httpsapp/echo", "{}", null));
            }
            try (HttpClient trusted = client(TestCertificates.client(material.pkcs12(), clientIdentity.pkcs12()))) {
                HttpResponse<String> secure = https(trusted, httpsPort, "POST", "/api/open/httpsapp/echo", "{}", null);
                HttpResponse<String> plain = http(httpPort, "POST", "/api/open/httpsapp/echo", "{}", null);
                assertEquals(200, secure.statusCode(), secure.body());
                assertEquals(plain.body(), secure.body());
            }
        }
    }

    @Test void plaintextHttpAndTls11AreRejected(@TempDir Path dir) throws Exception {
        TestCertificates.Material material = TestCertificates.rsa(dir.resolve("certs"));
        try (TestServer server = open(dir, HttpsSettings.from(pem(material)))) {
            server.start(0);
            int httpsPort = server.httpsPort();
            assertFalse(plaintextAccepted(httpsPort));
            try (SSLSocket socket = (SSLSocket) TestCertificates.trust(material.pkcs12()).getSocketFactory().createSocket()) {
                try {
                    socket.setEnabledProtocols(new String[] {"TLSv1.1"});
                } catch (IllegalArgumentException error) {
                    Assumptions.abort("JDK 无法构造仅 TLSv1.1 的客户端: " + error.getMessage());
                }
                socket.connect(new InetSocketAddress("127.0.0.1", httpsPort), 1000);
                socket.setSoTimeout(1500);
                assertThrows(IOException.class, socket::startHandshake);
            }
        }
    }

    @Test void failedHttpsStartDoesNotLeaveHttpListening(@TempDir Path dir) throws Exception {
        TestCertificates.Material material = TestCertificates.rsa(dir.resolve("certs"));
        try (ServerSocket held = new ServerSocket()) {
            held.bind(new InetSocketAddress("127.0.0.1", 0));
            Map<String, String> values = pkcs12(material.pkcs12());
            values.put("LINGYE_HTTPS_PORT", Integer.toString(held.getLocalPort()));
            int httpPort;
            try (ServerSocket http = new ServerSocket()) {
                http.bind(new InetSocketAddress("127.0.0.1", 0));
                httpPort = http.getLocalPort();
            }
            TestServer server = open(dir, HttpsSettings.from(values));
            try {
                assertThrows(IOException.class, () -> server.start(httpPort));
                assertThrows(IOException.class, () -> {
                    try (Socket socket = new Socket()) {
                        socket.connect(new InetSocketAddress("127.0.0.1", httpPort), 400);
                    }
                });
            } finally { server.stop(); }
        }
    }

    @Test void stopClosesHttpsPort(@TempDir Path dir) throws Exception {
        TestCertificates.Material material = TestCertificates.rsa(dir.resolve("certs"));
        TestServer server = open(dir, HttpsSettings.from(pkcs12(material.pkcs12())));
        server.start(0);
        int httpsPort = server.httpsPort();
        server.stop();
        assertThrows(IOException.class, () -> {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.1", httpsPort), 400);
            }
        });
    }

    @Test void publicBaseUrlOverridesCallAddress(@TempDir Path dir) throws Exception {
        Map<String, String> values = new LinkedHashMap<>();
        values.put("LINGYE_HTTPS_BASE_URL", "https://api.example.com:18443/");
        try (TestServer server = open(dir.resolve("prefixed"), HttpsSettings.from(values))) {
            server.start(0);
            Published published = publish(serverPlatform(server), "POST https://api.example.com:18443/api/open/httpsapp/echo");
            assertEquals("POST https://api.example.com:18443/api/open/httpsapp/echo", published.callUrl());
        }
        try (Platform platform = Platform.open(dir.resolve("setter"))) {
            platform.setPublicBaseUrl("https://api.example.com:18443");
            String app = (String) platform.createApp(json.valueToTree(Map.of("name", "https", "code", "httpsapp"))).get("id");
            String endpoint = createEcho(platform, app);
            assertEquals("POST https://api.example.com:18443/api/open/httpsapp/echo", platform.publish(app, endpoint).get("callUrl"));
            platform.setPublicBaseUrl(" ");
            assertEquals("POST http://127.0.0.1:18080/api/open/httpsapp/echo", String.valueOf(platform.getEndpoint(app, endpoint).get("callUrl")));
        }
    }

    private TestServer open(Path dir, HttpsSettings settings) {
        return new TestServer(Platform.open(dir.resolve("catalog")), RequestAdmission.Limits.configured(),
                SqlAgentSettings.from(Map.of()), FileResourceProperties.from(Map.of()), settings);
    }

    /** 测试夹具持有的是刚交给 TestServer 的同一个 Platform。 */
    private Platform serverPlatform(TestServer server) {
        try {
            var field = TestServer.class.getDeclaredField("platform");
            field.setAccessible(true);
            return (Platform) field.get(server);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException(error);
        }
    }

    private Published publish(Platform platform, String expectedCallUrl) {
        String app = (String) platform.createApp(json.valueToTree(Map.of("name", "https", "code", "httpsapp"))).get("id");
        String endpoint = createEcho(platform, app);
        Map<String, Object> receipt = platform.publish(app, endpoint);
        assertEquals(Boolean.TRUE, receipt.get("ok"), receipt.toString());
        String callUrl = String.valueOf(receipt.get("callUrl"));
        assertEquals(expectedCallUrl, callUrl);
        return new Published(callUrl);
    }

    private String createEcho(Platform platform, String app) {
        ObjectNode config = json.createObjectNode().put("name", "echo").put("path", "/echo").put("method", "POST")
                .put("sql", "").put("responseScript", "return [ok: true]");
        String endpoint = (String) platform.createEndpoint(app, config).get("id");
        assertEquals("passed", String.valueOf(platform.testEndpoint(app, endpoint, json.createObjectNode()).get("outcome")));
        return endpoint;
    }

    private void assertNotFound(HttpResponse<String> response) throws Exception {
        assertEquals(404, response.statusCode(), response.body());
        if ("HEAD".equals(response.request().method())) return;
        JsonNode body = json.readTree(response.body());
        assertEquals("NOT_FOUND", body.path("code").asString(), response.body());
        assertEquals("没有这个接口", body.path("message").asString(), response.body());
        assertFalse(body.path("requestId").asString().isBlank(), response.body());
        assertEquals(body.path("requestId").asString(), response.headers().firstValue("X-Request-Id").orElseThrow());
    }

    private HttpResponse<String> http(int port, String method, String path, String body, String requestId) throws Exception {
        try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3)).build()) {
            return send(client, "http://127.0.0.1:" + port + path, method, body, requestId);
        }
    }

    private HttpResponse<String> https(HttpClient client, int port, String method, String path, String body, String requestId) throws Exception {
        return send(client, "https://127.0.0.1:" + port + path, method, body, requestId);
    }

    private HttpResponse<String> send(HttpClient client, String url, String method, String body, String requestId) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5));
        if (requestId != null) request.header("X-Request-Id", requestId);
        if (body != null) request.header("Content-Type", "application/json");
        HttpRequest.BodyPublisher publisher = body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body);
        request.method(method, publisher);
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpClient client(javax.net.ssl.SSLContext context) {
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).sslContext(context).connectTimeout(Duration.ofSeconds(3)).build();
    }

    private static boolean plaintextAccepted(int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 1000);
            socket.setSoTimeout(1500);
            socket.getOutputStream().write("GET /api/apps HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            // Tomcat 对 TLS 端口上的明文只回 400“需要 TLS”，不提供任何业务内容；其余 HTTP 应答才算被接受。
            byte[] prefix = socket.getInputStream().readNBytes(12);
            String status = new String(prefix, java.nio.charset.StandardCharsets.US_ASCII);
            return status.startsWith("HTTP/") && !status.endsWith(" 400");
        } catch (IOException error) {
            return false;
        }
    }

    private static Map<String, String> pem(TestCertificates.Material material) {
        Map<String, String> values = base();
        values.put("LINGYE_HTTPS_CERT", material.certificatePem().toString());
        values.put("LINGYE_HTTPS_KEY", material.privateKeyPem().toString());
        values.put("LINGYE_HTTPS_CLIENT_AUTH", "none");
        return values;
    }

    private static Map<String, String> pkcs12(Path file) {
        Map<String, String> values = base();
        values.put("LINGYE_HTTPS_KEYSTORE", file.toString());
        values.put("LINGYE_HTTPS_KEYSTORE_PASSWORD", TestCertificates.PASSWORD_TEXT);
        return values;
    }

    private static Map<String, String> base() {
        Map<String, String> values = new LinkedHashMap<>();
        values.put("LINGYE_HTTPS_ENABLED", "true");
        values.put("LINGYE_HTTPS_PORT", "0");
        values.put("LINGYE_HTTPS_BIND", "127.0.0.1");
        return values;
    }

    private record Published(String callUrl) {}
    private record Probe(String method, String path, String body, int httpStatus) {}
}
