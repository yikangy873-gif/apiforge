package com.lingye.server.contract;

import com.lingye.server.support.TestServer;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.lingye.server.RuleException;
import com.lingye.server.sql.ParameterPolicy;
import com.lingye.server.support.IsolatedPostgres;
import com.lingye.server.workflow.WorkflowEngine;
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
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.ObjectMapper;

/** 嵌套请求路径：JSON 目录、PostgreSQL 元库、隔离 HTTP 和旧记录读取。不改动已有业务接口。 */
class NestedRequestPathTest {
    private static final String SQL = "SELECT CAST(:state AS text) AS state";
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newHttpClient();
    private int httpPort;

    @Test
    void definitionRejectsBadPathsGetAndWorkflow(@TempDir Path dir) {
        Platform platform = Platform.open(dir);
        String app = (String) platform.createApp(mapper.valueToTree(Map.of("name", "nested", "code", "nested"))).get("id");
        RuleException bad = assertThrows(RuleException.class, () -> platform.createEndpoint(app, mapper.valueToTree(endpoint("bad", null, "data..state"))));
        assertEquals("state", bad.field);
        assertTrue(bad.getMessage().contains("data..state"));
        ObjectNode nonString = (ObjectNode) mapper.valueToTree(endpoint("typed", null, null));
        ((ObjectNode) nonString.path("params").get(0)).put("requestPath", 1);
        assertThrows(RuleException.class, () -> platform.createEndpoint(app, nonString));
        RuleException get = assertThrows(RuleException.class, () -> platform.createEndpoint(app, mapper.valueToTree(getEndpoint())));
        assertEquals("state", get.field);
        assertTrue(get.getMessage().contains("GET"));
        assertThrows(RuleException.class, () -> ParameterPolicy.validate(SQL, "GET", List.of(
                new Platform.Param("imported", "state", "string", true, false, false, null, "", null, null, "data.state"))));
        JsonNode flow = mapper.valueToTree(List.of(Map.of("name", "state", "type", "string", "requestPath", "data.state")));
        RuleException workflow = assertThrows(RuleException.class, () -> WorkflowEngine.parameters(flow));
        assertEquals("state", workflow.field);
        assertEquals(null, WorkflowEngine.parameters(mapper.valueToTree(List.of(Map.of("name", "state", "type", "string", "requestPath", "  ")))).get(0).requestPath());
        String tooLong = String.join(".", java.util.Collections.nCopies(17, "a".repeat(63)));
        RuleException length = assertThrows(RuleException.class, () -> platform.createEndpoint(app, mapper.valueToTree(endpoint("long", null, tooLong))));
        assertEquals("state", length.field);
        assertTrue(length.getMessage().contains("请求取值路径超过 1024 字符"));
        String tooMany = String.join(".", java.util.Collections.nCopies(33, "a"));
        RuleException segments = assertThrows(RuleException.class, () -> platform.createEndpoint(app, mapper.valueToTree(endpoint("segments", null, tooMany))));
        assertEquals("state", segments.field);
        assertTrue(segments.getMessage().contains("请求取值路径最多 32 段"));
    }

