package com.lingye.server.contract;

import com.lingye.server.support.TestServer;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.sql.SqlFault;
import com.lingye.server.sql.SqlSession;
import com.lingye.server.sql.SqlTextTest;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

public class ContractFlowTest {
    private static final String PASSWORD = "fixture-password-not-real";
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void pageContractCoversSourcesEndpointsPublishAndScriptRules(@TempDir Path dir) throws Exception {
        FakeSession session = new FakeSession();
        VersionRegistry versions = new VersionRegistry(dir.resolve("tested-versions.json"));
        ConnectionTester tester = request -> {
            assertFalse(request.password() == null || request.password().isBlank());
            if ("bad".equals(request.host())) return ConnectionTester.Probe.fail("连接失败");
            return ConnectionTester.Probe.ok("16.15", 16, true);
        };
        TestServer server = new TestServer(new Platform(dir, tester, versions, (source, secrets, timeout) -> session));
        int port = server.start(0);
        try {
            JsonNode app = send(port, "POST", "/api/apps", Map.of("name", "demo", "code", "demo"));
            assertEquals("demo", app.path("code").asString());
            assertEquals(0, app.path("endpointCount").asInt());
            String appId = app.path("id").asString();

            JsonNode failed = send(port, "POST", "/api/datasources/test-connection", sourceBody("bad", PASSWORD));
            assertFalse(failed.path("ok").asBoolean());
            assertFalse(failed.toString().contains(PASSWORD));

            JsonNode untested = send(port, "POST", "/api/datasources", sourceBody("127.0.0.1", PASSWORD));
            assertEquals("untested", untested.path("status").asString());
            assertFalse(untested.has("password"));
            String sourceId = untested.path("id").asString();

            send(port, "POST", "/api/datasources/test-connection", sourceBody("127.0.0.1", PASSWORD));
            var sourceUpdate = new LinkedHashMap<String,Object>(sourceBody("127.0.0.1", PASSWORD));
            sourceUpdate.put("rowVersion",untested.path("rowVersion").asLong());
            JsonNode connected = send(port, "PUT", "/api/datasources/" + sourceId, sourceUpdate);
            assertEquals("connected", connected.path("status").asString());
            assertTrue(versions.compatible(16));
            assertFalse(versions.compatible(12));

            // S02：invalidate 不再把生效状态打成 stale
            JsonNode soft = send(port, "POST", "/api/datasources/" + sourceId + "/invalidate", Map.of());
            assertEquals("connected", soft.path("status").asString());
            assertEquals(false, soft.path("invalidateApplied").asBoolean());
            assertFalse(soft.toString().contains(PASSWORD));

            String sql = "UPDATE t SET a = 1 WHERE id = :id; UPDATE t SET a = 2 WHERE id = :id";
            JsonNode endpoint = send(port, "POST", "/api/apps/" + appId + "/endpoints", endpointBodyId("one", sql, sourceId));
            String endpointId = endpoint.path("id").asString();
            assertEquals("untested", endpoint.path("testStatus").asString());
            assertTrue(endpoint.path("lastTest").isNull());
            assertEquals(sql, endpoint.path("sql").asString());

            session.mode = "fail";
            JsonNode failedScript = send(port, "POST", "/api/apps/" + appId + "/endpoints/" + endpointId + "/test", testBody(sql, sourceId, Map.of("id", 1), 5, 1000, 1));
            assertEquals(false, failedScript.path("committed").asBoolean());
            assertEquals("failed", failedScript.path("outcome").asString());
            assertEquals(false, failedScript.path("draft").asBoolean());
            assertTrue(failedScript.path("rolledBack").asBoolean());
            assertEquals("failed", failedScript.path("statements").get(0).path("status").asString());
            assertEquals("skipped", failedScript.path("statements").get(1).path("status").asString());
            assertEquals(1, session.executes);
            JsonNode blocked = send(port, "POST", "/api/apps/" + appId + "/endpoints/" + endpointId + "/publish", Map.of());
            assertEquals(false, blocked.path("ok").asBoolean());
            assertEquals("整份脚本没有测试通过，不能发布。", blocked.path("message").asString());
            assertFalse(blocked.has("url"));
            assertFalse(blocked.has("callUrl"));

            session.mode = "rows";
            session.executes = 0;
            JsonNode limited = send(port, "POST", "/api/apps/" + appId + "/endpoints/" + endpointId + "/test", testBody("SELECT a FROM t", sourceId, Map.of(), 5, 1, 10));
            assertEquals("maxReturnRows", limited.path("limitExceeded").asString());
            assertTrue(limited.path("message").asString().contains("返回条数"));
            assertEquals("failed", limited.path("outcome").asString());
            assertEquals(true, limited.path("draft").asBoolean());
            assertTrue(limited.path("message").asString().contains("1 行"), limited.toString());
            assertTrue(limited.path("responsePreview").path("body").path("message").asString().contains("分页"), limited.toString());
            var raisedBody = testBody("SELECT a FROM t", sourceId, Map.of(), 5, 2, 10);
            raisedBody.put("responseShape", "rows");
            JsonNode raised = send(port, "POST", "/api/apps/" + appId + "/endpoints/" + endpointId + "/test", raisedBody);
            assertEquals("passed", raised.path("outcome").asString(), raised.toString());
            assertEquals(2, raised.path("responsePreview").path("body").path("rows").size());
            assertTrue(raised.path("rolledBack").asBoolean());

            JsonNode afterDraft = send(port, "GET", "/api/apps/" + appId + "/endpoints/" + endpointId, null);
            assertEquals(sql, afterDraft.path("sql").asString());
            assertEquals("failed", afterDraft.path("testStatus").asString());
            assertEquals(false, afterDraft.path("published").asBoolean());
            assertTrue(afterDraft.path("callUrl").isNull());

            session.mode = "affected";
            JsonNode affected = send(port, "POST", "/api/apps/" + appId + "/endpoints/" + endpointId + "/test", testBody("UPDATE t SET a = 1 WHERE id = 1", sourceId, Map.of(), 5, 10, 1));
            assertEquals("maxAffectedRows", affected.path("limitExceeded").asString());
            assertTrue(affected.path("message").asString().contains("写入影响行数"));
            assertEquals(true, affected.path("draft").asBoolean());

            session.mode = "timeout";
            JsonNode timed = send(port, "POST", "/api/apps/" + appId + "/endpoints/" + endpointId + "/test", testBody("UPDATE t SET a = 1 WHERE id = 1", sourceId, Map.of(), 5, 10, 10));
            assertEquals("timeout", timed.path("limitExceeded").asString());
            assertTrue(timed.path("message").asString().contains("执行超时"));
            assertEquals(true, timed.path("draft").asBoolean());

            String unknownSql = "UPDATE t SET a = 1 WHERE id = :id";
            var unknownConfig = endpointBodyId("one", unknownSql, sourceId);
            unknownConfig.put("rowVersion",send(port,"GET","/api/apps/"+appId+"/endpoints/"+endpointId,null).path("rowVersion").asLong());
            send(port, "PUT", "/api/apps/" + appId + "/endpoints/" + endpointId, unknownConfig);
            session.mode = "unknown";
            session.executes = 0;
            JsonNode unknown = send(port, "POST", "/api/apps/" + appId + "/endpoints/" + endpointId + "/test", testBody(unknownSql, sourceId, Map.of("id", 1), 5, 1000, 1));
            assertEquals("unknown", unknown.path("outcome").asString());
            assertEquals(false, unknown.path("draft").asBoolean());
            assertEquals("unknown", unknown.path("statements").get(0).path("status").asString());
            assertEquals(false, unknown.path("committed").asBoolean());
            assertEquals(false, unknown.path("rolledBack").asBoolean());
            assertEquals("unknown", unknown.path("transactionStatus").asString());
            assertEquals(1, session.executes);
            JsonNode unknownDetail = send(port, "GET", "/api/apps/" + appId + "/endpoints/" + endpointId, null);
            assertEquals("unknown", unknownDetail.path("testStatus").asString());
            assertEquals(unknownSql, unknownDetail.path("sql").asString());
            JsonNode unknownPublish = send(port, "POST", "/api/apps/" + appId + "/endpoints/" + endpointId + "/publish", Map.of());
            assertEquals("上次测试结果未知，不能发布。", unknownPublish.path("message").asString());

            session.mode = "with";
            session.executes = 0;
            session.sqls.clear();
            session.bound.clear();
            String withSql = SqlTextTest.sample();
            var withConfig = endpointBody("one", withSql, sourceId);
            withConfig.put("rowVersion",unknownDetail.path("rowVersion").asLong());
            JsonNode saved = send(port, "PUT", "/api/apps/" + appId + "/endpoints/" + endpointId, withConfig);
            assertEquals("untested", saved.path("testStatus").asString());
            assertTrue(saved.path("sql").asString().contains(":staffId::numeric"));
            assertFalse(saved.path("sql").asString().contains("999"));
            java.util.LinkedHashMap<String, Object> payload = new java.util.LinkedHashMap<>();
            payload.put("staffId", 7);
            payload.put("orderId", 9);
            JsonNode tested = send(port, "POST", "/api/apps/" + appId + "/endpoints/" + endpointId + "/test", testBody(withSql, sourceId, payload, 5, 1000, 1));
            assertEquals(false, tested.path("committed").asBoolean());
            assertEquals(true, tested.path("rolledBack").asBoolean());
            assertEquals("rolled_back", tested.path("transactionStatus").asString());
            assertEquals("passed", tested.path("outcome").asString());
            assertEquals(false, tested.path("draft").asBoolean());
            assertTrue(tested.path("limitExceeded").isNull());
            assertEquals("manualrecovery", tested.path("outputFields").get(0).asString());
            assertEquals(1, tested.path("statements").size());
            assertEquals("success", tested.path("statements").get(0).path("status").asString());
            assertEquals(1, session.executes);
            assertTrue(session.sqls.get(0).contains("?::numeric"));
            assertFalse(session.sqls.get(0).contains(":staffId"));
            assertFalse(session.sqls.get(0).contains(":orderId"));
            assertEquals(List.of("7", "9"), session.bound.get(0).stream().map(String::valueOf).toList());
            assertFalse(session.sqls.get(0).contains("999"));
            JsonNode opened = send(port, "POST", "/api/apps/" + appId + "/endpoints/" + endpointId + "/publish", Map.of());
            assertEquals(true, opened.path("ok").asBoolean());
            assertEquals(false, opened.path("blocked").asBoolean());
            String expectedCall = "POST http://127.0.0.1:" + port + "/api/open/demo/manual";
            assertEquals(expectedCall, opened.path("callUrl").asString());
            assertEquals("POST", opened.path("method").asString());
            assertEquals("/manual", opened.path("path").asString());
            assertEquals("发布成功。正式调用地址：" + expectedCall, opened.path("message").asString());
            assertFalse(opened.has("url"));
            assertFalse(opened.has("address"));
            JsonNode detail = send(port, "GET", "/api/apps/" + appId + "/endpoints/" + endpointId, null);
            assertEquals(true, detail.path("published").asBoolean());
            assertEquals(expectedCall, detail.path("callUrl").asString());

            JsonNode refs = send(port, "GET", "/api/datasources/" + sourceId + "/references", null);
            assertEquals(endpointId, refs.get(0).path("endpointId").asString());
            HttpResponse<String> conflict = raw(port, "DELETE", "/api/datasources/" + sourceId, null);
            assertEquals(409, conflict.statusCode());
            assertTrue(mapper.readTree(conflict.body()).path("references").isArray());
            JsonNode removed = send(port, "DELETE", "/api/datasources/" + sourceId + "?force=true", null);
            assertEquals(true, removed.path("deleted").asBoolean());

            String stored = Files.readString(dir.resolve("contract-catalog.json"));
            String audit = Files.readString(dir.resolve("audit.log"));
            assertFalse(stored.contains(PASSWORD));
            assertFalse(audit.contains(PASSWORD));
            assertFalse(stored.contains("\"password\""));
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

    private static Map<String, Object> sourceBody(String host, String password) {
        java.util.LinkedHashMap<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("name", "pg");
        body.put("dbType", "postgresql");
        body.put("host", host);
        body.put("port", 5432);
        body.put("database", "postgres");
        body.put("schema", "public");
        body.put("username", "lingye");
        body.put("password", password);
        body.put("options", "sslmode=disable");
        return body;
    }

    private static Map<String, Object> endpointBody(String name, String sql, String sourceId) {
        java.util.LinkedHashMap<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("name", name);
        body.put("path", "/manual");
        body.put("method", "POST");
        body.put("datasourceId", sourceId);
        body.put("jsonExample", "{\"staffId\":999,\"orderId\":999}");
        body.put("params", List.of(
                Map.of("sourceKey", "staffId", "name", "staffId", "type", "integer", "required", true),
                Map.of("sourceKey", "orderId", "name", "orderId", "type", "integer", "required", true)));
        body.put("sql", sql);
        body.put("timeoutSec", 5);
        body.put("maxReturnRows", 1000);
        body.put("maxAffectedRows", 1);
        return body;
    }

    private static Map<String, Object> endpointBodyId(String name, String sql, String sourceId) {
        java.util.LinkedHashMap<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("name", name);
        body.put("path", "/manual");
        body.put("method", "POST");
        body.put("datasourceId", sourceId);
        body.put("jsonExample", "{\"id\":1}");
        body.put("params", List.of(
                Map.of("sourceKey", "id", "name", "id", "type", "integer", "required", true)));
        body.put("sql", sql);
        body.put("timeoutSec", 5);
        body.put("maxReturnRows", 1000);
        body.put("maxAffectedRows", 1);
        return body;
    }

    private static Map<String, Object> testBody(String sql, String sourceId, Map<String, Object> payload, int timeout, int maxReturn, int maxAffected) {
        java.util.LinkedHashMap<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("method", "POST");
        body.put("datasourceId", sourceId);
        body.put("sql", sql);
        java.util.List<Map<String, Object>> params = new java.util.ArrayList<>();
        for (String name : payload.keySet()) params.add(Map.of("sourceKey", name, "name", name, "type", "integer", "required", true));
        body.put("params", params);
        body.put("payload", payload);
        body.put("timeoutSec", timeout);
        body.put("maxReturnRows", maxReturn);
        body.put("maxAffectedRows", maxAffected);
        return body;
    }

    static final class FakeSession implements SqlSession {
        String mode = "ok";
        int executes;
        final List<String> sqls = new ArrayList<>();
        final List<List<Object>> bound = new ArrayList<>();

        @Override public void begin(int timeoutSeconds) {}

        @Override public QueryResult execute(String sql, List<Object> params, int timeoutSeconds, int maxRows) {
            executes++;
            sqls.add(sql);
            bound.add(List.copyOf(params));
            return switch (mode) {
                case "fail" -> throw new SqlFault(SqlFault.Kind.STATEMENT, "第一句失败");
                case "rows" -> new QueryResult(List.of("manualrecovery"), List.of(List.of(1), List.of(2)), 0, true);
                case "affected" -> new QueryResult(List.of(), List.of(), 5, false);
                case "timeout" -> throw new SqlFault(SqlFault.Kind.TIMEOUT, "语句超时");
                case "unknown" -> {
                    if ("unknown-throw".equals(mode)) throw new SqlFault(SqlFault.Kind.TIMEOUT, "语句超时");
                    yield new QueryResult(List.of(), List.of(), 1, false);
                }
                default -> new QueryResult(List.of("manualrecovery"), List.of(List.of(1)), 0, true);
            };
        }

        @Override public void commit() { throw new SqlFault(SqlFault.Kind.COMMIT_UNCONFIRMED, "不应提交"); }
        @Override public boolean rollback() { return !"unknown".equals(mode); }
        @Override public void close() {}
    }
}
