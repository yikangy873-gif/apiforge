package com.lingye.server.contract;

import com.lingye.server.support.TestServer;
import com.lingye.server.RuleException;
import com.lingye.server.bootstrap.LingyeApplication;
import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.sql.SqlFault;
import com.lingye.server.sql.SqlSession;
import com.lingye.server.store.DurableCallLogStore;
import com.lingye.server.support.IsolatedPostgres;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.config.SingletonBeanRegistry;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

/** 版本详情只读已保留快照。试运行执行那份快照并强制回滚，不写调用日志，也不改草稿或发布证明。 */
class RevisionTrialTest {
    private static final Set<String> DETAIL_FIELDS = Set.of(
            "revisionId", "revisionNumber", "timeoutSec", "published", "currentDraft", "mode", "method", "path", "pathMode",
            "successHttpStatus", "transport", "requestPath", "contentType", "datasourceId", "datasourceName", "jsonExample",
            "params", "responseEncoding", "responseShape", "responseTemplate", "responseScript", "successCode", "successMessage",
            "failureCode", "failureMessage", "createdAt", "publishedAt");
    private static final Pattern SELECT_NUMBER = Pattern.compile("(?i)SELECT\\s+(\\d+)");
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @Test
    void detailAllowlistAndSnapshotBoundaries(@TempDir Path dir) throws Exception {
        String app;
        String id;
        String other;
        String publishedId;
        String datasourceId;
        try (Harness harness = new Harness(dir)) {
            Platform platform = harness.platform;
            datasourceId = source(platform, "本机演示库");
            app = app(platform, "员工查询", "staff_query");
            Map<String, Object> created = platform.createEndpoint(app, endpoint(datasourceId, "员工", "/staff", "POST", "SELECT 4 AS n"));
            id = (String) created.get("id");
            String draftId = (String) created.get("revisionId");
            RuleException missing = assertThrows(RuleException.class, () -> platform.getRevision(app, id, draftId));
            assertEquals(404, missing.status);
            assertTrue(harness.sqls.isEmpty());
            assertEquals("passed", platform.testEndpoint(app, id, json.createObjectNode()).get("outcome"));
            assertEquals(true, platform.publish(app, id).get("ok"));
            int setupSql = harness.sqls.size();
            publishedId = (String) platform.getEndpoint(app, id).get("revisionId");
            Map<String, Object> detail = platform.getRevision(app, id, publishedId);
            assertTrue(DETAIL_FIELDS.containsAll(detail.keySet()), detail.keySet().toString());
            assertFalse(detail.containsKey("createdAt"));
            assertFalse(detail.containsKey("publishedAt"));
            assertEquals(Boolean.TRUE, detail.get("published"));
            assertEquals(Boolean.TRUE, detail.get("currentDraft"));
            assertEquals("POST", detail.get("method"));
            assertEquals("/staff", detail.get("path"));
            assertEquals("prefixed", detail.get("pathMode"));
            assertEquals(200, ((Number) detail.get("successHttpStatus")).intValue());
            assertEquals("/api/open/staff_query/staff", detail.get("requestPath"));
            assertEquals("本机演示库", detail.get("datasourceName"));
            assertEquals(publishedId, detail.get("revisionId"));
            assertEquals(((Number)platform.getEndpoint(app,id).get("timeoutSec")).intValue(), ((Number)detail.get("timeoutSec")).intValue());
            JsonNode listed = json.valueToTree(platform.listRevisions(app, id));
            JsonNode listedRow = rowById(listed, publishedId);
            assertEquals(listedRow.path("revisionNumber").asLong(), ((Number) detail.get("revisionNumber")).longValue());
            assertEquals(false, listedRow.path("currentDraft").asBoolean());
            String cipher = json.readTree(Files.readString(dir.resolve("contract-catalog.json")))
                    .path("endpoints").get(0).path("publishedSnapshot").path("frozenSource").path("passwordCipher").asString();
            assertFalse(cipher.isBlank());
            String raw = json.writeValueAsString(detail);
            assertFalse(raw.contains(cipher));
            assertFalse(raw.contains("frozenSource"));
            assertFalse(raw.contains("SELECT 4"));
            assertEquals(setupSql, harness.sqls.size());

            ObjectNode renamedSource = json.valueToTree(sourceBody("改名库", "127.0.0.1", 5432, "public", "fixture-secret"));
            renamedSource.put("rowVersion", ((Number) platform.getSource(datasourceId).get("rowVersion")).longValue());
            platform.updateSource(datasourceId, renamedSource);
            assertEquals("本机演示库", platform.getRevision(app, id, publishedId).get("datasourceName"));
            assertEquals("改名库", platform.getSource(datasourceId).get("name"));
            platform.updateApp(app, json.valueToTree(Map.of("name", "员工查询", "code", "staff_v2",
                    "rowVersion", platform.getApp(app).get("rowVersion"))));
            assertEquals("/api/open/staff_v2/staff", platform.getRevision(app, id, publishedId).get("requestPath"));
            assertEquals("/staff", platform.getRevision(app, id, publishedId).get("path"));

            ObjectNode edit = json.valueToTree(platform.getEndpoint(app, id));
            edit.put("sql", "SELECT 9 AS n");
            edit.put("path", "/draft-path");
            edit.put("jsonExample", "draft-example");
            edit.put("successHttpStatus", 202);
            Map<String, Object> drifted = platform.updateEndpoint(app, id, edit);
            String driftedId = (String) drifted.get("revisionId");
            RuleException draft = assertThrows(RuleException.class, () -> platform.getRevision(app, id, driftedId));
            assertEquals(404, draft.status);
            Map<String, Object> still = platform.getRevision(app, id, publishedId);
            assertEquals(Boolean.TRUE, still.get("published"));
            assertEquals(Boolean.FALSE, still.get("currentDraft"));
            assertEquals("/staff", still.get("path"));
            assertEquals(200, ((Number) still.get("successHttpStatus")).intValue());
            assertEquals("", still.get("jsonExample"));
            other = (String) platform.createEndpoint(app, endpoint(datasourceId, "其他", "/other", "POST", "SELECT 1 AS n")).get("id");
            RuleException cross = assertThrows(RuleException.class, () -> platform.getRevision(app, other, publishedId));
            assertEquals(404, cross.status);
            RuleException unknown = assertThrows(RuleException.class, () -> platform.getRevision(app, id, "not-a-uuid"));
            assertEquals(404, unknown.status);
            platform.deleteEndpoint(app, other);
            RuleException deleted = assertThrows(RuleException.class, () -> platform.getRevision(app, other, publishedId));
            assertEquals(404, deleted.status);
            assertEquals(setupSql, harness.sqls.size());
        }

        Path catalog = dir.resolve("contract-catalog.json");
        ObjectNode root = (ObjectNode) json.readTree(Files.readString(catalog));
        ObjectNode endpoint = (ObjectNode) root.path("endpoints").get(0);
        ArrayNode history = (ArrayNode) endpoint.withArray("revisionHistory");
        String numbered = UUID.randomUUID().toString();
        ObjectNode explicit = snapshot(numbered, "SELECT 8 AS n", datasourceId);
        explicit.put("revisionNumber", 8);
        explicit.put("createdAt", "2026-01-02T03:04:05+08:00");
        explicit.put("publishedAt", "2026-01-02T03:05:06+08:00");
        explicit.put("path", "/legacy");
        explicit.putObject("frozenSource").put("id", datasourceId).put("name", "冻结名").put("passwordCipher", "cipher-secret-value").put("status", "connected");
        history.add(explicit);
        String bare = UUID.randomUUID().toString();
        ObjectNode unnumbered = snapshot(bare, "SELECT 3 AS n", datasourceId);
        unnumbered.remove("revisionNumber");
        history.add(unnumbered);
        String broken = UUID.randomUUID().toString();
        ObjectNode workflow = snapshot(broken, "", datasourceId);
        workflow.put("mode", "workflow");
        workflow.put("method", "POST");
        workflow.set("workflow", json.valueToTree(Map.of("schemaVersion", 1, "steps", List.of(Map.of(
                "name", "lookup", "type", "sql", "sqlAssetCode", "missing", "sqlRevision", 1, "output", "one")))));
        workflow.set("responseMapping", json.valueToTree(Map.of("value", Map.of("ref", "/steps/lookup/data/value"))));
        history.add(workflow);
        Files.writeString(catalog, json.writeValueAsString(root));

        try (Harness harness = new Harness(dir)) {
            Platform platform = harness.platform;
            Map<String, Object> numberedDetail = platform.getRevision(app, id, numbered);
            assertEquals(8L, ((Number) numberedDetail.get("revisionNumber")).longValue());
            assertEquals("2026-01-02T03:04:05+08:00", numberedDetail.get("createdAt"));
            assertEquals("2026-01-02T03:05:06+08:00", numberedDetail.get("publishedAt"));
            assertEquals("冻结名", numberedDetail.get("datasourceName"));
            assertEquals("/legacy", numberedDetail.get("path"));
            assertFalse(json.writeValueAsString(numberedDetail).contains("cipher-secret-value"));
            assertEquals(8L, rowById(json.valueToTree(platform.listRevisions(app, id)), numbered).path("revisionNumber").asLong());
            Map<String, Object> bareDetail = platform.getRevision(app, id, bare);
            long assigned = ((Number) bareDetail.get("revisionNumber")).longValue();
            assertEquals(assigned, rowById(json.valueToTree(platform.listRevisions(app, id)), bare).path("revisionNumber").asLong());
            assertNotEquals(8L, assigned);
            assertFalse(bareDetail.containsKey("createdAt"));
            Map<String, Object> failed = platform.testRevision(app, id, broken, json.createObjectNode());
            assertEquals("failed", failed.get("outcome"));
            assertEquals("revision_test", failed.get("source"));
            assertTrue(String.valueOf(failed.get("message")).contains("SQL"));
            assertTrue(harness.sqls.isEmpty());
            assertEquals("workflow", platform.getRevision(app, id, broken).get("mode"));
        }
    }