    @Test
    void absentBlankAndNullPathsDoNotCreateRevision(@TempDir Path dir) throws Exception {
        Platform platform = Platform.open(dir);
        String app = (String) platform.createApp(mapper.valueToTree(Map.of("name", "nested", "code", "nested"))).get("id");
        Map<String, Object> created = platform.createEndpoint(app, mapper.valueToTree(endpoint("plain", null, null)));
        String id = (String) created.get("id");
        String revision = (String) created.get("revisionId");
        ObjectNode catalog = (ObjectNode) mapper.readTree(Files.readString(dir.resolve("contract-catalog.json")));
        ((ObjectNode) catalog.path("endpoints").get(0).path("params").get(0)).remove("requestPath");
        Files.writeString(dir.resolve("contract-catalog.json"), mapper.writeValueAsString(catalog));
        Platform reopened = Platform.open(dir);
        Map<String, Object> loaded = reopened.getEndpoint(app, id);
        assertEquals(revision, loaded.get("revisionId"));
        assertEquals("untested", loaded.get("testStatus"));
        assertEquals(null, params(loaded).get(0).requestPath());
        for (Object path : new Object[] {null, "", "   "}) {
            ObjectNode body = (ObjectNode) mapper.valueToTree(reopened.getEndpoint(app, id));
            if (path == null) ((ObjectNode) body.path("params").get(0)).putNull("requestPath");
            else ((ObjectNode) body.path("params").get(0)).put("requestPath", String.valueOf(path));
            Map<String, Object> saved = reopened.updateEndpoint(app, id, body);
            assertEquals(revision, saved.get("revisionId"));
            assertEquals("untested", saved.get("testStatus"));
        }
        ObjectNode omitted = (ObjectNode) mapper.valueToTree(reopened.getEndpoint(app, id));
        ((ObjectNode) omitted.path("params").get(0)).remove("requestPath");
        assertEquals(revision, reopened.updateEndpoint(app, id, omitted).get("revisionId"));
        ObjectNode explicit = (ObjectNode) mapper.valueToTree(reopened.getEndpoint(app, id));
        ((ObjectNode) explicit.path("params").get(0)).put("requestPath", "state");
        Map<String, Object> changed = reopened.updateEndpoint(app, id, explicit);
        assertNotEquals(revision, changed.get("revisionId"));
        assertEquals("state", params(changed).get(0).requestPath());
    }

    @Test
    void publishedNestedCallStaysStableAcrossDraftReloadAndRestart(@TempDir Path dir) throws Exception {
        try (var pg = new IsolatedPostgres(dir)) {
            Platform platform = Platform.open(dir.resolve("app"));
            String app = (String) platform.createApp(mapper.valueToTree(Map.of("name", "nested", "code", "nest"))).get("id");
            String sourceId = connect(platform, pg.port);
            Map<String, Object> state = param("data.state");
            Map<String, Object> config = endpoint("nested", sourceId, null);
            config.put("params", List.of(state));
            String id = (String) platform.createEndpoint(app, mapper.valueToTree(config)).get("id");
            JsonNode passed = test(platform, app, id, Map.of("data", Map.of("state", "X")));
            assertEquals("passed", passed.path("outcome").asString(), passed.toString());
            assertEquals("X", passed.path("result").path("rows").get(0).path("state").asString());
            Map<String, Object> both = new LinkedHashMap<>();
            both.put("state", "Y");
            both.put("data", Map.of("state", "X"));
            assertEquals("X", test(platform, app, id, both).path("result").path("rows").get(0).path("state").asString());
            JsonNode missing = test(platform, app, id, Map.of("state", "X"));
            assertEquals("failed", missing.path("outcome").asString());
            assertEquals("state", missing.path("field").asString());
            assertTrue(missing.path("message").asString().contains("data.state"));
            Map<String, Object> broken = new LinkedHashMap<>();
            broken.put("data", null);
            assertTrue(test(platform, app, id, broken).path("message").asString().contains("请求结构错误"));
            String nasty = "'; DROP TABLE items; --";
            assertEquals(nasty, test(platform, app, id, Map.of("data", Map.of("state", nasty))).path("result").path("rows").get(0).path("state").asString());
            assertEquals("passed", test(platform, app, id, Map.of("data", Map.of("state", "X"))).path("outcome").asString());
            Map<String, Object> qualified = platform.getEndpoint(app, id);
            String revision = (String) qualified.get("revisionId");
            ObjectNode samePath = (ObjectNode) mapper.valueToTree(qualified);
            ((ObjectNode) samePath.path("params").get(0)).put("requestPath", "data.state");
            samePath.set("testInput", mapper.valueToTree(Map.of("payload", Map.of("data", Map.of("state", "X")))));
            Map<String, Object> kept = platform.updateEndpoint(app, id, samePath);
            assertEquals(revision, kept.get("revisionId"));
            assertEquals("passed", kept.get("testStatus"));
            assertEquals(true, platform.publish(app, id).get("ok"));
            assertEquals("X", call(platform, Map.of("data", Map.of("state", "X"))));
            RuleException topLevel = assertThrows(RuleException.class, () -> platform.openInvoke("POST", "nest/nested", mapper.valueToTree(Map.of("state", "X"))));
            assertEquals("state", topLevel.field);
            assertTrue(topLevel.getMessage().contains("data.state"));
            state.put("requestPath", "filter.state");
            config.put("rowVersion", platform.getEndpoint(app, id).get("rowVersion"));
            Map<String, Object> drafted = platform.updateEndpoint(app, id, mapper.valueToTree(config));
            assertNotEquals(revision, drafted.get("revisionId"));
            assertEquals("untested", drafted.get("testStatus"));
            assertEquals(false, platform.publish(app, id).get("ok"));
            assertEquals("data.state", mapper.valueToTree(platform.getEndpoint(app, id).get("publishedContract")).path("params").get(0).path("requestPath").asString());
            assertEquals("X", call(platform, Map.of("data", Map.of("state", "X"))));
            assertThrows(RuleException.class, () -> platform.openInvoke("POST", "nest/nested", mapper.valueToTree(Map.of("filter", Map.of("state", "Y")))));
            Platform restarted = Platform.open(dir.resolve("app"));
            assertEquals("X", call(restarted, Map.of("data", Map.of("state", "X"))));
            assertEquals("data.state", mapper.valueToTree(restarted.getEndpoint(app, id).get("publishedContract")).path("params").get(0).path("requestPath").asString());
            restarted.rollback(app, id, mapper.valueToTree(Map.of("revisionId", revision,
                    "rowVersion", restarted.getEndpoint(app, id).get("rowVersion"))));
            assertEquals("data.state", params(restarted.getEndpoint(app, id)).get(0).requestPath());
            assertEquals("X", call(restarted, Map.of("data", Map.of("state", "X"))));
            platform.close();
            restarted.close();
        }
    }

