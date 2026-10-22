package com.lingye.server.contract;

import com.lingye.server.support.TestServer;
import com.lingye.server.RuleException;
import com.lingye.server.bootstrap.LingyeApplication;
import com.lingye.server.support.IsolatedPostgres;
import java.nio.file.Files;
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

/** 两个真实 HTTP 入口共用已发布 method + requestPath，成功状态返回 JSON，错误保持 4xx/5xx。 */
class CustomRouteHttpTest {
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @Test
    void bothEntriesReturnConfiguredJsonAndKeepRealErrors(@TempDir Path dir) throws Exception {
        IsolatedPostgres pg = new IsolatedPostgres(dir.resolve("db"));
        String url = "jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres";
        Path data = dir.resolve("catalog");
        Platform platform = Platform.open(data);
        TestServer contract = null;
        ConfigurableApplicationContext boot = null;
        try (var connection = pg.connection(); var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE route_control(id int PRIMARY KEY, slow boolean NOT NULL, bad boolean NOT NULL)");
            statement.execute("INSERT INTO route_control VALUES (1, false, false)");
            statement.execute("""
                    CREATE FUNCTION route_probe() RETURNS int LANGUAGE plpgsql AS $$
                    DECLARE mark route_control%ROWTYPE;
                    BEGIN
                      SELECT * INTO mark FROM route_control WHERE id = 1;
                      IF mark.bad THEN RAISE EXCEPTION 'syntax error at or near fixture'; END IF;
                      IF mark.slow THEN PERFORM pg_sleep(3); END IF;
                      RETURN 1;
                    END $$
                    """);
            String app = app(platform, "partner");
            String source = source(platform, pg.port);
            publish(platform, app, script(source, "plain", "POST", "/plain", "prefixed", null, "SELECT 1 AS n"));
            publish(platform, app, script(source, "trailing", "POST", "/trailing/", "prefixed", 201, "SELECT 1 AS n"));
            publish(platform, app, script(source, "repeated", "POST", "/a//b", "prefixed", 201, "SELECT 1 AS n"));
            String orders = publish(platform, app, workflow(source, "orders", "/partner/orders", 201));
            publish(platform, app, script(source, "s201", "POST", "/code/201", "custom", 201, "SELECT 201 AS n"));
            publish(platform, app, script(source, "s202", "POST", "/code/202", "custom", 202, "SELECT 202 AS n"));
            publish(platform, app, script(source, "s207", "POST", "/code/207", "custom", 207, "SELECT 207 AS n"));
            publish(platform, app, script(source, "s299", "POST", "/code/299", "custom", 299, "SELECT 299 AS n"));
            publish(platform, app, script(source, "getter", "GET", "/shared/item", "custom", 200, "SELECT 1 AS kind"));
            publish(platform, app, script(source, "poster", "POST", "/shared/item", "custom", 201, "SELECT 2 AS kind"));
            String probe = publish(platform, app, script(source, "probe", "POST", "/ops/probe", "custom", 202, "SELECT route_probe() AS n")
                    .put("timeoutSec", 1)
                    .put("responseTemplate", "{\"code\":\"0\",\"message\":\"m\",\"data\":{{data}}}").put("failureCode", "PROBE"));
            assertProbeTimeout(platform, data, app, probe);
            String need = publish(platform, app, script(source, "need", "POST", "/need", "prefixed", 200, "SELECT :q AS q")
                    .set("params", json.valueToTree(List.of(Map.of("sourceKey", "q", "name", "q", "type", "string", "required", true))))
                    .put("responseTemplate", "{\"code\":\"0\",\"message\":\"m\",\"data\":{{data}}}").put("failureCode", "OLD"));
            retitle(platform, app, probe, "DRAFT");
            retitle(platform, app, need, "NEW");
            assertProbeTimeout(platform, data, app, probe);
            Map<String, Object> preview = platform.testEndpoint(app, orders, json.createObjectNode());
            assertEquals("passed", preview.get("outcome"));
            assertEquals(201, json.valueToTree(preview).path("responsePreview").path("status").asInt());
            assertEquals("/partner/orders", json.valueToTree(preview).path("responsePreview").path("body").path("path").asString());
            RuleException legacy = assertThrows(RuleException.class, () -> platform.openInvoke("POST", "partner/need", json.createObjectNode()));
            assertEquals(400, legacy.status);
            assertEquals("OLD", json.valueToTree(legacy.responseShell).path("code").asString());
            assertEquals(1, json.valueToTree(platform.openInvoke("POST", "partner/plain", json.createObjectNode())).path("rows").get(0).path("n").asInt());

            contract = new TestServer(platform);
            int contractPort = contract.start(0);
            boot = SpringApplication.run(LingyeApplication.class,
                    "--server.port=0", "--server.address=127.0.0.1", "--spring.main.banner-mode=off",
                    "--lingye.data=" + data.toAbsolutePath(),
                    "--spring.datasource.url=" + url,
                    "--spring.datasource.username=lingye", "--spring.datasource.password=fixture-password",
                    "--spring.flyway.enabled=false");
            int bootPort = ((WebServerApplicationContext) boot).getWebServer().getPort();
            assertNotEquals(18080, contractPort);
            assertNotEquals(18081, bootPort);
            for (int port : List.of(contractPort, bootPort)) {
                HttpResponse<String> ordersResponse = call(port, "POST", "/partner/orders", "{}");
                assertEquals(201, ordersResponse.statusCode(), ordersResponse.body());
                assertFalse(ordersResponse.headers().firstValue("X-Request-Id").orElse("").isBlank());
                JsonNode ordersBody = json.readTree(ordersResponse.body());
                assertEquals(1, ordersBody.path("n").asInt());
                assertEquals("/partner/orders", ordersBody.path("path").asString());
                assertFalse(ordersBody.has("requestId"));
                HttpResponse<String> plain = call(port, "POST", "/api/open/partner/plain", "{}");
                assertEquals(200, plain.statusCode(), plain.body());
                assertEquals(1, json.readTree(plain.body()).path("rows").get(0).path("n").asInt());
                for (String suffix : List.of("/trailing/", "/a//b")) {
                    HttpResponse<String> legacyPath = call(port, "POST", "/api/open/partner" + suffix, "{}");
                    assertEquals(201, legacyPath.statusCode(), port + " " + suffix + " " + legacyPath.body());
                }
                for (int code : List.of(201, 202, 207, 299)) {
                    HttpResponse<String> status = call(port, "POST", "/code/" + code, "{}");
                    assertEquals(code, status.statusCode(), status.body());
                    assertEquals(code, json.readTree(status.body()).path("rows").get(0).path("n").asInt());
                    assertFalse(status.headers().firstValue("X-Request-Id").orElse("").isBlank());
                    assertFalse(status.body().isBlank());
                }
                HttpResponse<String> got = call(port, "GET", "/shared/item", null);
                HttpResponse<String> posted = call(port, "POST", "/shared/item", "{}");
                assertEquals(200, got.statusCode(), got.body());
                assertEquals(201, posted.statusCode(), posted.body());
                assertEquals(1, json.readTree(got.body()).path("rows").get(0).path("kind").asInt());
                assertEquals(2, json.readTree(posted.body()).path("rows").get(0).path("kind").asInt());
                HttpResponse<String> wrong = call(port, "GET", "/api/open/partner/plain", null);
                assertEquals(405, wrong.statusCode(), wrong.body());
                assertTrue(wrong.body().contains("POST"), wrong.body());
                HttpResponse<String> wrongCustom = call(port, "GET", "/partner/orders", null);
                assertEquals(405, wrongCustom.statusCode(), port + " " + wrongCustom.body());
                assertEquals("METHOD_NOT_ALLOWED", json.readTree(wrongCustom.body()).path("code").asString(), wrongCustom.body());
                HttpResponse<String> unknownCustom = call(port, "GET", "/partner/nothing-here", null);
                assertEquals(404, unknownCustom.statusCode(), port + " " + unknownCustom.body());
                assertEquals("NOT_FOUND", json.readTree(unknownCustom.body()).path("code").asString(), unknownCustom.body());
                HttpResponse<String> encoded = call(port, "POST", "/partner/orders%2Fhidden", "{}");
                assertTrue(encoded.statusCode() >= 400, encoded.statusCode() + " " + encoded.body());
                HttpResponse<String> illegal = call(port, "POST", "/ops/probe", "{");
                assertEquals(400, illegal.statusCode(), illegal.body());
                assertEquals("PROBE", json.readTree(illegal.body()).path("code").asString());
                assertNotEquals(202, illegal.statusCode());
                HttpResponse<String> missing = call(port, "POST", "/api/open/partner/need", "{}");
                assertEquals(400, missing.statusCode(), missing.body());
                assertEquals("OLD", json.readTree(missing.body()).path("code").asString());
                for (String path : List.of("/ops/probe", "/api/open/partner/need")) {
                    HttpResponse<String> tooLarge = call(port, "POST", path, "{\"large\":\"" + "x".repeat(1_000_001) + "\"}");
                    assertEquals(413, tooLarge.statusCode(), tooLarge.body());
                    assertEquals(path.equals("/ops/probe") ? "PROBE" : "OLD", json.readTree(tooLarge.body()).path("code").asString());
                    assertFalse(json.readTree(tooLarge.body()).path("requestId").asString().isBlank());
                    assertTrue(json.readTree(tooLarge.body()).path("message").asString().contains("请求过大"));
                }
            }
            ObjectNode rejected = script(source, "empty", "POST", "/no/empty", "custom", 204, "SELECT 1 AS n");
            for (int port : List.of(contractPort, bootPort)) {
                HttpResponse<String> created = call(port, "POST", "/api/apps/" + app + "/endpoints", json.writeValueAsString(rejected));
                assertEquals(400, created.statusCode(), port + " " + created.body());
                assertEquals("successHttpStatus", json.readTree(created.body()).path("field").asString(), port + " " + created.body());
            }
            HttpResponse<String> apps = call(bootPort, "GET", "/api/apps", null);
            assertEquals(200, apps.statusCode(), apps.body());
            HttpResponse<String> info = call(bootPort, "GET", "/api/admin/infra/info", null);
            assertEquals(200, info.statusCode(), info.body());
            JsonNode infra = json.readTree(info.body());
            assertEquals("boot", infra.path("entry").asString());
            assertEquals("/api/open/{code}{path}", infra.path("openPathPrefix").asString());
            assertEquals(true, infra.path("customRequestPath").asBoolean());
            assertEquals("200-299", infra.path("successHttpStatusRange").asString());
            assertEquals(json.valueToTree(List.of(204, 205)), infra.path("successHttpStatusExcludes"));
            HttpResponse<String> managedPreview = call(contractPort, "POST", "/api/apps/" + app + "/endpoints/" + orders + "/test", "{}");
            assertEquals(200, managedPreview.statusCode(), managedPreview.body());
            assertEquals(201, json.readTree(managedPreview.body()).path("responsePreview").path("status").asInt());
            JsonNode calls = json.valueToTree(platform.listCalls(app, orders, 20, 0).get("items"));
            JsonNode logged = null;
            for (JsonNode row : calls) if ("/partner/orders".equals(row.path("path").asString()) && "success".equals(row.path("outcome").asString())) logged = row;
            assertNotNull(logged);
            assertEquals("POST", logged.path("method").asString());
            assertEquals(platform.getEndpoint(app, orders).get("publishedRevisionId"), logged.path("revisionId").asString());
            assertEquals(1L, logged.path("revisionNumber").asLong());
            assertEquals(201, logged.path("httpStatus").asInt());

            try (var update = pg.connection(); var mark = update.createStatement()) {
                mark.execute("UPDATE route_control SET bad=true, slow=false");
            }
            for (int port : List.of(contractPort, bootPort)) {
                HttpResponse<String> fault = call(port, "POST", "/ops/probe", "{}");
                assertEquals(500, fault.statusCode(), fault.body());
                assertEquals("PROBE", json.readTree(fault.body()).path("code").asString());
            }
            try (var update = pg.connection(); var mark = update.createStatement()) {
                mark.execute("UPDATE route_control SET bad=false, slow=true");
            }
            for (int port : List.of(contractPort, bootPort)) {
                HttpResponse<String> timeout = call(port, "POST", "/ops/probe", "{}");
                assertEquals(504, timeout.statusCode(), timeout.body());
                assertEquals("PROBE", json.readTree(timeout.body()).path("code").asString(), timeout.body());
            }
            pg.close();
            pg = null;
            for (int port : List.of(contractPort, bootPort)) {
                HttpResponse<String> down = call(port, "POST", "/ops/probe", "{}");
                assertEquals(503, down.statusCode(), down.body());
                assertNotEquals(202, down.statusCode());
            }
        } finally {
            if (boot != null) boot.close();
            if (contract != null) contract.stop();
            else platform.close();
            if (pg != null) pg.close();
        }
    }

