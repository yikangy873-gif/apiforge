package com.lingye.server.contract;

import com.lingye.server.support.TestServer;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.sql.SqlFault;
import com.lingye.server.sql.SqlSession;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

public class ContractOptimizeTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void shapeTemplateErrorsCallsAndSummary(@TempDir Path dir) throws Exception {
        FakeSession session = new FakeSession();
        VersionRegistry versions = new VersionRegistry(dir.resolve("tested-versions.json"));
        ConnectionTester tester = request -> ConnectionTester.Probe.ok("16.15", 16, true);
        TestServer server = new TestServer(new Platform(dir, tester, versions, (source, secrets, timeout) -> session));
        int port = server.start(0);
        try {
            JsonNode app = send(port, "POST", "/api/apps", Map.of("name", "opt", "code", "opt"));
            String appId = app.path("id").asString();
            JsonNode source = send(port, "POST", "/api/datasources", sourceBody());
            String sourceId = source.path("id").asString();
            send(port, "POST", "/api/datasources/test-connection", sourceBody());
            var sourceUpdate = new LinkedHashMap<String,Object>(sourceBody());
            sourceUpdate.put("rowVersion",source.path("rowVersion").asLong());
            send(port, "PUT", "/api/datasources/" + sourceId, sourceUpdate);

            Map<String, Object> arrayEp = endpoint("list", "/list", sourceId, "array", "{\"code\":\"x\",\"message\":\"y\",\"data\":{{data}}}");
            JsonNode created = send(port, "POST", "/api/apps/" + appId + "/endpoints", arrayEp);
            String listId = created.path("id").asString();
            session.mode = "one";
            JsonNode tested = send(port, "POST", "/api/apps/" + appId + "/endpoints/" + listId + "/test",
                    testBody("SELECT n FROM t", sourceId, Map.of()));
            assertEquals("passed", tested.path("outcome").asString());
            assertEquals("0000", tested.path("responsePreview").path("body").path("code").asString());
            assertTrue(tested.path("responsePreview").path("body").path("data").isArray());
            Map<String, Object> previewBody = new LinkedHashMap<>(testBody("SELECT n FROM t", sourceId, Map.of()));
            previewBody.put("responseShape", "object");
            previewBody.put("successCode", "PREVIEW");
            JsonNode draftPreview = send(port, "POST", "/api/apps/" + appId + "/endpoints/" + listId + "/test", previewBody);
            assertTrue(draftPreview.path("draft").asBoolean());
            assertEquals("PREVIEW", draftPreview.path("responsePreview").path("body").path("code").asString());
            assertTrue(draftPreview.path("responsePreview").path("body").path("data").isObject());
            assertTrue(draftPreview.path("testedRevisionId").isNull());
            JsonNode afterPreview = send(port, "GET", "/api/apps/" + appId + "/endpoints/" + listId, null);
            assertEquals("array", afterPreview.path("responseShape").asString());
            assertFalse(afterPreview.path("lastTest").has("responsePreview"));
            assertFalse(afterPreview.path("lastTest").has("result"));
            JsonNode published = send(port, "POST", "/api/apps/" + appId + "/endpoints/" + listId + "/publish", Map.of());
            assertTrue(published.path("ok").asBoolean());

            session.mode = "empty";
            HttpResponse<String> empty = raw(port, "POST", "/api/open/opt/list", Map.of("token", "secret-value", "q", "1"));
            assertEquals(200, empty.statusCode());
            JsonNode emptyBody = mapper.readTree(empty.body());
            assertEquals("0000", emptyBody.path("code").asString());
            assertTrue(emptyBody.path("data").isArray());
            assertEquals(0, emptyBody.path("data").size());

            session.mode = "one";
            HttpResponse<String> one = raw(port, "POST", "/api/open/opt/list", Map.of("q", "1"));
            assertEquals(200, one.statusCode());
            JsonNode oneBody = mapper.readTree(one.body());
            assertTrue(oneBody.path("data").isArray());
            assertEquals(1, oneBody.path("data").size());

            Map<String, Object> objectEp = endpoint("one", "/one", sourceId, "object", "{\"code\":\"x\",\"message\":\"y\",\"data\":{{data}}}");
            JsonNode objectCreated = send(port, "POST", "/api/apps/" + appId + "/endpoints", objectEp);
            String objectId = objectCreated.path("id").asString();
            session.mode = "one";
            send(port, "POST", "/api/apps/" + appId + "/endpoints/" + objectId + "/test", testBody("SELECT n FROM t", sourceId, Map.of()));
            send(port, "POST", "/api/apps/" + appId + "/endpoints/" + objectId + "/publish", Map.of());
            session.mode = "empty";
            HttpResponse<String> objectEmpty = raw(port, "POST", "/api/open/opt/one", Map.of());
            assertEquals(200, objectEmpty.statusCode());
            assertTrue(mapper.readTree(objectEmpty.body()).path("data").isNull());

            JsonNode list = send(port, "GET", "/api/apps/" + appId + "/endpoints", null);
            assertTrue(list.isArray());
            boolean saw = false;
            for (JsonNode item : list) {
                if (listId.equals(item.path("id").asString())) {
                    saw = true;
                    assertTrue(item.path("published").asBoolean());
                    assertFalse(item.path("publishedAt").isNull());
                    assertEquals("array", item.path("responseShape").asString());
                    assertTrue(item.path("hasTemplate").asBoolean());
                }
            }
            assertTrue(saw);

            Map<String, Object> typed = endpoint("typed", "/typed", sourceId, "object", "{\"code\":\"x\",\"message\":\"y\",\"data\":{{data}}}");
            typed.put("params", List.of(Map.of("sourceKey", "n", "name", "n", "type", "integer", "required", true)));
            typed.put("jsonExample", "{\"n\":1}");
            JsonNode typedCreated = send(port, "POST", "/api/apps/" + appId + "/endpoints", typed);
            String typedId = typedCreated.path("id").asString();
            session.mode = "one";
            send(port, "POST", "/api/apps/" + appId + "/endpoints/" + typedId + "/test",
                    Map.of("method", "POST", "datasourceId", sourceId, "sql", "SELECT n FROM t", "params", typed.get("params"), "payload", Map.of("n", 1), "timeoutSec", 5, "maxReturnRows", 1000, "maxAffectedRows", 1));
            send(port, "POST", "/api/apps/" + appId + "/endpoints/" + typedId + "/publish", Map.of());

            HttpResponse<String> missing = raw(port, "POST", "/api/open/opt/typed", Map.of());
            assertEquals(400, missing.statusCode());
            JsonNode missingBody = mapper.readTree(missing.body());
            assertEquals("9999", missingBody.path("code").asString());
            assertTrue(missingBody.path("message").asString().contains("缺少参数"));
            assertTrue(missingBody.path("data").isNull());
            assertFalse(missingBody.path("errorId").asString("").isBlank());

            HttpResponse<String> badType = raw(port, "POST", "/api/open/opt/typed", Map.of("n", "x"));
            assertEquals(400, badType.statusCode());
            JsonNode badTypeBody = mapper.readTree(badType.body());
            assertTrue(badTypeBody.path("message").asString().contains("参数类型不对"));
            assertTrue(badTypeBody.path("data").isNull());
            assertFalse(badTypeBody.path("errorId").asString("").isBlank());

            // array 外形失败时 data 也必须是 JSON null（不是 []）
            typed.put("path", "/typed-array");
            typed.put("name", "typed-array");
            typed.put("responseShape", "array");
            JsonNode typedArrayCreated = send(port, "POST", "/api/apps/" + appId + "/endpoints", typed);
            String typedArrayId = typedArrayCreated.path("id").asString();
            session.mode = "one";
            send(port, "POST", "/api/apps/" + appId + "/endpoints/" + typedArrayId + "/test",
                    Map.of("method", "POST", "datasourceId", sourceId, "sql", "SELECT n FROM t", "params", typed.get("params"), "payload", Map.of("n", 1), "timeoutSec", 5, "maxReturnRows", 1000, "maxAffectedRows", 1));
            send(port, "POST", "/api/apps/" + appId + "/endpoints/" + typedArrayId + "/publish", Map.of());
            HttpResponse<String> missingArray = raw(port, "POST", "/api/open/opt/typed-array", Map.of());
            assertEquals(400, missingArray.statusCode());
            JsonNode missingArrayBody = mapper.readTree(missingArray.body());
            assertEquals("9999", missingArrayBody.path("code").asString());
            assertTrue(missingArrayBody.path("message").asString().contains("缺少参数"));
            assertTrue(missingArrayBody.path("data").isNull());
            assertFalse(missingArrayBody.path("errorId").asString("").isBlank());

            session.mode = "timeout";
            HttpResponse<String> timed = raw(port, "POST", "/api/open/opt/list", Map.of());
            assertEquals(504, timed.statusCode());
            JsonNode timedBody = mapper.readTree(timed.body());
            assertTrue(timedBody.path("message").asString().contains("执行超时"));
            assertTrue(timedBody.path("data").isNull());
            assertFalse(timedBody.path("errorId").asString("").isBlank());

            session.mode = "syntax";
            HttpResponse<String> syntax = raw(port, "POST", "/api/open/opt/list", Map.of());
            assertEquals(500, syntax.statusCode());
            JsonNode syntaxBody = mapper.readTree(syntax.body());
            assertTrue(syntaxBody.path("message").asString().contains("SQL 语法错误") || syntaxBody.path("message").asString().contains("语法"));
            assertTrue(syntaxBody.path("data").isNull());
            assertFalse(syntaxBody.path("errorId").asString("").isBlank());

            session.mode = "disconnect";
            HttpResponse<String> down = raw(port, "POST", "/api/open/opt/list", Map.of());
            assertEquals(503, down.statusCode());
            JsonNode downBody = mapper.readTree(down.body());
            assertTrue(downBody.path("message").asString().contains("数据库连接失败"));
            assertTrue(downBody.path("data").isNull());

            JsonNode calls = send(port, "GET", "/api/apps/" + appId + "/endpoints/" + listId + "/calls?limit=20&offset=0", null);
            assertTrue(calls.path("total").asInt() >= 1);
            JsonNode first = calls.path("items").get(0);
            assertEquals(false, first.path("test").asBoolean());
            boolean masked = false;
            for (JsonNode item : calls.path("items")) {
                if (item.path("requestParams").has("token")) {
                    assertEquals("***", item.path("requestParams").path("token").asString());
                    masked = true;
                }
            }
            assertTrue(masked);

            // 测试调用不记
            int before = calls.path("total").asInt();
            session.mode = "one";
            send(port, "POST", "/api/apps/" + appId + "/endpoints/" + listId + "/test", testBody("SELECT n FROM t", sourceId, Map.of()));
            JsonNode afterTest = send(port, "GET", "/api/apps/" + appId + "/endpoints/" + listId + "/calls?limit=5", null);
            assertEquals(before, afterTest.path("total").asInt());

            // S04：改草稿不取消发布；线上仍 published
            Map<String, Object> changed = new LinkedHashMap<>(arrayEp);
            changed.put("sql", "SELECT n FROM t WHERE 1=1");
            changed.put("rowVersion",created.path("rowVersion").asLong());
            JsonNode updated = send(port, "PUT", "/api/apps/" + appId + "/endpoints/" + listId, changed);
            assertFalse(updated.path("willUnpublish").asBoolean());
            assertTrue(updated.path("published").asBoolean());
            assertTrue(updated.path("draftDiffersFromPublished").asBoolean());
        } finally {
            server.stop();
        }
    }


    @Test
    void getQueryBindingAndRequestIdHeader(@TempDir Path dir) throws Exception {
        FakeSession session = new FakeSession();
        VersionRegistry versions = new VersionRegistry(dir.resolve("tested-versions.json"));
        ConnectionTester tester = request -> ConnectionTester.Probe.ok("16.15", 16, true);
        TestServer server = new TestServer(new Platform(dir, tester, versions, (source, secrets, timeout) -> session));
        int port = server.start(0);
        try {
            JsonNode app = send(port, "POST", "/api/apps", Map.of("name", "getq", "code", "getq"));
            String appId = app.path("id").asString();
            JsonNode source = send(port, "POST", "/api/datasources", sourceBody());
            String sourceId = source.path("id").asString();
            send(port, "POST", "/api/datasources/test-connection", sourceBody());
            var sourceUpdate = new LinkedHashMap<String,Object>(sourceBody());
            sourceUpdate.put("rowVersion",source.path("rowVersion").asLong());
            send(port, "PUT", "/api/datasources/" + sourceId, sourceUpdate);

            Map<String, Object> ep = endpoint("by-q", "/by-q", sourceId, "object",
                    "{\"code\":\"x\",\"message\":\"y\",\"data\":{{data}}}");
            ep.put("method", "GET");
            ep.put("params", List.of(Map.of("sourceKey", "staff_id", "name", "staff_id", "type", "string", "required", true)));
            ep.put("jsonExample", "{\"staff_id\":\"1\"}");
            JsonNode created = send(port, "POST", "/api/apps/" + appId + "/endpoints", ep);
            String id = created.path("id").asString();
            session.mode = "one";
            send(port, "POST", "/api/apps/" + appId + "/endpoints/" + id + "/test",
                    Map.of("method", "GET", "datasourceId", sourceId, "sql", "SELECT n FROM t",
                            "params", ep.get("params"), "payload", Map.of("staff_id", "1"),
                            "timeoutSec", 5, "maxReturnRows", 1000, "maxAffectedRows", 1));
            send(port, "POST", "/api/apps/" + appId + "/endpoints/" + id + "/publish", Map.of());

            HttpResponse<String> ok = raw(port, "GET", "/api/open/getq/by-q?staff_id=1", null);
            assertEquals(200, ok.statusCode());
            String rid = ok.headers().firstValue("X-Request-Id").orElse("");
            assertFalse(rid.isBlank());
            JsonNode okBody = mapper.readTree(ok.body());
            assertEquals("0000", okBody.path("code").asString());

            HttpResponse<String> missing = raw(port, "GET", "/api/open/getq/by-q", null);
            assertEquals(400, missing.statusCode());
            assertFalse(missing.headers().firstValue("X-Request-Id").orElse("").isBlank());
            JsonNode missBody = mapper.readTree(missing.body());
            assertTrue(missBody.path("message").asString().contains("缺少参数"));
            assertFalse(missBody.path("requestId").asString("").isBlank());

            HttpResponse<String> admin = raw(port, "GET", "/api/apps/no-such", null);
            assertEquals(404, admin.statusCode());
            assertFalse(admin.headers().firstValue("X-Request-Id").orElse("").isBlank());
            assertFalse(mapper.readTree(admin.body()).path("requestId").asString("").isBlank());

            // 客户端传入的 X-Request-Id 应回写
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/apps"))
                    .header("X-Request-Id", "client-fixed-id-001")
                    .GET();
            HttpResponse<String> echoed = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            assertEquals("client-fixed-id-001", echoed.headers().firstValue("X-Request-Id").orElse(""));
        } finally {
            server.stop();
        }
    }

    private JsonNode send(int port, String method, String path, Object body) throws Exception {
        if ("POST".equals(method) && path.endsWith("/publish") && body instanceof Map<?, ?> map && map.isEmpty()) {
            body = Map.of("expectedRevisionId", send(port, "GET", path.substring(0, path.length() - 8), null).path("revisionId").asString());
        }
        HttpResponse<String> response = raw(port, method, path, body);
        assertTrue(response.statusCode() >= 200 && response.statusCode() < 300, response.statusCode() + " " + response.body());
        if (response.statusCode() == 204 || response.body().isBlank()) return mapper.nullNode();
        return mapper.readTree(response.body());
    }

    private HttpResponse<String> raw(int port, String method, String path, Object body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if (body == null) builder.method(method, HttpRequest.BodyPublishers.noBody());
        else builder.method(method, HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))).header("Content-Type", "application/json");
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static Map<String, Object> sourceBody() {
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("name", "pg");
        body.put("dbType", "postgresql");
        body.put("host", "127.0.0.1");
        body.put("port", 5432);
        body.put("database", "postgres");
        body.put("schema", "public");
        body.put("username", "lingye");
        body.put("password", "fixture-password-not-real");
        body.put("options", "sslmode=disable");
        return body;
    }

    private static Map<String, Object> endpoint(String name, String path, String sourceId, String shape, String template) {
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("path", path);
        body.put("method", "POST");
        body.put("datasourceId", sourceId);
        body.put("jsonExample", "{}");
        body.put("params", List.of());
        body.put("sql", "SELECT n FROM t");
        body.put("timeoutSec", 5);
        body.put("maxReturnRows", 1000);
        body.put("maxAffectedRows", 1);
        body.put("responseShape", shape);
        body.put("responseTemplate", template);
        body.put("successCode", "0000");
        body.put("successMessage", "成功");
        body.put("failureCode", "9999");
        body.put("failureMessage", "失败");
        return body;
    }

    private static Map<String, Object> testBody(String sql, String sourceId, Map<String, Object> payload) {
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("method", "POST");
        body.put("datasourceId", sourceId);
        body.put("sql", sql);
        body.put("params", List.of());
        body.put("payload", payload);
        body.put("timeoutSec", 5);
        body.put("maxReturnRows", 1000);
        body.put("maxAffectedRows", 1);
        return body;
    }

    static final class FakeSession implements SqlSession {
        String mode = "one";
        @Override public void begin(int timeoutSeconds) {}
        @Override public QueryResult execute(String sql, List<Object> params, int timeoutSeconds, int maxRows) {
            return switch (mode) {
                case "empty" -> new QueryResult(List.of("n"), List.of(), 0, true);
                case "timeout" -> throw new SqlFault(SqlFault.Kind.TIMEOUT, "超过执行超时");
                case "syntax" -> throw new SqlFault(SqlFault.Kind.STATEMENT, "语句执行失败：syntax error at or near \"FROM\"");
                case "disconnect" -> throw new SqlFault(SqlFault.Kind.DISCONNECT, "连接中断");
                default -> new QueryResult(List.of("n"), List.of(List.of(1)), 0, true);
            };
        }
        @Override public void commit() {}
        @Override public boolean rollback() { return true; }
        @Override public void close() {}
    }
}