    @Test
    void postgresMetaKeepsPublishedPathAcrossReopenSecondInstanceAndRollback(@TempDir Path dir) throws Exception {
        try (var pg = new IsolatedPostgres(dir)) {
            String url = "jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres";
            Path catalog = dir.resolve("meta");
            String app;
            String id;
            String revision;
            try (Platform platform = Platform.openPostgres(catalog, url, "lingye", "fixture-password")) {
                app = (String) platform.createApp(mapper.valueToTree(Map.of("name", "meta", "code", "meta"))).get("id");
                String sourceId = connect(platform, pg.port);
                String createdId = (String) platform.createEndpoint(app, mapper.valueToTree(endpoint("nested", sourceId, "data.state"))).get("id");
                id = createdId;
                JsonNode passed = test(platform, app, id, Map.of("data", Map.of("state", "X")));
                assertEquals("passed", passed.path("outcome").asString(), passed.toString());
                assertEquals("X", passed.path("result").path("rows").get(0).path("state").asString());
                Map<String, Object> published = platform.publish(app, id);
                assertEquals(true, published.get("ok"));
                revision = (String) published.get("revisionId");
                assertEquals("X", call(platform, "meta/nested", Map.of("data", Map.of("state", "X"))));
                ObjectNode draft = (ObjectNode) mapper.valueToTree(platform.getEndpoint(app, id));
                ((ObjectNode) draft.path("params").get(0)).put("requestPath", "filter.state");
                Map<String, Object> drafted = platform.updateEndpoint(app, id, draft);
                assertNotEquals(revision, drafted.get("revisionId"));
                assertEquals("untested", drafted.get("testStatus"));
                assertEquals(true, drafted.get("draftDiffersFromPublished"));
                assertEquals(false, platform.publish(app, id).get("ok"));
                assertEquals("data.state", contractPath(platform, app, id));
                assertEquals("filter.state", params(drafted).get(0).requestPath());
                assertEquals("X", call(platform, "meta/nested", Map.of("data", Map.of("state", "X"))));
                RuleException filter = assertThrows(RuleException.class, () -> platform.openInvoke("POST", "meta/nested", mapper.valueToTree(Map.of("filter", Map.of("state", "Y")))));
                assertEquals("state", filter.field);
                assertTrue(filter.getMessage().contains("data.state"));
            }
            assertFalse(Files.exists(catalog.resolve("contract-catalog.json")));
            boolean sawPublished = false;
            boolean sawDraft = false;
            for (String stored : revisionParams(pg, id)) {
                String path = mapper.readTree(stored).get(0).path("requestPath").asString();
                if ("data.state".equals(path)) sawPublished = true;
                if ("filter.state".equals(path)) sawDraft = true;
            }
            assertTrue(sawPublished, "params_json 应保存已发布路径");
            assertTrue(sawDraft, "params_json 应保存草稿路径");
            try (var connection = pg.connection(); var statement = connection.createStatement();
                    var columns = statement.executeQuery("SELECT table_name FROM information_schema.columns WHERE table_schema='public' AND column_name='request_path' ORDER BY table_name")) {
                assertTrue(columns.next());
                assertEquals("ly_active_route", columns.getString(1));
                assertFalse(columns.next(), "参数 requestPath 仍只在 params_json，不能另建同名列");
            }
            try (var connection = pg.connection(); var route = connection.prepareStatement(
                    "SELECT request_path, path_normalized, snapshot_json->>'path' FROM ly_active_route WHERE endpoint_id=?::uuid")) {
                route.setString(1, id);
                try (var rows = route.executeQuery()) {
                    assertTrue(rows.next());
                    assertEquals("/api/open/meta/nested", rows.getString(1));
                    assertEquals("/nested", rows.getString(2));
                    assertEquals("/nested", rows.getString(3));
                    assertFalse(rows.next());
                }
            }
            try (Platform reopened = Platform.openPostgres(catalog, url, "lingye", "fixture-password");
                    Platform second = Platform.openPostgres(catalog, url, "lingye", "fixture-password")) {
                assertEquals("data.state", contractPath(reopened, app, id));
                assertEquals("data.state", contractPath(second, app, id));
                assertEquals("filter.state", params(reopened.getEndpoint(app, id)).get(0).requestPath());
                assertEquals("filter.state", params(second.getEndpoint(app, id)).get(0).requestPath());
                assertEquals(revision, reopened.getEndpoint(app, id).get("publishedRevisionId"));
                assertEquals(revision, second.getEndpoint(app, id).get("publishedRevisionId"));
                assertEquals("X", call(reopened, "meta/nested", Map.of("data", Map.of("state", "X"))));
                assertEquals("X", call(second, "meta/nested", Map.of("data", Map.of("state", "X"))));
                second.rollback(app, id, mapper.valueToTree(Map.of("revisionId", revision,
                        "rowVersion", second.getEndpoint(app, id).get("rowVersion"))));
                Map<String, Object> rolled = reopened.getEndpoint(app, id);
                assertEquals("data.state", params(rolled).get(0).requestPath());
                assertEquals("imported", params(rolled).get(0).sourceKey());
                assertEquals("data.state", contractPath(reopened, app, id));
                assertEquals(revision, rolled.get("publishedRevisionId"));
                assertEquals("X", call(second, "meta/nested", Map.of("data", Map.of("state", "X"))));
            }
        }
    }