    @Test
    void trialRejectsBadInputAndConfigOverrides(@TempDir Path dir) throws Exception {
        try (Harness harness = new Harness(dir)) {
            Platform platform = harness.platform;
            String datasourceId = source(platform, "本机演示库");
            String app = app(platform, "员工查询", "staff_query");
            String id = (String) platform.createEndpoint(app, endpoint(datasourceId, "员工", "/staff", "POST", "SELECT 4 AS n")).get("id");
            assertEquals("passed", platform.testEndpoint(app, id, json.createObjectNode()).get("outcome"));
            assertEquals(true, platform.publish(app, id).get("ok"));
            String revision = (String) platform.getEndpoint(app, id).get("publishedRevisionId");
            byte[] catalog = Files.readAllBytes(dir.resolve("contract-catalog.json"));
            byte[] calls = bytes(dir.resolve("open-calls.jsonl"));

            RuleException array = assertThrows(RuleException.class, () -> platform.testRevision(app, id, revision, json.readTree("[1]")));
            assertEquals(400, array.status);
            assertEquals("版本试运行请求必须是 JSON 对象", array.getMessage());
            RuleException missingAndOverride = assertThrows(RuleException.class,
                    () -> platform.testRevision(app, id, "missing", json.valueToTree(Map.of("sql", "SELECT 9"))));
            assertEquals(400, missingAndOverride.status);
            assertEquals("sql", missingAndOverride.field);
            assertEquals("版本试运行不能覆盖配置：sql", missingAndOverride.getMessage());
            RuleException sourceOverride = assertThrows(RuleException.class,
                    () -> platform.testRevision(app, id, revision, json.valueToTree(Map.of("datasourceId", "other"))));
            assertEquals(400, sourceOverride.status);
            assertEquals("datasourceId", sourceOverride.field);
            RuleException payload = assertThrows(RuleException.class,
                    () -> platform.testRevision(app, id, revision, json.readTree("{\"payload\":[]}")));
            assertEquals(400, payload.status);
            assertEquals("payload", payload.field);
            assertEquals("payload 必须是 JSON 对象", payload.getMessage());
            RuleException query = assertThrows(RuleException.class,
                    () -> platform.testRevision(app, id, revision, json.readTree("{\"query\":null}")));
            assertEquals(400, query.status);
            assertEquals("query", query.field);
            RuleException header = assertThrows(RuleException.class,
                    () -> platform.testRevision(app, id, revision, json.readTree("{\"headers\":{\"X-Token\":1}}")));
            assertEquals(400, header.status);
            assertEquals("headers.X-Token", header.field);
            assertEquals("请求头的值必须是字符串", header.getMessage());
            assertEquals(0, harness.commits.get());
            assertArrayEquals(catalog, Files.readAllBytes(dir.resolve("contract-catalog.json")));
            assertArrayEquals(calls, bytes(dir.resolve("open-calls.jsonl")));

            TestServer server = new TestServer(platform);
            int port = server.start(0);
            try {
                HttpResponse<String> nonObject = post(port, "/api/apps/" + app + "/endpoints/" + id + "/revisions/" + revision + "/test", "[1]");
                assertEquals(400, nonObject.statusCode(), nonObject.body());
                assertTrue(nonObject.body().contains("无法按 JSON 解析"), nonObject.body());
                HttpResponse<String> extra = post(port, "/api/apps/" + app + "/endpoints/" + id + "/revisions/missing/test", "{\"sql\":\"SELECT 9\"}");
                assertEquals(400, extra.statusCode(), extra.body());
                JsonNode extraBody = json.readTree(extra.body());
                assertEquals("sql", extraBody.path("field").asString());
                assertEquals("版本试运行不能覆盖配置：sql", extraBody.path("message").asString());
                HttpResponse<String> absent = get(port, "/api/apps/" + app + "/endpoints/" + id + "/revisions/missing");
                assertEquals(404, absent.statusCode(), absent.body());
                assertEquals("NOT_FOUND", json.readTree(absent.body()).path("code").asString());
            } finally {
                server.stop();
            }
        }
    }

