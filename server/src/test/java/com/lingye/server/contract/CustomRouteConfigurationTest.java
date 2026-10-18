package com.lingye.server.contract;

import com.lingye.server.RuleException;
import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.sql.SqlSession;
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

/** 路径模式与成功状态属于版本配置；缺省兼容旧指纹，204/205 不可配置。 */
class CustomRouteConfigurationTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void defaultsCustomRoundTripAndAcceptedStatuses(@TempDir Path dir) throws Exception {
        try (Platform platform = platform(dir)) {
            String app = app(platform, "staff_query");
            String source = source(platform);
            Map<String, Object> created = platform.createEndpoint(app, body(source, "plain", "/qryStaff", null));
            assertEquals("prefixed", created.get("pathMode"));
            assertEquals(200, status(created));
            assertEquals("/api/open/staff_query/qryStaff", created.get("requestPath"));
            assertEquals("prefixed", platform.listEndpoints(app).get(0).get("pathMode"));
            assertEquals(200, status(platform.listEndpoints(app).get(0)));

            Map<String, Object> custom = platform.createEndpoint(app, body(source, "staff", "/staff/query", 201));
            assertEquals("custom", custom.get("pathMode"));
            assertEquals(201, status(custom));
            assertEquals("/staff/query", custom.get("requestPath"));
            assertNull(custom.get("callUrl"));
            try (Platform reopened = platform(dir)) {
                Map<String, Object> loaded = reopened.getEndpoint(app, (String) custom.get("id"));
                assertEquals("custom", loaded.get("pathMode"));
                assertEquals(201, status(loaded));
                assertEquals("/staff/query", loaded.get("requestPath"));
                assertEquals("/staff/query", loaded.get("path"));
            }
            for (int code : List.of(200, 201, 202, 207, 226, 299)) {
                Map<String, Object> saved = platform.createEndpoint(app, body(source, "s" + code, "/status/" + code, code));
                assertEquals(code, status(saved), "status " + code);
                assertEquals("custom", saved.get("pathMode"));
            }
            Map<String, Object> nested = platform.createEndpoint(app, body(source, "nested", "/api/open/another/path", 202));
            assertEquals("/api/open/another/path", nested.get("requestPath"));
            Map<String, Object> extra = platform.createEndpoint(app, body(source, "extra", "/apps-extra/query", 207));
            assertEquals("/apps-extra/query", extra.get("requestPath"));
            Map<String, Object> dotted = platform.createEndpoint(app, body(source, "dotted", "/partner/v1/orders", 226));
            assertEquals("/partner/v1/orders", dotted.get("requestPath"));
        }
    }

    @Test
    void rejectsModeStatusAndReservedOrIllegalPaths(@TempDir Path dir) {
        try (Platform platform = platform(dir)) {
            String app = app(platform, "paths");
            String source = source(platform);
            for (Object value : java.util.Arrays.asList(204, 205, 199, 300, 200.5, "201", null, true)) {
                ObjectNode input = body(source, "bad", "/staff/query", null);
                if (value == null) input.putNull("successHttpStatus");
                else input.set("successHttpStatus", json.valueToTree(value));
                RuleException error = assertThrows(RuleException.class, () -> platform.createEndpoint(app, input), String.valueOf(value));
                assertEquals("successHttpStatus", error.field, String.valueOf(value));
                assertEquals(400, error.status);
            }
            RuleException mode = assertThrows(RuleException.class, () -> platform.createEndpoint(app, body(source, "mode", "/staff/query", 200).put("pathMode", "root")));
            assertEquals("pathMode", mode.field);
            RuleException missingMode = assertThrows(RuleException.class, () -> {
                ObjectNode input = body(source, "mode2", "/staff/query", 200);
                input.putNull("pathMode");
                platform.createEndpoint(app, input);
            });
            assertEquals("pathMode", missingMode.field);
            for (String path : List.of("/sql-specification", "/model-services", "/models", "/admin/v1/session", "/api/apps", "/api/apps/extra", "/api/datasources", "/api/sql/analyze", "/api/admin/infra/info",
                    "/error", "/error/x", "/actuator", "/actuator/health", "/apps", "/apps/demo", "/datasources", "/assets/app.js",
                    "/src/main.ts", "/node_modules/vue", "/@vite/client", "/@id/x", "/@fs/tmp", "/@react-refresh", "/__vite/ping",
                    "/__open-in-editor", "/index.html", "/favicon.ico", "/", "/api", "/api/open", "/staff/query/", "/a//b",
                    "/a/../b", "/./a", "/a/%2e", "/a b", "staff/query", "http://127.0.0.1/a", "/a?x=1", "/a#b", "/a\\b",
                    "/a/{id}", "/a/*/b", "")) {
                ObjectNode input = body(source, "p", path, 201);
                input.put("pathMode", "custom");
                RuleException error = assertThrows(RuleException.class, () -> platform.createEndpoint(app, input), path);
                assertEquals("path", error.field, path);
            }
            String id = (String) platform.createEndpoint(app, body(source, "keep", "/staff/query", 201)).get("id");
            RuleException tested = assertThrows(RuleException.class, () -> platform.testEndpoint(app, id, json.valueToTree(Map.of("successHttpStatus", 204))));
            assertEquals("successHttpStatus", tested.field);
            assertEquals(201, status(platform.getEndpoint(app, id)));
            RuleException updated = assertThrows(RuleException.class, () -> platform.updateEndpoint(app, id, body(source, "keep", "/staff/query", 205).put("rowVersion", ((Number)platform.getEndpoint(app,id).get("rowVersion")).longValue())));
            assertEquals("successHttpStatus", updated.field);
            assertEquals(201, status(platform.getEndpoint(app, id)));
        }
    }

    @Test
    void routeChangeBumpsRevisionWhileExplicitDefaultsDoNot(@TempDir Path dir) throws Exception {
        try (Platform platform = platform(dir)) {
            String app = app(platform, "rev");
            String source = source(platform);
            Map<String, Object> created = platform.createEndpoint(app, body(source, "item", "/item", null));
            String id = (String) created.get("id");
            assertNull(created.get("revisionNumber"));
            Map<String, Object> tested = platform.testEndpoint(app, id, json.createObjectNode());
            assertEquals("passed", tested.get("outcome"));
            assertEquals(200, json.valueToTree(tested).path("responsePreview").path("status").asInt());
            assertEquals(created.get("revisionId"), tested.get("testedRevisionId"));

            ObjectNode same = body(source, "item", "/item", 200);
            same.put("pathMode", "prefixed");
            same.put("rowVersion", ((Number) created.get("rowVersion")).longValue());
            Map<String, Object> unchanged = platform.updateEndpoint(app, id, same);
            assertEquals(created.get("revisionId"), unchanged.get("revisionId"));
            assertNull(unchanged.get("revisionNumber"));
            assertEquals(created.get("revisionId"), unchanged.get("testedRevisionId"));
            assertEquals("passed", unchanged.get("testStatus"));

            ObjectNode status = body(source, "item", "/item", 201);
            status.put("rowVersion", ((Number) unchanged.get("rowVersion")).longValue());
            Map<String, Object> changed = platform.updateEndpoint(app, id, status);
            assertNotEquals(created.get("revisionId"), changed.get("revisionId"));
            assertNull(changed.get("revisionNumber"));
            assertNull(changed.get("testedRevisionId"));
            assertEquals("untested", changed.get("testStatus"));
            assertEquals(201, status(changed));

            ObjectNode mode = body(source, "item", "/rev/item", 201);
            mode.put("rowVersion", ((Number) changed.get("rowVersion")).longValue());
            Map<String, Object> custom = platform.updateEndpoint(app, id, mode);
            assertNotEquals(changed.get("revisionId"), custom.get("revisionId"));
            assertNull(custom.get("revisionNumber"));
            assertNull(custom.get("testedRevisionId"));
            assertEquals("/rev/item", custom.get("requestPath"));
            assertEquals(false, platform.publish(app, id, json.valueToTree(Map.of("expectedRevisionId", custom.get("revisionId")))).get("ok"));
        }
    }

    @Test
    void legacyProofSurvivesMissingRouteFieldsAndHistoryRestoresThem(@TempDir Path dir) throws Exception {
        String app;
        String id;
        String revision;
        String publishedStamp;
        try (Platform platform = platform(dir)) {
            app = app(platform, "legacy");
            String source = source(platform);
            Map<String, Object> created = platform.createEndpoint(app, body(source, "item", "/item", null));
            id = (String) created.get("id");
            assertEquals("passed", platform.testEndpoint(app, id, json.createObjectNode()).get("outcome"));
            Map<String, Object> receipt = platform.publish(app, id, json.valueToTree(Map.of("expectedRevisionId", created.get("revisionId"))));
            assertEquals(true, receipt.get("ok"));
            assertEquals("POST http://127.0.0.1:18080/api/open/legacy/item", receipt.get("callUrl"));
            revision = (String) created.get("revisionId");
            JsonNode stored = json.readTree(Files.readString(dir.resolve("contract-catalog.json")));
            publishedStamp = stored.path("endpoints").get(0).path("publishedStamp").asString();
            assertFalse(publishedStamp.isBlank());
            stripRouteFields(stored);
            Files.writeString(dir.resolve("contract-catalog.json"), json.writeValueAsString(stored));
        }
        try (Platform loaded = platform(dir)) {
            Map<String, Object> detail = loaded.getEndpoint(app, id);
            assertEquals(revision, detail.get("revisionId"));
            assertEquals(revision, detail.get("testedRevisionId"));
            assertEquals(revision, detail.get("publishedRevisionId"));
            assertEquals(1L, number(detail));
            assertEquals("prefixed", detail.get("pathMode"));
            assertEquals(200, status(detail));
            assertEquals("/api/open/legacy/item", detail.get("requestPath"));
            assertEquals(false, detail.get("draftDiffersFromPublished"));
            JsonNode contract = json.valueToTree(detail.get("publishedContract"));
            assertEquals("prefixed", contract.path("pathMode").asString());
            assertEquals(200, contract.path("successHttpStatus").asInt());
            assertEquals("/api/open/legacy/item", contract.path("requestPath").asString());
            assertEquals("/item", contract.path("path").asString());
            ObjectNode same = body(sourceId(detail), "item", "/item", 200);
            same.put("pathMode", "prefixed");
            same.put("rowVersion", ((Number) detail.get("rowVersion")).longValue());
            Map<String, Object> kept = loaded.updateEndpoint(app, id, same);
            assertEquals(revision, kept.get("revisionId"));
            assertEquals(revision, kept.get("testedRevisionId"));
            assertEquals(publishedStamp, json.readTree(Files.readString(dir.resolve("contract-catalog.json"))).path("endpoints").get(0).path("publishedStamp").asString());
            assertEquals(1, json.valueToTree(loaded.openInvoke("POST", "legacy/item", json.createObjectNode())).path("rows").get(0).path("n").asInt());

            ObjectNode custom = body(sourceId(detail), "item", "/legacy/item", 299);
            custom.put("rowVersion", ((Number) kept.get("rowVersion")).longValue());
            Map<String, Object> drafted = loaded.updateEndpoint(app, id, custom);
            assertNotEquals(revision, drafted.get("revisionId"));
            assertEquals("/api/open/legacy/item", json.valueToTree(drafted.get("publishedContract")).path("requestPath").asString());
            assertEquals(200, json.valueToTree(drafted.get("publishedContract")).path("successHttpStatus").asInt());
            assertEquals(1, json.valueToTree(loaded.openInvoke("POST", "legacy/item", json.createObjectNode())).path("rows").get(0).path("n").asInt());
            Map<String, Object> restored = loaded.rollback(app, id, json.valueToTree(Map.of("revisionId", revision, "rowVersion", drafted.get("rowVersion"))));
            assertEquals("prefixed", restored.get("pathMode"));
            assertEquals(200, status(restored));
            assertEquals("/api/open/legacy/item", restored.get("requestPath"));
            assertNull(restored.get("testedRevisionId"));
            assertNotEquals(revision, restored.get("revisionId"));
            JsonNode history = json.valueToTree(loaded.listRevisions(app, id));
            JsonNode original = null;
            for (JsonNode row : history) if (revision.equals(row.path("revisionId").asString())) original = row;
            assertNotNull(original);
            assertEquals("prefixed", original.path("pathMode").asString());
            assertEquals(200, original.path("successHttpStatus").asInt());
            assertEquals("/item", original.path("path").asString());
        }
    }

    @Test
    void workflowRouteChangeClearsProofAndDefaultStampStillPublishes(@TempDir Path dir) {
        try (Platform platform = platform(dir)) {
            String app = app(platform, "flow");
            String source = source(platform);
            ObjectNode input = body(source, "flow", "/flow", null);
            input.put("mode", "workflow");
            input.set("workflow", json.valueToTree(Map.of("steps", List.of(Map.of("name", "query", "sql", "SELECT 1 AS n", "output", "one")))));
            input.set("responseMapping", json.valueToTree(Map.of("n", Map.of("ref", "/steps/query/data/n"))));
            Map<String, Object> created = platform.createEndpoint(app, input);
            String id = (String) created.get("id");
            assertEquals("passed", platform.testEndpoint(app, id, json.createObjectNode()).get("outcome"));
            assertEquals(true, platform.publish(app, id, json.valueToTree(Map.of("expectedRevisionId", created.get("revisionId")))).get("ok"));
            input.put("successHttpStatus", 202);
            input.put("rowVersion", ((Number) platform.getEndpoint(app, id).get("rowVersion")).longValue());
            Map<String, Object> changed = platform.updateEndpoint(app, id, input);
            assertNotEquals(created.get("revisionId"), changed.get("revisionId"));
            assertNull(changed.get("testedRevisionId"));
            assertEquals(202, status(changed));
            assertEquals(200, json.valueToTree(changed.get("publishedContract")).path("successHttpStatus").asInt());
            Map<String, Object> preview = platform.testEndpoint(app, id, json.createObjectNode());
            assertEquals("passed", preview.get("outcome"));
            assertEquals(202, json.valueToTree(preview).path("responsePreview").path("status").asInt());
            assertFalse(json.valueToTree(preview).path("responsePreview").path("body").isNull());
            assertEquals(true, platform.publish(app, id, json.valueToTree(Map.of("expectedRevisionId", changed.get("revisionId")))).get("ok"));
        }
    }

    private static int status(Map<String, Object> view) {
        return ((Number) view.get("successHttpStatus")).intValue();
    }

    private static long number(Map<String, Object> view) {
        return ((Number) view.get("revisionNumber")).longValue();
    }

    private static String sourceId(Map<String, Object> view) {
        return (String) view.get("datasourceId");
    }

    private ObjectNode body(String source, String name, String path, Integer status) {
        ObjectNode node = json.createObjectNode();
        node.put("name", name);
        node.put("path", path);
        node.put("method", "POST");
        node.put("datasourceId", source);
        node.put("sql", "SELECT 1 AS n");
        node.putArray("params");
        if (path.startsWith("/staff") || path.startsWith("/status") || path.startsWith("/api/open/another")
                || path.startsWith("/apps-extra") || path.startsWith("/partner") || path.startsWith("/rev") || path.startsWith("/legacy")) {
            node.put("pathMode", "custom");
        }
        if (status != null) node.put("successHttpStatus", status);
        return node;
    }

    private void stripRouteFields(JsonNode node) {
        if (node instanceof ObjectNode object) {
            object.remove("pathMode");
            object.remove("successHttpStatus");
            object.remove("requestPath");
            object.properties().forEach(entry -> stripRouteFields(entry.getValue()));
        } else if (node.isArray()) {
            node.forEach(this::stripRouteFields);
        }
    }

    private String app(Platform platform, String code) {
        return (String) platform.createApp(json.valueToTree(Map.of("name", code, "code", code))).get("id");
    }

    private String source(Platform platform) {
        Map<String, Object> source = new LinkedHashMap<>(ProofIsolationTest.source("fixture"));
        platform.testConnection(json.valueToTree(source));
        return (String) platform.createSource(json.valueToTree(source)).get("id");
    }

    private Platform platform(Path dir) {
        return new Platform(dir, request -> ConnectionTester.Probe.ok("16", 16, true), new VersionRegistry(dir.resolve("versions.json")),
                (source, secrets, timeout) -> new SqlSession() {
                    public void begin(int timeout) {}
                    public QueryResult execute(String sql, List<Object> params, int timeout, int maxRows) {
                        return new QueryResult(List.of("n"), List.of(List.of(1)), -1, true);
                    }
                    public void commit() {}
                    public boolean rollback() { return true; }
                    public void close() {}
                });
    }
}