    @Test
    void httpSaveAndFormalCallUsePayloadOnlyForTest(@TempDir Path dir) throws Exception {
        try (var pg = new IsolatedPostgres(dir)) {
            Platform platform = Platform.open(dir.resolve("http-app"));
            TestServer server = new TestServer(platform);
            try {
                httpPort = server.start(0);
                var source = new LinkedHashMap<>(ProofIsolationTest.source("127.0.0.1"));
                source.put("port", pg.port);
                source.put("username", "lingye");
                source.put("password", "fixture-password");
                assertEquals(true, http("POST", "/api/datasources/test-connection", source).path("ok").asBoolean());
                String sourceId = http("POST", "/api/datasources", source).path("id").asString();
                String appId = http("POST", "/api/apps", Map.of("name", "http", "code", "httppath")).path("id").asString();
                String endpoints = "/api/apps/" + appId + "/endpoints";
                JsonNode created = http("POST", endpoints, endpoint("nested", sourceId, "data.state"));
                assertEquals("imported", created.path("params").get(0).path("sourceKey").asString());
                assertEquals("data.state", created.path("params").get(0).path("requestPath").asString());
                String id = created.path("id").asString();
                JsonNode detail = http("GET", endpoints + "/" + id, null);
                assertEquals("data.state", detail.path("params").get(0).path("requestPath").asString());
                JsonNode unwrapped = http("POST", endpoints + "/" + id + "/test", Map.of("data", Map.of("state", "X")));
                assertEquals("failed", unwrapped.path("outcome").asString(), unwrapped.toString());
                assertEquals("state", unwrapped.path("field").asString());
                assertTrue(unwrapped.path("message").asString().contains("data.state"));
                JsonNode wrapped = http("POST", endpoints + "/" + id + "/test", Map.of("payload", Map.of("data", Map.of("state", "X"))));
                assertEquals("passed", wrapped.path("outcome").asString(), wrapped.toString());
                assertEquals("X", wrapped.path("result").path("rows").get(0).path("state").asString());
                String revision = http("GET", endpoints + "/" + id, null).path("revisionId").asString();
                JsonNode receipt = http("POST", endpoints + "/" + id + "/publish", Map.of("expectedRevisionId", revision));
                assertEquals(true, receipt.path("ok").asBoolean(), receipt.toString());
                assertEquals("data.state", http("GET", endpoints + "/" + id, null).path("publishedContract").path("params").get(0).path("requestPath").asString());
                assertEquals("X", http("POST", "/api/open/httppath/nested", Map.of("data", Map.of("state", "X"))).path("rows").get(0).path("state").asString());
                JsonNode flat = http("POST", "/api/open/httppath/nested", Map.of("state", "X"), 400);
                assertEquals("state", flat.path("field").asString());
                assertTrue(flat.path("message").asString().contains("data.state"));
                JsonNode enveloped = http("POST", "/api/open/httppath/nested", Map.of("payload", Map.of("data", Map.of("state", "X"))), 400);
                assertEquals("state", enveloped.path("field").asString());
                ObjectNode changed = (ObjectNode) http("GET", endpoints + "/" + id, null);
                ((ObjectNode) changed.path("params").get(0)).put("requestPath", "filter.state");
                JsonNode saved = http("PUT", endpoints + "/" + id, changed);
                assertEquals("filter.state", saved.path("params").get(0).path("requestPath").asString());
                JsonNode after = http("GET", endpoints + "/" + id, null);
                assertEquals("filter.state", after.path("params").get(0).path("requestPath").asString());
                assertEquals("untested", after.path("testStatus").asString());
                assertEquals("data.state", after.path("publishedContract").path("params").get(0).path("requestPath").asString());
                assertEquals("X", http("POST", "/api/open/httppath/nested", Map.of("data", Map.of("state", "X"))).path("rows").get(0).path("state").asString());
                JsonNode draftPath = http("POST", "/api/open/httppath/nested", Map.of("filter", Map.of("state", "Y")), 400);
                assertEquals("state", draftPath.path("field").asString());
                assertTrue(draftPath.path("message").asString().contains("data.state"));
            } finally {
                server.stop();
            }
        }
    }