    @Test
    void frozenScriptAndWorkflowDoNotChangeProof(@TempDir Path dir) throws Exception {
        try (Harness harness = new Harness(dir)) {
            Platform platform = harness.platform;
            String datasourceId = source(platform, "本机演示库");
            String app = app(platform, "员工查询", "staff_query");
            ObjectNode script = endpoint(datasourceId, "员工", "/staff", "POST", "SELECT 4 AS n");
            script.put("successHttpStatus", 201);
            script.put("jsonExample", "published-example");
            String id = (String) platform.createEndpoint(app, script).get("id");
            assertEquals("passed", platform.testEndpoint(app, id, json.createObjectNode()).get("outcome"));
            assertEquals(true, platform.publish(app, id).get("ok"));
            Map<String, Object> published = platform.getEndpoint(app, id);
            String revision = (String) published.get("revisionId");
            JsonNode proof = json.valueToTree(published);

            Map<String, Object> same = platform.testRevision(app, id, revision, null, "req-trial-1");
            assertTrialShape(same, revision, 201, "req-trial-1");
            assertEquals(4, json.valueToTree(same).path("responsePreview").path("body").path("rows").get(0).path("n").asInt());
            assertEquals(false, same.get("committed"));
            assertEquals(true, same.get("rolledBack"));
            assertEquals("rolled_back", same.get("transactionStatus"));
            assertEquals("passed", same.get("outcome"));
            assertEquals(proof, json.valueToTree(platform.getEndpoint(app, id)));
            assertEquals(0, harness.commits.get());
            assertTrue(harness.rollbacks.get() >= 1);

            ObjectNode drifted = json.valueToTree(platform.getEndpoint(app, id));
            drifted.put("sql", "SELECT 9 AS n");
            drifted.put("jsonExample", "draft-example");
            platform.updateEndpoint(app, id, drifted);
            JsonNode afterEdit = json.valueToTree(platform.getEndpoint(app, id));
            assertEquals("untested", afterEdit.path("testStatus").asString());
            assertNotEquals(revision, afterEdit.path("revisionId").asString());
            byte[] catalog = Files.readAllBytes(dir.resolve("contract-catalog.json"));
            byte[] calls = bytes(dir.resolve("open-calls.jsonl"));
            int commits = harness.commits.get();
            int historicalSql = harness.sqls.size();
            Map<String, Object> historical = platform.testRevision(app, id, revision, json.valueToTree(Map.of(
                    "payload", Map.of("ignored", true), "headers", Map.of("X-Token", "secret"), "query", Map.of())));
            assertTrialShape(historical, revision, 201, null);
            assertEquals(4, json.valueToTree(historical).path("responsePreview").path("body").path("rows").get(0).path("n").asInt());
            assertTrue(harness.sqls.get(historicalSql).contains("4"), harness.sqls.toString());
            assertFalse(harness.sqls.get(historicalSql).contains("9"), harness.sqls.toString());
            assertEquals(afterEdit, json.valueToTree(platform.getEndpoint(app, id)));
            assertEquals(commits, harness.commits.get());
            assertArrayEquals(catalog, Files.readAllBytes(dir.resolve("contract-catalog.json")));
            assertArrayEquals(calls, bytes(dir.resolve("open-calls.jsonl")));

            ObjectNode getter = endpoint(datasourceId, "查询", "/lookup", "GET", "SELECT :q AS q");
            getter.set("params", json.valueToTree(List.of(Map.of("sourceKey", "q", "name", "q", "type", "string", "required", true))));
            String getId = (String) platform.createEndpoint(app, getter).get("id");
            assertEquals("passed", platform.testEndpoint(app, getId, json.valueToTree(Map.of("payload", Map.of("q", "ok")))).get("outcome"));
            assertEquals(true, platform.publish(app, getId).get("ok"));
            String getRevision = (String) platform.getEndpoint(app, getId).get("publishedRevisionId");
            Map<String, Object> byQuery = platform.testRevision(app, getId, getRevision, json.valueToTree(Map.of(
                    "payload", Map.of("q", "no"), "query", Map.of("q", "yes"))));
            assertEquals("passed", byQuery.get("outcome"));
            assertEquals("yes", json.valueToTree(byQuery).path("responsePreview").path("body").path("rows").get(0).path("q").asString());

            ObjectNode flow = endpoint(datasourceId, "流程", "/flow", "POST", "SELECT 1 AS n");
            flow.put("mode", "workflow");
            flow.put("successHttpStatus", 201);
            flow.set("workflow", json.valueToTree(Map.of("schemaVersion", 1, "allowedHeaders", List.of("x-tenant"), "steps", List.of(Map.of(
                    "name", "lookup", "type", "sql", "sql", "SELECT 1 AS value", "output", "one")))));
            flow.set("responseMapping", json.valueToTree(Map.of(
                    "value", Map.of("ref", "/steps/lookup/data/value"),
                    "tenant", Map.of("ref", "/request/headers/x-tenant"),
                    "path", Map.of("ref", "/context/path"))));
            String flowId = (String) platform.createEndpoint(app, flow).get("id");
            assertEquals("passed", platform.testEndpoint(app, flowId, json.valueToTree(Map.of("headers", Map.of("X-Tenant", "tenant-a")))).get("outcome"));
            assertEquals(true, platform.publish(app, flowId).get("ok"));
            String flowRevision = (String) platform.getEndpoint(app, flowId).get("publishedRevisionId");
            ObjectNode flowEdit = json.valueToTree(platform.getEndpoint(app, flowId));
            ((ObjectNode) flowEdit.path("workflow").path("steps").get(0)).put("sql", "SELECT 2 AS value");
            platform.updateEndpoint(app, flowId, flowEdit);
            JsonNode flowProof = json.valueToTree(platform.getEndpoint(app, flowId));
            int flowSql = harness.sqls.size();
            Map<String, Object> flowTrial = platform.testRevision(app, flowId, flowRevision, json.valueToTree(Map.of("headers", Map.of("X-Tenant", "tenant-a"))));
            JsonNode flowBody = json.valueToTree(flowTrial).path("responsePreview");
            assertEquals("passed", flowTrial.get("outcome"));
            assertEquals(201, flowBody.path("status").asInt());
            assertEquals(1, flowBody.path("body").path("value").asInt());
            assertEquals("tenant-a", flowBody.path("body").path("tenant").asString());
            assertEquals("/api/open/staff_query/flow", flowBody.path("body").path("path").asString());
            assertEquals(flowProof, json.valueToTree(platform.getEndpoint(app, flowId)));
            assertTrue(harness.sqls.get(flowSql).contains("SELECT 1"), harness.sqls.toString());
            assertFalse(harness.sqls.get(flowSql).contains("SELECT 2"), harness.sqls.toString());

            ObjectNode changedSource = json.valueToTree(sourceBody("改名库", "127.0.0.1", 1, "other", "other-password"));
            changedSource.put("rowVersion", ((Number) platform.getSource(datasourceId).get("rowVersion")).longValue());
            platform.updateSource(datasourceId, changedSource);
            assertEquals("stale", platform.getSource(datasourceId).get("status"));
            assertEquals("untested", platform.getEndpoint(app, id).get("testStatus"));
            JsonNode detached = json.valueToTree(platform.getEndpoint(app, id));
            int opened = harness.opened.size();
            Map<String, Object> frozen = platform.testRevision(app, id, revision, json.createObjectNode());
            assertEquals("passed", frozen.get("outcome"));
            assertEquals(4, json.valueToTree(frozen).path("responsePreview").path("body").path("rows").get(0).path("n").asInt());
            Platform.Source used = harness.opened.get(opened);
            assertEquals(5432, used.port);
            assertEquals("public", used.schema);
            assertEquals("本机演示库", used.name);
            ObjectNode stored = (ObjectNode) json.readTree(Files.readString(dir.resolve("contract-catalog.json")));
            String frozenCipher = null;
            for (JsonNode item : stored.path("endpoints")) {
                if (id.equals(item.path("id").asString())) frozenCipher = item.path("publishedSnapshot").path("frozenSource").path("passwordCipher").asString();
            }
            assertNotNull(frozenCipher);
            assertEquals(frozenCipher, used.passwordCipher);
            assertNotEquals(frozenCipher, stored.path("sources").get(0).path("passwordCipher").asString());
            assertEquals(detached, json.valueToTree(platform.getEndpoint(app, id)));
            assertEquals(0, platform.listCalls(app, id, 20, 0).get("total"));

            TestServer server = new TestServer(platform);
            int port = server.start(0);
            try {
                assertNotEquals(18080, port);
                HttpResponse<String> response = post(port, "/api/apps/" + app + "/endpoints/" + id + "/revisions/" + revision + "/test", "{}");
                assertEquals(200, response.statusCode(), response.body());
                JsonNode body = json.readTree(response.body());
                assertEquals("revision_test", body.path("source").asString());
                assertEquals(201, body.path("responsePreview").path("status").asInt());
                assertEquals(4, body.path("responsePreview").path("body").path("rows").get(0).path("n").asInt());
                assertFalse(body.path("requestId").asString().isBlank());
                HttpResponse<String> official = post(port, "/api/open/staff_query/staff", "{}");
                assertEquals(201, official.statusCode(), official.body());
                assertEquals(1, platform.listCalls(app, id, 20, 0).get("total"));
                JsonNode logged = json.valueToTree(platform.listCalls(app, id, 20, 0).get("items")).get(0);
                assertEquals(false, logged.path("test").asBoolean());
                assertEquals("published", logged.path("source").asString());
                assertEquals(revision, logged.path("revisionId").asString());
            } finally {
                server.stop();
            }
        }
    }