    private HttpResponse<String> call(int port, String method, String path, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(8));
        if ("GET".equals(method)) request.GET();
        else request.method(method, HttpRequest.BodyPublishers.ofString(body == null ? "" : body)).header("Content-Type", "application/json");
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private String publish(Platform platform, String app, ObjectNode body) {
        String id = (String) platform.createEndpoint(app, body).get("id");
        ObjectNode test = json.createObjectNode();
        if (body.path("params").isArray() && !body.path("params").isEmpty()) test.putObject("payload").put("q", "ok");
        assertEquals("passed", platform.testEndpoint(app, id, test).get("outcome"), body.path("name").asString());
        assertEquals(true, platform.publish(app, id).get("ok"), body.path("name").asString());
        return id;
    }

    private void retitle(Platform platform, String app, String id, String failureCode) {
        JsonNode current = json.valueToTree(platform.getEndpoint(app, id));
        ObjectNode body = json.createObjectNode();
        for (String field : List.of("name", "path", "pathMode", "method", "datasourceId", "sql", "mode", "timeoutSec", "responseTemplate", "responseShape", "responseEncoding", "successCode", "successMessage", "failureMessage")) {
            if (current.has(field) && !current.path(field).isNull()) body.set(field, current.get(field));
        }
        body.set("params", current.path("params"));
        if (current.path("workflow").isObject()) body.set("workflow", current.get("workflow"));
        if (current.path("responseMapping").isObject()) body.set("responseMapping", current.get("responseMapping"));
        body.put("successHttpStatus", current.path("successHttpStatus").asInt());
        body.put("failureCode", failureCode);
        body.put("rowVersion", current.path("rowVersion").asLong());
        Map<String, Object> updated = platform.updateEndpoint(app, id, body);
        assertEquals(failureCode, updated.get("failureCode"));
        String publishedFailure = "DRAFT".equals(failureCode) ? "PROBE" : "OLD";
        assertEquals(publishedFailure, json.valueToTree(updated.get("publishedContract")).path("failureCode").asString());
    }