    @Test
    void publishedLegacyRecordKeepsQualificationAndFlatCall(@TempDir Path dir) throws Exception {
        try (var pg = new IsolatedPostgres(dir)) {
            Path catalogDir = dir.resolve("legacy-app");
            String app;
            String id;
            String revision;
            String tested;
            try (Platform platform = Platform.open(catalogDir)) {
                app = (String) platform.createApp(mapper.valueToTree(Map.of("name", "legacy", "code", "legacy"))).get("id");
                String sourceId = connect(platform, pg.port);
                id = (String) platform.createEndpoint(app, mapper.valueToTree(endpoint("plain", sourceId, null))).get("id");
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("imported", "Y");
                payload.put("state", "X");
                JsonNode passed = test(platform, app, id, payload);
                assertEquals("passed", passed.path("outcome").asString(), passed.toString());
                assertEquals("X", passed.path("result").path("rows").get(0).path("state").asString());
                assertEquals(true, platform.publish(app, id).get("ok"));
                Map<String, Object> qualified = platform.getEndpoint(app, id);
                revision = (String) qualified.get("revisionId");
                tested = (String) qualified.get("testedRevisionId");
                assertEquals(revision, tested);
                assertTrue(tested != null && !tested.isBlank());
                assertEquals("X", call(platform, "legacy/plain", payload));
            }
            Path catalogFile = catalogDir.resolve("contract-catalog.json");
            ObjectNode root = (ObjectNode) mapper.readTree(Files.readString(catalogFile));
            stripRequestPath(root);
            Files.writeString(catalogFile, mapper.writeValueAsString(root));
            assertFalse(Files.readString(catalogFile).contains("requestPath"));
            try (Platform reopened = Platform.open(catalogDir)) {
                Map<String, Object> loaded = reopened.getEndpoint(app, id);
                assertEquals(revision, loaded.get("revisionId"));
                assertEquals(tested, loaded.get("testedRevisionId"));
                assertEquals("passed", loaded.get("testStatus"));
                assertEquals(true, loaded.get("testCurrent"));
                assertEquals(false, loaded.get("draftDiffersFromPublished"));
                assertEquals(null, params(loaded).get(0).requestPath());
                JsonNode published = mapper.valueToTree(loaded.get("publishedContract"));
                assertFalse(published.path("params").get(0).hasNonNull("requestPath"));
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("imported", "Y");
                payload.put("state", "X");
                assertEquals("X", call(reopened, "legacy/plain", payload));
                ObjectNode inputOnly = (ObjectNode) mapper.valueToTree(reopened.getEndpoint(app, id));
                inputOnly.set("testInput", mapper.readTree("{\"payload\":{\"state\":\"saved\"},\"headers\":{},\"query\":{}}"));
                assertLegacyPreserved(reopened, app, id, revision, tested, published, inputOnly);
                for (Object path : new Object[] {null, "", "   "}) {
                    ObjectNode body = (ObjectNode) mapper.valueToTree(reopened.getEndpoint(app, id));
                    if (path == null) ((ObjectNode) body.path("params").get(0)).putNull("requestPath");
                    else ((ObjectNode) body.path("params").get(0)).put("requestPath", String.valueOf(path));
                    assertLegacyPreserved(reopened, app, id, revision, tested, published, body);
                }
                ObjectNode omitted = (ObjectNode) mapper.valueToTree(reopened.getEndpoint(app, id));
                ((ObjectNode) omitted.path("params").get(0)).remove("requestPath");
                assertLegacyPreserved(reopened, app, id, revision, tested, published, omitted);
            }
        }
    }