    @Test
    void rollbackFailureIsUnknown(@TempDir Path dir) throws Exception {
        try (Harness harness = new Harness(dir)) {
            Platform platform = harness.platform;
            String datasourceId = source(platform, "本机演示库");
            String app = app(platform, "员工查询", "staff_query");
            String id = publish(platform, datasourceId, app, "读取", "/read", "POST", "SELECT 4 AS n", 200);
            String revision = (String) platform.getEndpoint(app, id).get("publishedRevisionId");
            harness.rollbackOk.set(false);
            Map<String, Object> workbench = platform.testEndpoint(app, id, json.createObjectNode());
            assertEquals("unknown", workbench.get("outcome"));
            assertEquals(false, workbench.get("rolledBack"));
            assertEquals("unknown", workbench.get("transactionStatus"));
            JsonNode proof = json.valueToTree(platform.getEndpoint(app, id));
            byte[] catalog = Files.readAllBytes(dir.resolve("contract-catalog.json"));
            byte[] calls = bytes(dir.resolve("open-calls.jsonl"));
            int commits = harness.commits.get();
            Map<String, Object> honest = platform.testRevision(app, id, revision, json.createObjectNode());
            assertEquals("unknown", honest.get("outcome"));
            assertEquals(false, honest.get("committed"));
            assertEquals(false, honest.get("rolledBack"));
            assertEquals("unknown", honest.get("transactionStatus"));
            assertEquals("结果未知，没有自动重试。", honest.get("message"));
            assertEquals(500, json.valueToTree(honest).path("responsePreview").path("status").asInt());
            assertEquals("结果未知，没有自动重试。", json.valueToTree(honest).path("responsePreview").path("body").path("message").asString());
            assertEquals(proof, json.valueToTree(platform.getEndpoint(app, id)));
            assertEquals(commits, harness.commits.get());
            assertArrayEquals(catalog, Files.readAllBytes(dir.resolve("contract-catalog.json")));
            assertArrayEquals(calls, bytes(dir.resolve("open-calls.jsonl")));

            harness.rollbackOk.set(true);
            String writeId = publish(platform, datasourceId, app, "写入", "/write", "POST", "INSERT INTO trial_rows(n) VALUES (7)", 200);
            String writeRevision = (String) platform.getEndpoint(app, writeId).get("publishedRevisionId");
            harness.rollbackOk.set(false);
            Map<String, Object> write = platform.testRevision(app, writeId, writeRevision, json.createObjectNode());
            assertEquals("unknown", write.get("outcome"));
            assertEquals(false, write.get("committed"));
            assertEquals(false, write.get("rolledBack"));
            assertEquals("unknown", write.get("transactionStatus"));
            assertEquals("结果未知，没有自动重试。", write.get("message"));
            assertEquals(0, platform.listCalls(app, writeId, 20, 0).get("total"));

            harness.rollbackOk.set(true);
            harness.explode.set(true);
            JsonNode beforeFault = json.valueToTree(platform.getEndpoint(app, id));
            Map<String, Object> fault = platform.testRevision(app, id, revision, json.createObjectNode());
            assertEquals("failed", fault.get("outcome"));
            assertEquals(true, fault.get("rolledBack"));
            assertEquals("rolled_back", fault.get("transactionStatus"));
            assertTrue(String.valueOf(fault.get("message")).contains("语句炸了"), String.valueOf(fault.get("message")));
            assertEquals(500, json.valueToTree(fault).path("responsePreview").path("status").asInt());
            assertEquals(beforeFault, json.valueToTree(platform.getEndpoint(app, id)));
            assertEquals(0, platform.listCalls(app, id, 20, 0).get("total"));
            assertEquals(0, harness.commits.get());
        }
    }

