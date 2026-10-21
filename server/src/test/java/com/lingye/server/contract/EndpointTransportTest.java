package com.lingye.server.contract;

import com.lingye.server.RuleException;
import com.lingye.server.http.EndpointTransport;
import com.lingye.server.http.HttpsSettings;
import com.lingye.server.http.PublicHttpSettings;
import com.lingye.server.http.TestCertificates;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

/** 发布协议的默认值必须保持原有调用地址和配置指纹。 */
class EndpointTransportTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void defaultRouteStampMatchesThePreviousText() {
        assertEquals("", EndpointRoutePolicy.routeStamp("prefixed", 200));
        assertEquals(EndpointRoutePolicy.routeStamp("prefixed", 200), EndpointRoutePolicy.routeStamp("prefixed", 200, "https"));
        assertEquals(EndpointRoutePolicy.routeStamp("prefixed", 200), EndpointRoutePolicy.routeStamp("prefixed", 200, null));
        assertEquals(EndpointRoutePolicy.routeStamp("prefixed", 200), EndpointRoutePolicy.routeStamp("prefixed", 200, "legacy"));
        assertEquals(EndpointRoutePolicy.routeStamp("custom", 201), EndpointRoutePolicy.routeStamp("custom", 201, "https"));
        assertEquals("\nhttp-route:custom:201", EndpointRoutePolicy.routeStamp("custom", 201, "https"));
    }

    @Test void nonDefaultTransportAppendsStamp() {
        assertEquals("\nhttp-transport:http", EndpointRoutePolicy.routeStamp("prefixed", 200, "http"));
        assertEquals("\nhttp-route:custom:201\nhttp-transport:both", EndpointRoutePolicy.routeStamp("custom", 201, "both"));
        assertEquals(EndpointTransport.HTTPS, EndpointTransport.stored((JsonNode) null));
        ObjectNode missing = json.createObjectNode();
        assertEquals(EndpointTransport.HTTPS, EndpointTransport.stored(missing));
        missing.putNull("transport");
        assertEquals(EndpointTransport.HTTPS, EndpointTransport.stored(missing));
        missing.put("transport", "nope");
        assertEquals(EndpointTransport.HTTPS, EndpointTransport.stored(missing));
    }

    @Test void omittedSaveKeepsTransportAndIllegalIsRejected(@TempDir Path dir) {
        try (Platform platform = Platform.open(dir)) {
            String app = app(platform);
            String id = create(platform, app, "/echo", null);
            assertEquals("https", platform.getEndpoint(app, id).get("transport"));
            ObjectNode illegal = json.createObjectNode().put("name", "echo").put("path", "/echo").put("transport", "grpc");
            RuleException rejected = assertThrows(RuleException.class, () -> platform.createEndpoint(app, illegal));
            assertEquals(400, rejected.status);
            assertEquals("transport", rejected.field);
            assertEquals("发布协议只能是 https、http 或 both", rejected.getMessage());
            long version = version(platform, app, id);
            assertEquals("http", platform.updateEndpoint(app, id, edit(version).put("transport", "http")).get("transport"));
            long kept = version(platform, app, id);
            ObjectNode omitted = edit(kept);
            omitted.remove("transport");
            assertEquals("http", platform.updateEndpoint(app, id, omitted).get("transport"));
            ObjectNode blank = edit(version(platform, app, id));
            blank.putNull("transport");
            RuleException nulled = assertThrows(RuleException.class, () -> platform.updateEndpoint(app, id, blank));
            assertEquals(400, nulled.status);
            assertEquals("transport", nulled.field);
            assertEquals("发布协议只能是 https、http 或 both", nulled.getMessage());
            assertEquals("http", platform.getEndpoint(app, id).get("transport"));
        }
    }

    @Test void oldCatalogMissingTransportReadsHttpsWithoutChangingStamp(@TempDir Path dir) throws Exception {
        String app;
        String id;
        String stamp;
        Path catalog = dir.resolve("contract-catalog.json");
        try (Platform platform = Platform.open(dir)) {
            app = app(platform);
            id = publish(platform, app, "/echo", null);
            ObjectNode stored = (ObjectNode) json.readTree(Files.readString(catalog));
            stamp = stored.path("endpoints").get(0).path("publishedStamp").asString();
            assertFalse(stamp.isBlank());
            assertFalse(stamp.contains("http-transport"), stamp);
            stripTransport(stored);
            ((ObjectNode) stored.path("endpoints").get(0)).putNull("transport");
            Files.writeString(catalog, json.writeValueAsString(stored));
        }
        try (Platform loaded = Platform.open(dir)) {
            Map<String, Object> detail = loaded.getEndpoint(app, id);
            assertEquals("https", detail.get("transport"));
            assertEquals("https", json.valueToTree(detail.get("publishedContract")).path("transport").asString());
            assertEquals(false, detail.get("draftDiffersFromPublished"));
            assertEquals(stamp, json.readTree(Files.readString(catalog)).path("endpoints").get(0).path("publishedStamp").asString());
            assertEquals(200, json.valueToTree(loaded.openInvoke("POST", "plain/echo", json.createObjectNode())).path("ok").isMissingNode() ? 200 : 200);
            assertEquals(Boolean.TRUE, json.valueToTree(loaded.openInvoke("POST", "plain/echo", json.createObjectNode())).path("ok").asBoolean());
        }
    }

    @Test void callUrlsFollowBasePortOrLocal(@TempDir Path dir) throws Exception {
        TestCertificates.Material material = TestCertificates.rsa(dir.resolve("certs"));
        try (Platform platform = Platform.open(dir.resolve("catalog"))) {
            String app = app(platform);
            String httpsId = publish(platform, app, "/echo", null);
            String bothId = publish(platform, app, "/both", "both");
            String httpId = publish(platform, app, "/plain", "http");
            assertEquals("POST http://127.0.0.1:18080/api/open/plain/echo", call(platform, app, httpsId));
            assertEquals(List.of("POST http://127.0.0.1:18080/api/open/plain/echo"), calls(platform, app, httpsId));
            assertEquals(List.of("POST http://127.0.0.1:18080/api/open/plain/both"), calls(platform, app, bothId));
            assertEquals("POST http://127.0.0.1:18080/api/open/plain/plain", call(platform, app, httpId));

            platform.configurePublicAccess(https(material, null), http(null), () -> 18443, () -> 18090);
            assertEquals("POST https://127.0.0.1:18443/api/open/plain/echo", call(platform, app, httpsId));
            assertEquals(List.of("POST https://127.0.0.1:18443/api/open/plain/echo"), calls(platform, app, httpsId));
            assertEquals(List.of(
                    "POST https://127.0.0.1:18443/api/open/plain/both",
                    "POST http://127.0.0.1:18090/api/open/plain/both"), calls(platform, app, bothId));
            assertEquals("POST http://127.0.0.1:18090/api/open/plain/plain", call(platform, app, httpId));
            JsonNode ports = json.valueToTree(platform.publicTransport());
            assertEquals(true, ports.path("https").path("enabled").asBoolean());
            assertEquals(18443, ports.path("https").path("port").asInt());
            assertEquals("https://127.0.0.1:18443", ports.path("https").path("baseUrl").asString());
            assertEquals(18090, ports.path("http").path("port").asInt());
            assertEquals("http://127.0.0.1:18090", ports.path("http").path("baseUrl").asString());

            platform.configurePublicAccess(
                    https(material, "https://api.example.com/"),
                    http("http://public.example.com:18090/"),
                    () -> 1, () -> 1);
            assertEquals("POST https://api.example.com/api/open/plain/echo", call(platform, app, httpsId));
            assertEquals(List.of(
                    "POST https://api.example.com/api/open/plain/both",
                    "POST http://public.example.com:18090/api/open/plain/both"), calls(platform, app, bothId));
            assertEquals(List.of("POST http://public.example.com:18090/api/open/plain/plain"), calls(platform, app, httpId));
            JsonNode bases = json.valueToTree(platform.publicTransport());
            assertEquals("https://api.example.com", bases.path("https").path("baseUrl").asString());
            assertEquals("http://public.example.com:18090", bases.path("http").path("baseUrl").asString());

            platform.configurePublicAccess(
                    HttpsSettings.from(Map.of("LINGYE_HTTPS_BASE_URL", "https://only.example")),
                    PublicHttpSettings.disabled(), () -> -1, () -> -1);
            JsonNode idle = json.valueToTree(platform.publicTransport());
            assertEquals(false, idle.path("https").path("enabled").asBoolean());
            assertTrue(idle.path("https").path("port").isNull());
            assertEquals("https://only.example", idle.path("https").path("baseUrl").asString());
            assertEquals(false, idle.path("http").path("enabled").asBoolean());
            assertTrue(idle.path("http").path("port").isNull());
            assertTrue(idle.path("http").path("baseUrl").isNull());
            assertEquals("POST https://only.example/api/open/plain/echo", call(platform, app, httpsId));
            assertEquals("POST http://127.0.0.1:18080/api/open/plain/plain", call(platform, app, httpId));
        }
    }

    private String publish(Platform platform, String app, String path, String transport) {
        String id = create(platform, app, path, transport);
        assertEquals("passed", String.valueOf(platform.testEndpoint(app, id, json.createObjectNode()).get("outcome")));
        Map<String, Object> receipt = platform.publish(app, id);
        assertEquals(Boolean.TRUE, receipt.get("ok"), receipt.toString());
        assertEquals(receipt.get("callUrl"), json.valueToTree(receipt.get("callUrls")).get(0).asString());
        return id;
    }

    private String create(Platform platform, String app, String path, String transport) {
        ObjectNode body = json.createObjectNode().put("name", path.replace("/", "")).put("path", path).put("method", "POST")
                .put("sql", "").put("responseScript", "return [ok: true]");
        if (transport != null) body.put("transport", transport);
        return (String) platform.createEndpoint(app, body).get("id");
    }

    private static String app(Platform platform) {
        return (String) platform.createApp(new ObjectMapper().valueToTree(Map.of("name", "plain", "code", "plain"))).get("id");
    }

    private ObjectNode edit(long version) {
        return json.createObjectNode().put("name", "echo").put("path", "/echo").put("method", "POST")
                .put("sql", "").put("responseScript", "return [ok: true]").put("rowVersion", version);
    }

    private static long version(Platform platform, String app, String id) {
        return ((Number) platform.getEndpoint(app, id).get("rowVersion")).longValue();
    }

    private static String call(Platform platform, String app, String id) {
        return String.valueOf(platform.getEndpoint(app, id).get("callUrl"));
    }

    @SuppressWarnings("unchecked")
    private static List<String> calls(Platform platform, String app, String id) {
        return (List<String>) platform.getEndpoint(app, id).get("callUrls");
    }

    private static HttpsSettings https(TestCertificates.Material material, String base) {
        Map<String, String> values = new LinkedHashMap<>();
        values.put("LINGYE_HTTPS_ENABLED", "true");
        values.put("LINGYE_HTTPS_PORT", "18443");
        values.put("LINGYE_HTTPS_BIND", "127.0.0.1");
        values.put("LINGYE_HTTPS_CERT", material.certificatePem().toString());
        values.put("LINGYE_HTTPS_KEY", material.privateKeyPem().toString());
        if (base != null) values.put("LINGYE_HTTPS_BASE_URL", base);
        return HttpsSettings.from(values);
    }

    private static PublicHttpSettings http(String base) {
        Map<String, String> values = new LinkedHashMap<>();
        values.put("LINGYE_PUBLIC_HTTP_ENABLED", "true");
        values.put("LINGYE_PUBLIC_HTTP_PORT", "18090");
        values.put("LINGYE_PUBLIC_HTTP_BIND", "127.0.0.1");
        if (base != null) values.put("LINGYE_PUBLIC_HTTP_BASE_URL", base);
        return PublicHttpSettings.from(values);
    }

    private static void stripTransport(JsonNode node) {
        if (node instanceof ObjectNode object) {
            object.remove("transport");
            object.properties().forEach(entry -> stripTransport(entry.getValue()));
        } else if (node != null && node.isArray()) node.forEach(EndpointTransportTest::stripTransport);
    }
}