    private JsonNode test(Platform platform, String app, String id, Map<String, Object> payload) {
        return mapper.valueToTree(platform.testEndpoint(app, id, mapper.valueToTree(Map.of("payload", payload))));
    }

    private String call(Platform platform, Map<String, Object> body) {
        return call(platform, "nest/nested", body);
    }

    private String call(Platform platform, String route, Map<String, Object> body) {
        return mapper.valueToTree(platform.openInvoke("POST", route, mapper.valueToTree(body))).path("rows").get(0).path("state").asString();
    }

    private String contractPath(Platform platform, String app, String id) {
        return mapper.valueToTree(platform.getEndpoint(app, id).get("publishedContract")).path("params").get(0).path("requestPath").asString();
    }

    private static List<String> revisionParams(IsolatedPostgres pg, String endpointId) throws Exception {
        List<String> rows = new ArrayList<>();
        try (var connection = pg.connection();
                var query = connection.prepareStatement("""
                        SELECT params_json::text FROM ly_endpoint_revision WHERE endpoint_id=?
                        UNION ALL
                        SELECT params_json::text FROM ly_endpoint_draft_state WHERE endpoint_id=?
                        """)) {
            query.setObject(1, UUID.fromString(endpointId));
            query.setObject(2, UUID.fromString(endpointId));
            try (var result = query.executeQuery()) {
                while (result.next()) rows.add(result.getString(1));
            }
        }
        return rows;
    }