    @Test
    @Timeout(30)
    void concurrentMutationKeepsTrialIdentity(@TempDir Path dir) throws Exception {
        try (Harness harness = new Harness(dir)) {
            Platform platform = harness.platform;
            String datasourceId = source(platform, "本机演示库");
            String app = app(platform, "shop", "shop");
            ObjectNode flow = endpoint(datasourceId, "流程", "/flow", "POST", "SELECT 1 AS n");
            flow.put("mode", "workflow");
            flow.put("successHttpStatus", 201);
            flow.set("workflow", json.valueToTree(Map.of("steps", List.of(Map.of(
                    "name", "query", "sql", "SELECT 4 AS n", "output", "one")))));
            flow.set("responseMapping", json.valueToTree(Map.of(
                    "n", Map.of("ref", "/steps/query/data/n"),
                    "path", Map.of("ref", "/context/path"))));
            String id = (String) platform.createEndpoint(app, flow).get("id");
            assertEquals("passed", platform.testEndpoint(app, id, json.createObjectNode()).get("outcome"));
            assertEquals(true, platform.publish(app, id).get("ok"));
            String revision = (String) platform.getEndpoint(app, id).get("publishedRevisionId");
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch mutated = new CountDownLatch(1);
            AtomicBoolean once = new AtomicBoolean();
            AtomicReference<Throwable> workerError = new AtomicReference<>();
            AtomicReference<JsonNode> afterMutation = new AtomicReference<>();
            harness.during.set(() -> {
                if (!once.compareAndSet(false, true)) return;
                entered.countDown();
                try {
                    if (!mutated.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("并发修改没有完成");
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(error);
                }
            });
            Thread worker = new Thread(() -> {
                try {
                    if (!entered.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("试运行没有进入执行");
                    ObjectNode edit = json.valueToTree(platform.getEndpoint(app, id));
                    ((ObjectNode) edit.path("workflow").path("steps").get(0)).put("sql", "SELECT 9 AS n");
                    edit.put("path", "/moved");
                    edit.put("successHttpStatus", 202);
                    platform.updateEndpoint(app, id, edit);
                    assertEquals("passed", platform.testEndpoint(app, id, json.createObjectNode()).get("outcome"));
                    assertEquals(true, platform.publish(app, id).get("ok"));
                    platform.updateApp(app, json.valueToTree(Map.of("name", "shop", "code", "shop2",
                            "rowVersion", platform.getApp(app).get("rowVersion"))));
                    afterMutation.set(json.valueToTree(platform.getEndpoint(app, id)));
                } catch (Throwable error) {
                    workerError.set(error);
                } finally {
                    mutated.countDown();
                }
            });
            worker.setDaemon(true);
            worker.start();
            int trialSql = harness.sqls.size();
            Map<String, Object> result;
            try {
                result = platform.testRevision(app, id, revision, json.createObjectNode());
            } finally {
                mutated.countDown();
                worker.join(15_000);
            }
            assertNull(workerError.get());
            assertEquals("passed", result.get("outcome"));
            assertEquals(revision, result.get("revisionId"));
            JsonNode preview = json.valueToTree(result).path("responsePreview");
            assertEquals(201, preview.path("status").asInt());
            assertEquals(4, preview.path("body").path("n").asInt());
            assertEquals("/api/open/shop/flow", preview.path("body").path("path").asString());
            assertTrue(harness.sqls.get(trialSql).contains("4"), harness.sqls.toString());
            assertFalse(harness.sqls.get(trialSql).contains("9"), harness.sqls.toString());
            assertEquals(afterMutation.get(), json.valueToTree(platform.getEndpoint(app, id)));
            assertEquals("shop2", platform.getApp(app).get("code"));
            assertEquals("/moved", platform.getEndpoint(app, id).get("path"));
            assertNotEquals(revision, platform.getEndpoint(app, id).get("publishedRevisionId"));
            assertEquals(0, platform.listCalls(app, id, 20, 0).get("total"));
            assertEquals(0, harness.commits.get());
        }
    }

    @Test
    @Timeout(180)
    void postgresRollbackCallLogAndBothHttpEntries(@TempDir Path dir) throws Exception {
        IsolatedPostgres pg = new IsolatedPostgres(dir.resolve("cluster"));
        assertNotEquals(16332, pg.port);
        String url = "jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres";
        Path data = dir.resolve("catalog");
        Platform platform = Platform.openPostgres(data, url, "lingye", "fixture-password");
        TestServer contract = null;
        ConfigurableApplicationContext boot = null;
        Platform bootPlatform = null;
        try (var connection = pg.connection(); var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE trial_rows(n integer)");
            String datasourceId = source(platform, pg, "本机演示库");
            String app = app(platform, "员工查询", "staff_query");
            ObjectNode script = endpoint(datasourceId, "员工", "/staff", "POST", "INSERT INTO trial_rows(n) VALUES (7) RETURNING n");
            script.put("successHttpStatus", 201);
            script.put("maxAffectedRows", 5);
            script.put("jsonExample", "published-example");
            String id = (String) platform.createEndpoint(app, script).get("id");
            assertEquals("passed", platform.testEndpoint(app, id, json.createObjectNode()).get("outcome"));
            assertEquals(true, platform.publish(app, id).get("ok"));
            String revision = (String) platform.getEndpoint(app, id).get("publishedRevisionId");
            String assetId = platform.createSqlAsset(app, json.valueToTree(Map.of(
                    "name", "lookup", "code", "lookup", "datasourceId", datasourceId, "sql", "SELECT 1 AS value", "params", List.of()))).path("id").asString();
            ObjectNode flow = endpoint(datasourceId, "流程", "/flow", "POST", "SELECT 1 AS n");
            flow.put("mode", "workflow");
            flow.set("workflow", json.valueToTree(Map.of("schemaVersion", 1, "steps", List.of(Map.of(
                    "name", "lookup", "type", "sql", "sqlAssetCode", "lookup", "sqlRevision", 1, "output", "one")))));
            flow.set("responseMapping", json.valueToTree(Map.of("value", Map.of("ref", "/steps/lookup/data/value"))));
            String flowId = (String) platform.createEndpoint(app, flow).get("id");
            assertEquals("passed", platform.testEndpoint(app, flowId, json.createObjectNode()).get("outcome"));
            assertEquals(true, platform.publish(app, flowId).get("ok"));
            String flowRevision = (String) platform.getEndpoint(app, flowId).get("publishedRevisionId");
            assertEquals(0, rows(pg));

            contract = new TestServer(platform);
            int contractPort = contract.start(0);
            assertNotEquals(18080, contractPort);
            int revisions = count(pg, "SELECT count(*) FROM ly_endpoint_revision");
            int drafts = count(pg, "SELECT count(*) FROM ly_endpoint_draft_state");
            int runs = count(pg, "SELECT count(*) FROM ly_test_run");
            JsonNode sameProof = json.valueToTree(platform.getEndpoint(app, id));
            HttpResponse<String> same = post(contractPort, "/api/apps/" + app + "/endpoints/" + id + "/revisions/" + revision + "/test", "");
            assertEquals(200, same.statusCode(), same.body());
            JsonNode sameBody = json.readTree(same.body());
            assertEquals("passed", sameBody.path("outcome").asString());
            assertEquals(false, sameBody.path("committed").asBoolean());
            assertEquals(true, sameBody.path("rolledBack").asBoolean());
            assertEquals("rolled_back", sameBody.path("transactionStatus").asString());
            assertEquals("revision_test", sameBody.path("source").asString());
            assertEquals(true, sameBody.path("draft").asBoolean());
            assertEquals(revision, sameBody.path("revisionId").asString());
            assertTrue(sameBody.path("testedRevisionId").isNull());
            assertEquals(201, sameBody.path("responsePreview").path("status").asInt());
            assertEquals(7, sameBody.path("responsePreview").path("body").path("rows").get(0).path("n").asInt());
            assertEquals(0, rows(pg));
            assertEquals(sameProof, json.valueToTree(platform.getEndpoint(app, id)));
            assertEquals("passed", platform.getEndpoint(app, id).get("testStatus"));
            HttpResponse<String> flowTrial = post(contractPort, "/api/apps/" + app + "/endpoints/" + flowId + "/revisions/" + flowRevision + "/test", "{\"payload\":{}}");
            assertEquals(200, flowTrial.statusCode(), flowTrial.body());
            assertEquals(1, json.readTree(flowTrial.body()).path("responsePreview").path("body").path("value").asInt());
            assertEquals(revisions, count(pg, "SELECT count(*) FROM ly_endpoint_revision"));
            assertEquals(drafts, count(pg, "SELECT count(*) FROM ly_endpoint_draft_state"));
            assertEquals(runs, count(pg, "SELECT count(*) FROM ly_test_run"));
            assertEquals(0, calls(data));
            assertEquals(0, rows(pg));

            HttpResponse<String> official = post(contractPort, "/api/open/staff_query/staff", "{}");
            assertEquals(201, official.statusCode(), official.body());
            assertEquals(7, json.readTree(official.body()).path("rows").get(0).path("n").asInt());
            assertEquals(1, rows(pg));
            assertEquals(1, calls(data));
            JsonNode logged = json.valueToTree(storedCalls(data)).get(0);
            assertEquals(false, logged.path("test").asBoolean());
            assertEquals("published", logged.path("source").asString());
            assertEquals(revision, logged.path("revisionId").asString());
            HttpResponse<String> again = post(contractPort, "/api/apps/" + app + "/endpoints/" + id + "/revisions/" + revision + "/test", "{}");
            assertEquals(200, again.statusCode(), again.body());
            assertEquals("passed", json.readTree(again.body()).path("outcome").asString());
            assertEquals(1, rows(pg));
            assertEquals(1, calls(data));
            assertEquals(revisions, count(pg, "SELECT count(*) FROM ly_endpoint_revision"));
            assertEquals(runs, count(pg, "SELECT count(*) FROM ly_test_run"));

            platform.updateSqlAsset(app, assetId, json.valueToTree(Map.of(
                    "name", "lookup", "rowVersion", 1, "datasourceId", datasourceId, "sql", "SELECT 2 AS value", "params", List.of())));
            HttpResponse<String> frozenAsset = post(contractPort, "/api/apps/" + app + "/endpoints/" + flowId + "/revisions/" + flowRevision + "/test", "{}");
            assertEquals(1, json.readTree(frozenAsset.body()).path("responsePreview").path("body").path("value").asInt(), frozenAsset.body());
            HttpResponse<String> officialFlow = post(contractPort, "/api/open/staff_query/flow", "{}");
            assertEquals(200, officialFlow.statusCode(), officialFlow.body());
            assertEquals(1, json.readTree(officialFlow.body()).path("value").asInt());
            assertEquals(2, calls(data));
            assertEquals(1, rows(pg));

            ObjectNode changedSource = json.valueToTree(sourceBody("改名库", "127.0.0.1", 1, "other", "other-password"));
            changedSource.put("rowVersion", ((Number) platform.getSource(datasourceId).get("rowVersion")).longValue());
            platform.updateSource(datasourceId, changedSource);
            assertEquals("untested", platform.getEndpoint(app, id).get("testStatus"));
            assertEquals("untested", platform.getEndpoint(app, flowId).get("testStatus"));
            String drifted = (String) platform.getEndpoint(app, id).get("revisionId");
            assertNotEquals(revision, drifted);
            int revisionsAfterDetach = count(pg, "SELECT count(*) FROM ly_endpoint_revision");
            int draftsAfterDetach = count(pg, "SELECT count(*) FROM ly_endpoint_draft_state");
            int runsAfterDetach = count(pg, "SELECT count(*) FROM ly_test_run");
            HttpResponse<String> named = get(contractPort, "/api/apps/" + app + "/endpoints/" + id + "/revisions/" + revision);
            assertEquals(200, named.statusCode(), named.body());
            JsonNode namedBody = json.readTree(named.body());
            assertEquals("本机演示库", namedBody.path("datasourceName").asString());
            assertEquals("published-example", namedBody.path("jsonExample").asString());
            assertFalse(namedBody.has("sql"));
            assertFalse(namedBody.has("frozenSource"));
            assertFalse(namedBody.has("passwordCipher"));
            HttpResponse<String> stillFrozen = post(contractPort, "/api/apps/" + app + "/endpoints/" + id + "/revisions/" + revision + "/test", "{}");
            assertEquals(200, stillFrozen.statusCode(), stillFrozen.body());
            assertEquals("passed", json.readTree(stillFrozen.body()).path("outcome").asString());
            assertEquals(7, json.readTree(stillFrozen.body()).path("responsePreview").path("body").path("rows").get(0).path("n").asInt());
            assertEquals(1, rows(pg));
            assertEquals("untested", platform.getEndpoint(app, id).get("testStatus"));
            assertEquals(revisionsAfterDetach, count(pg, "SELECT count(*) FROM ly_endpoint_revision"));
            assertEquals(draftsAfterDetach, count(pg, "SELECT count(*) FROM ly_endpoint_draft_state"));
            assertEquals(runsAfterDetach, count(pg, "SELECT count(*) FROM ly_test_run"));
            assertEquals("INSERT INTO trial_rows(n) VALUES (7) RETURNING n", draftSql(pg, id));
            HttpResponse<String> draftMissing = get(contractPort, "/api/apps/" + app + "/endpoints/" + id + "/revisions/" + drifted);
            assertEquals(404, draftMissing.statusCode(), draftMissing.body());
            HttpResponse<String> denied = post(contractPort, "/api/apps/" + app + "/endpoints/" + id + "/revisions/" + revision + "/test", "{\"method\":\"GET\"}");
            assertEquals(400, denied.statusCode(), denied.body());
            assertEquals("method", json.readTree(denied.body()).path("field").asString());

            byte[] callBytes = Files.readAllBytes(data.resolve("open-calls.jsonl"));
            bootPlatform = Platform.openPostgres(data, url, "lingye", "fixture-password");
            SpringApplication application = new SpringApplication(LingyeApplication.class);
            Platform replacement = bootPlatform;
            application.addInitializers(context -> {
                if (!(context instanceof GenericApplicationContext generic)) throw new IllegalStateException("Boot 上下文无法替换 Platform");
                generic.addBeanFactoryPostProcessor(factory -> {
                    if (factory instanceof BeanDefinitionRegistry registry && registry.containsBeanDefinition("platform")) registry.removeBeanDefinition("platform");
                    ((SingletonBeanRegistry) factory).registerSingleton("platform", replacement);
                });
            });
            boot = application.run(
                    "--server.port=0", "--server.address=127.0.0.1", "--spring.main.banner-mode=off",
                    "--lingye.data=" + data.toAbsolutePath(),
                    "--spring.datasource.url=" + url,
                    "--spring.datasource.username=lingye", "--spring.datasource.password=fixture-password",
                    "--spring.flyway.enabled=false");
            int bootPort = ((WebServerApplicationContext) boot).getWebServer().getPort();
            assertNotEquals(18081, bootPort);
            assertNotEquals(contractPort, bootPort);
            HttpResponse<String> bootDetail = get(bootPort, "/api/apps/" + app + "/endpoints/" + id + "/revisions/" + revision);
            assertEquals(200, bootDetail.statusCode(), bootDetail.body());
            assertEquals("本机演示库", json.readTree(bootDetail.body()).path("datasourceName").asString());
            assertFalse(json.readTree(bootDetail.body()).has("sql"));
            HttpResponse<String> bootTrial = post(bootPort, "/api/apps/" + app + "/endpoints/" + id + "/revisions/" + revision + "/test", "{}");
            assertEquals(200, bootTrial.statusCode(), bootTrial.body());
            assertEquals("revision_test", json.readTree(bootTrial.body()).path("source").asString());
            assertEquals(7, json.readTree(bootTrial.body()).path("responsePreview").path("body").path("rows").get(0).path("n").asInt());
            assertEquals("passed", json.readTree(bootTrial.body()).path("outcome").asString());
            HttpResponse<String> bootArray = post(bootPort, "/api/apps/" + app + "/endpoints/" + id + "/revisions/" + revision + "/test", "[1]");
            assertEquals(400, bootArray.statusCode(), bootArray.body());
            assertEquals("无法按 JSON 解析", json.readTree(bootArray.body()).path("message").asString());
            HttpResponse<String> bootMissing = get(bootPort, "/api/apps/" + app + "/endpoints/" + id + "/revisions/" + drifted);
            assertEquals(404, bootMissing.statusCode(), bootMissing.body());
            assertEquals("NOT_FOUND", json.readTree(bootMissing.body()).path("code").asString());
            assertEquals(1, rows(pg));
            assertEquals(revisionsAfterDetach, count(pg, "SELECT count(*) FROM ly_endpoint_revision"));
            assertEquals(draftsAfterDetach, count(pg, "SELECT count(*) FROM ly_endpoint_draft_state"));
            assertEquals(runsAfterDetach, count(pg, "SELECT count(*) FROM ly_test_run"));
            assertArrayEquals(callBytes, Files.readAllBytes(data.resolve("open-calls.jsonl")));
            assertEquals("untested", platform.getEndpoint(app, id).get("testStatus"));
        } finally {
            if (boot != null) boot.close();
            if (bootPlatform != null) bootPlatform.close();
            if (contract != null) contract.stop();
            else platform.close();
            pg.close();
        }
    }

    private void assertTrialShape(Map<String, Object> result, String revision, int previewStatus, String requestId) {
        assertTrue(result.get("durationMs") instanceof Number, "version trial must report actual execution duration");
        assertTrue(((Number) result.get("durationMs")).longValue() >= 0);
        assertEquals(Boolean.TRUE, result.get("draft"));
        assertEquals(revision, result.get("revisionId"));
        assertEquals("revision_test", result.get("source"));
        assertNull(result.get("testedRevisionId"));
        assertNull(result.get("testedRevisionNumber"));
        if (requestId != null) assertEquals(requestId, result.get("requestId"));
        else assertFalse(String.valueOf(result.get("requestId")).isBlank());
        assertEquals(previewStatus, json.valueToTree(result).path("responsePreview").path("status").asInt());
    }

    private String publish(Platform platform, String datasourceId, String app, String name, String path, String method, String sql, int status) {
        ObjectNode body = endpoint(datasourceId, name, path, method, sql);
        body.put("successHttpStatus", status);
        String id = (String) platform.createEndpoint(app, body).get("id");
        assertEquals("passed", platform.testEndpoint(app, id, json.createObjectNode()).get("outcome"), name);
        assertEquals(true, platform.publish(app, id).get("ok"), name);
        return id;
    }

    private ObjectNode endpoint(String datasourceId, String name, String path, String method, String sql) {
        ObjectNode body = json.createObjectNode();
        body.put("name", name);
        body.put("path", path);
        body.put("method", method);
        body.put("datasourceId", datasourceId);
        body.put("sql", sql);
        body.putArray("params");
        return body;
    }

    private ObjectNode snapshot(String revisionId, String sql, String datasourceId) {
        ObjectNode node = json.createObjectNode();
        node.put("revisionId", revisionId);
        node.put("stamp", "legacy");
        node.put("method", "POST");
        node.put("path", "/staff");
        node.put("contentType", "application/json");
        node.put("datasourceId", datasourceId);
        node.put("sql", sql);
        node.putArray("params");
        node.put("timeoutSec", 5);
        node.put("maxReturnRows", 1000);
        node.put("maxAffectedRows", 5);
        node.put("responseShape", "rows");
        node.put("responseTemplate", "");
        node.put("successCode", "0000");
        node.put("successMessage", "成功");
        node.put("failureCode", "9999");
        node.put("failureMessage", "失败");
        node.put("jsonExample", "");
        node.put("mode", "script");
        return node;
    }

    private String app(Platform platform, String name, String code) {
        return (String) platform.createApp(json.valueToTree(Map.of("name", name, "code", code))).get("id");
    }

    private String source(Platform platform, String name) {
        var body = json.valueToTree(sourceBody(name, "127.0.0.1", 5432, "public", "fixture-secret"));
        assertEquals(true, platform.testConnection(body).get("ok"));
        return (String) platform.createSource(body).get("id");
    }

    private String source(Platform platform, IsolatedPostgres pg, String name) {
        var body = json.valueToTree(sourceBody(name, "127.0.0.1", pg.port, "public", "fixture-password"));
        assertEquals(true, platform.testConnection(body).get("ok"));
        return (String) platform.createSource(body).get("id");
    }

    private Map<String, Object> sourceBody(String name, String host, int port, String schema, String password) {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("name", name);
        source.put("dbType", "postgresql");
        source.put("host", host);
        source.put("port", port);
        source.put("database", "postgres");
        source.put("schema", schema);
        source.put("username", "lingye");
        source.put("password", password);
        return source;
    }

    private JsonNode rowById(JsonNode rows, String revisionId) {
        for (JsonNode row : rows) if (revisionId.equals(row.path("revisionId").asString())) return row;
        fail("缺少修订 " + revisionId);
        return null;
    }

    private HttpResponse<String> get(int port, String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(8)).GET().build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(int port, String path, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body == null ? "" : body))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private byte[] bytes(Path path) throws Exception {
        return Files.exists(path) ? Files.readAllBytes(path) : null;
    }

    private int rows(IsolatedPostgres pg) throws Exception {
        try (var connection = pg.connection(); var statement = connection.createStatement(); var result = statement.executeQuery("SELECT count(*) FROM trial_rows")) {
            assertTrue(result.next());
            return result.getInt(1);
        }
    }

    private int count(IsolatedPostgres pg, String sql) throws Exception {
        try (var connection = pg.connection(); var statement = connection.createStatement(); var result = statement.executeQuery(sql)) {
            assertTrue(result.next());
            return result.getInt(1);
        }
    }

    private String draftSql(IsolatedPostgres pg, String endpointId) throws Exception {
        try (var connection = pg.connection(); var query = connection.prepareStatement("SELECT sql_text FROM ly_endpoint_draft_state WHERE endpoint_id=?")) {
            query.setObject(1, UUID.fromString(endpointId));
            try (var result = query.executeQuery()) {
                assertTrue(result.next());
                return result.getString(1);
            }
        }
    }

    private int calls(Path data) throws Exception {
        return storedCalls(data).size();
    }

    private List<Map<String, Object>> storedCalls(Path data) throws Exception {
        if (!Files.exists(data.resolve("open-calls.jsonl"))) return List.of();
        try (var store = new DurableCallLogStore(data, 100_000, Duration.ZERO)) {
            assertEquals(true, store.status().get("durable"));
            return store.snapshot();
        }
    }

    private final class Harness implements AutoCloseable {
        final List<String> sqls = java.util.Collections.synchronizedList(new ArrayList<>());
        final List<Platform.Source> opened = java.util.Collections.synchronizedList(new ArrayList<>());
        final AtomicReference<Runnable> during = new AtomicReference<>(() -> {});
        final AtomicBoolean rollbackOk = new AtomicBoolean(true);
        final AtomicBoolean explode = new AtomicBoolean(false);
        final AtomicInteger commits = new AtomicInteger();
        final AtomicInteger rollbacks = new AtomicInteger();
        final Platform platform;

        Harness(Path dir) {
            platform = new Platform(dir, request -> ConnectionTester.Probe.ok("16", 16, true), new VersionRegistry(dir.resolve("versions.json")), this::open);
        }

        private SqlSession open(Platform.Source source, com.lingye.server.datasource.SecretBox secrets, int timeout) {
            opened.add(source);
            return new SqlSession() {
                public void begin(int timeout) {}
                public QueryResult execute(String sql, List<Object> params, int timeout, int maxRows) {
                    sqls.add(sql);
                    during.get().run();
                    if (explode.get()) throw new SqlFault(SqlFault.Kind.STATEMENT, "语句炸了");
                    String lower = sql.toLowerCase();
                    if (lower.contains(" as q")) return new QueryResult(List.of("q"), List.of(List.of(params.isEmpty() ? null : params.get(0))), -1, true);
                    Matcher number = SELECT_NUMBER.matcher(sql);
                    if (number.find()) {
                        String column = lower.contains("as value") ? "value" : "n";
                        return new QueryResult(List.of(column), List.of(List.of(Integer.valueOf(number.group(1)))), -1, true);
                    }
                    if (lower.contains("insert")) return new QueryResult(List.of(), List.of(), 1, false);
                    return new QueryResult(List.of("n"), List.of(List.of(0)), -1, true);
                }
                public void commit() { commits.incrementAndGet(); }
                public boolean rollback() { rollbacks.incrementAndGet(); return rollbackOk.get(); }
                public void close() {}
            };
        }

        public void close() { platform.close(); }
    }
}