    /** 草稿和已发布快照都必须保住显式短超时，正式调用才能在 pg_sleep 之前被语句超时打断。 */
    private void assertProbeTimeout(Platform platform, Path data, String app, String id) throws Exception {
        assertEquals(1, ((Number) platform.getEndpoint(app, id).get("timeoutSec")).intValue());
        JsonNode stored = null;
        for (JsonNode item : json.readTree(Files.readString(data.resolve("contract-catalog.json"))).path("endpoints")) {
            if (id.equals(item.path("id").asString())) stored = item;
        }
        assertNotNull(stored);
        assertEquals(1, stored.path("timeoutSec").asInt());
        assertEquals(1, stored.path("publishedSnapshot").path("timeoutSec").asInt());
    }

    private ObjectNode script(String source, String name, String method, String path, String mode, Integer status, String sql) {
        ObjectNode node = json.createObjectNode();
        node.put("name", name);
        node.put("method", method);
        node.put("path", path);
        node.put("pathMode", mode);
        node.put("datasourceId", source);
        node.put("sql", sql);
        node.putArray("params");
        if (status != null) node.put("successHttpStatus", status);
        return node;
    }

    private ObjectNode workflow(String source, String name, String path, int status) {
        ObjectNode node = script(source, name, "POST", path, "custom", status, "SELECT 1 AS n");
        node.put("mode", "workflow");
        node.set("workflow", json.valueToTree(Map.of("steps", List.of(Map.of("name", "query", "sql", "SELECT 1 AS n", "output", "one")))));
        node.set("responseMapping", json.valueToTree(Map.of("n", Map.of("ref", "/steps/query/data/n"), "path", Map.of("ref", "/context/path"))));
        return node;
    }

    private String app(Platform platform, String code) {
        return (String) platform.createApp(json.valueToTree(Map.of("name", code, "code", code))).get("id");
    }

    private String source(Platform platform, int port) {
        Map<String, Object> source = Map.of("name", "pg", "dbType", "postgresql", "host", "127.0.0.1", "port", port,
                "database", "postgres", "schema", "public", "username", "lingye", "password", "fixture-password");
        assertEquals(true, platform.testConnection(json.valueToTree(source)).get("ok"));
        return (String) platform.createSource(json.valueToTree(source)).get("id");
    }
}