    private JsonNode http(String method, String path, Object body) throws Exception {
        return http(method, path, body, 200);
    }

    private JsonNode http(String method, String path, Object body, int status) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + httpPort + path)).timeout(Duration.ofSeconds(20));
        if (body == null) request.method(method, HttpRequest.BodyPublishers.noBody());
        else request.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
        var response = httpClient.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(status, response.statusCode(), response.body());
        return mapper.readTree(response.body().isBlank() ? "{}" : response.body());
    }

    private void assertLegacyPreserved(Platform platform, String app, String id, String revision, String tested, JsonNode published, JsonNode update) {
        Map<String, Object> saved = platform.updateEndpoint(app, id, update);
        assertEquals(revision, saved.get("revisionId"));
        assertEquals(tested, saved.get("testedRevisionId"));
        assertEquals("passed", saved.get("testStatus"));
        assertEquals(true, saved.get("testCurrent"));
        assertEquals(revision, saved.get("publishedRevisionId"));
        assertEquals(published, mapper.valueToTree(saved.get("publishedContract")));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("imported", "Y");
        payload.put("state", "X");
        assertEquals("X", call(platform, "legacy/plain", payload));
    }

    private static void stripRequestPath(JsonNode node) {
        if (node instanceof ObjectNode object) {
            List<String> names = new ArrayList<>();
            object.properties().forEach(entry -> names.add(entry.getKey()));
            for (String name : names) stripRequestPath(object.get(name));
            object.remove("requestPath");
        } else if (node.isArray()) {
            for (JsonNode child : node) stripRequestPath(child);
        }
    }

    private String connect(Platform platform, int port) {
        Map<String, Object> source = new LinkedHashMap<>(ProofIsolationTest.source("127.0.0.1"));
        source.put("port", port);
        source.put("username", "lingye");
        source.put("password", "fixture-password");
        platform.testConnection(mapper.valueToTree(source));
        return (String) platform.createSource(mapper.valueToTree(source)).get("id");
    }

    private Map<String, Object> endpoint(String name, String sourceId, String requestPath) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("path", "/" + name);
        body.put("method", "POST");
        body.put("sql", SQL);
        body.put("datasourceId", sourceId);
        body.put("params", List.of(param(requestPath)));
        body.put("maxReturnRows", 10);
        body.put("maxAffectedRows", 1);
        return body;
    }

    private Map<String, Object> getEndpoint() {
        Map<String, Object> body = endpoint("lookup", null, "data.state");
        body.put("method", "GET");
        body.put("sql", "SELECT :state AS state");
        return body;
    }

    private static Map<String, Object> param(String requestPath) {
        Map<String, Object> param = new LinkedHashMap<>();
        param.put("sourceKey", "imported");
        param.put("name", "state");
        param.put("type", "string");
        param.put("required", true);
        if (requestPath != null) param.put("requestPath", requestPath);
        return param;
    }

    @SuppressWarnings("unchecked")
    private static List<Platform.Param> params(Map<String, Object> endpoint) {
        return (List<Platform.Param>) endpoint.get("params");
    }
}
