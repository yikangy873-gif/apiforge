package com.lingye.server.contract;

import com.lingye.server.RuleException;
import com.lingye.server.datasource.PgConnectionTester;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.support.IsolatedPostgres;
import com.lingye.server.support.ResultBudgetProperties;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

/** Reads can fit while JSON escaping, shells, transforms or mappings exceed the final response budget. */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class ResponseSerializationBudgetPostgresTest {
    @TempDir static Path directory;
    static IsolatedPostgres pg;
    private static final ObjectMapper JSON = new ObjectMapper();

    @BeforeAll static void start() throws Exception {
        pg = new IsolatedPostgres(directory);
        try (var connection = pg.connection(); var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE response_budget_markers(id text PRIMARY KEY)");
        }
    }

    @AfterAll static void stop() throws Exception { if (pg != null) pg.close(); }

    @Test void finalResponseLimitRejectsBeforeFormalCommitAndTestProofRemainsExplicit() throws Exception {
        try (var settings = new ResultBudgetProperties().set("maxResponseBytes", 1024); var fixture = new Fixture()) {
            String endpoint = fixture.publish(fixture.endpoint("repeat('x', :size::integer)"));
            String marker = marker();
            var error = assertThrows(RuleException.class, () -> fixture.invoke(2000, marker));
            assertEquals(400, error.status, "A rejected response budget is a client execution limit");
            assertEquals("maxResponseBytes", error.limit);
            assertNotEquals("未知", error.outcome);
            assertTrue(error.getMessage().contains("响应"), error.getMessage());
            absent(marker);
            assertEquals(true, fixture.platform.getEndpoint(fixture.app, endpoint).get("testCurrent"));
            var healthy = fixture.invoke(10, marker());
            assertEquals("x".repeat(10), healthy.path("rows").get(0).path("payload").asString());
        }
    }

    @Test void readingLimitIsReportedWithoutLosingItsPreviewReason() throws Exception {
        try (var settings = new ResultBudgetProperties().set("maxFieldBytes", 1024); var fixture = new Fixture()) {
            String id = fixture.publish(fixture.endpoint("repeat('x', :size::integer)"));
            String marker = marker();
            var error = assertThrows(RuleException.class, () -> fixture.invoke(2000, marker));
            assertEquals(400, error.status);
            assertEquals("maxFieldBytes", error.limit);
            absent(marker);
            var preview = JSON.valueToTree(fixture.platform.testEndpoint(fixture.app, id,
                    JSON.valueToTree(Map.of("payload", Map.of("size", 2000, "marker", marker())))));
            assertEquals("failed", preview.path("outcome").asString());
            assertEquals("maxFieldBytes", preview.path("limitExceeded").asString());
            assertTrue(preview.path("rolledBack").asBoolean());
            assertTrue(preview.path("message").asString().contains("单字段"), preview.toString());
        }
    }

    @Test void escapedJsonAndTemplateOverheadCountTowardsFinalBytes() throws Exception {
        try (var settings = new ResultBudgetProperties().set("maxResponseBytes", 1024); var fixture = new Fixture()) {
            var endpoint = fixture.endpoint("repeat(chr(34), :size::integer)");
            endpoint.put("responseTemplate", "{\"code\":\"fixed\",\"message\":\"fixed\",\"data\":{{data}}}");
            endpoint.put("successCode", "OK");
            fixture.publish(endpoint);
            String marker = marker();
            assertThrows(RuleException.class, () -> fixture.invoke(700, marker),
                    "700个引号输入小于预算，转义后的完整响应超过1024字节");
            absent(marker);
            var healthy = fixture.invoke(4, marker());
            assertEquals("OK", healthy.path("code").asString());
            assertEquals("\"\"\"\"", healthy.path("data").path("rows").get(0).path("payload").asString());
        }
    }

    @Test void groovyKeepsItsNormalShapeAndExpandedResultStillRollsBackOnResponseBudget() throws Exception {
        try (var settings = new ResultBudgetProperties().set("maxResponseBytes", 1024); var fixture = new Fixture()) {
            var endpoint = fixture.endpoint("repeat('x', :size::integer)");
            endpoint.put("responseScript", "return [ok:true,a:rows,b:rows,c:rows,d:rows]");
            fixture.publish(endpoint);
            String marker = marker();
            assertThrows(RuleException.class, () -> fixture.invoke(400, marker));
            absent(marker);
            var healthy = fixture.invoke(3, marker());
            assertTrue(healthy.path("ok").asBoolean());
            assertEquals("xxx", healthy.path("a").get(0).path("payload").asString());
            assertEquals(healthy.path("a"), healthy.path("d"));
            assertFalse(healthy.has("rows"), "Groovy返回完整响应的合同不变");
        }
    }

    @Test void workflowRepeatedReferencesAreBudgetedBeforeCommitAndKeepDependencies() throws Exception {
        try (var settings = new ResultBudgetProperties().set("maxResponseBytes", 1024); var fixture = new Fixture()) {
            var endpoint = fixture.endpoint("repeat('x', :size::integer)");
            endpoint.put("mode", "workflow");
            endpoint.set("workflow", JSON.valueToTree(Map.of("steps", List.of(
                    Map.of("name", "write", "sql", "INSERT INTO response_budget_markers(id) VALUES (:marker)",
                            "params", List.of(parameter("marker", "string")), "output", "none"),
                    Map.of("name", "lookup", "sql", "SELECT repeat('x', :size::integer) AS payload",
                            "params", List.of(parameter("size", "integer")), "output", "one"),
                    Map.of("name", "copy", "sql", "SELECT :copy AS copied", "output", "one",
                            "params", List.of(parameter("copy", "string")),
                            "bindings", Map.of("copy", Map.of("ref", "/steps/lookup/data/payload")))))));
            var mapping = JSON.createObjectNode();
            for (int index = 0; index < 8; index++) mapping.set("copy" + index,
                    JSON.valueToTree(Map.of("ref", "/steps/copy/data/copied")));
            endpoint.set("responseMapping", mapping);
            String id = fixture.publish(endpoint);
            String marker = marker();
            assertThrows(RuleException.class, () -> fixture.invoke(200, marker));
            absent(marker);
            var tested = JSON.valueToTree(fixture.platform.testEndpoint(fixture.app, id,
                    JSON.valueToTree(Map.of("payload", Map.of("size", 3, "marker", marker())))));
            assertEquals("passed", tested.path("outcome").asString(), tested.toString());
            assertEquals("xxx", tested.path("workflowSteps").get(1).path("data").path("payload").asString());
            assertEquals("xxx", tested.path("workflowSteps").get(2).path("data").path("copied").asString());
            assertEquals("xxx", fixture.invoke(3, marker()).path("copy7").asString());
        }
    }

    @Test void ordinaryTestPreviewKeepsStepSummariesAndEmptyReturningSelection() throws Exception {
        try (var settings = new ResultBudgetProperties(); var fixture = new Fixture()) {
            var endpoint = fixture.endpoint("repeat('x', :size::integer)");
            endpoint.put("sql", "SELECT 'old' AS previous; UPDATE response_budget_markers SET id = id "
                    + "WHERE id = 'missing' RETURNING id; SELECT :size::integer AS final_value; "
                    + "UPDATE response_budget_markers SET id = id WHERE id = 'missing'");
            String id = fixture.create(endpoint);
            var preview = JSON.valueToTree(fixture.platform.testEndpoint(fixture.app, id,
                    JSON.valueToTree(Map.of("payload", Map.of("size", 7, "marker", marker())))));
            assertEquals("passed", preview.path("outcome").asString(), preview.toString());
            assertEquals(4, preview.path("statements").size());
            assertEquals("previous", preview.path("statements").get(0).path("returnedFields").get(0).asString());
            assertEquals("id", preview.path("statements").get(1).path("returnedFields").get(0).asString());
            assertEquals(3, preview.path("result").path("statementIndex").asInt());
            assertEquals(7, preview.path("result").path("rows").get(0).path("final_value").asInt());
            assertEquals(7, preview.path("responsePreview").path("body").path("rows").get(0).path("final_value").asInt());
        }
    }

    private static Map<String, Object> parameter(String name, String type) {
        return Map.of("sourceKey", name, "name", name, "type", type, "required", true);
    }

    private static String marker() { return "r" + UUID.randomUUID().toString().replace("-", ""); }

    private static void absent(String marker) throws Exception {
        try (var connection = pg.connection(); var statement = connection.prepareStatement(
                "SELECT count(*) FROM response_budget_markers WHERE id = ?")) {
            statement.setString(1, marker);
            try (var rows = statement.executeQuery()) { rows.next(); assertEquals(0, rows.getInt(1)); }
        }
    }

    private static final class Fixture implements AutoCloseable {
        final Platform platform;
        final String app, datasource;
        Fixture() {
            Path catalog = directory.resolve("catalog-" + UUID.randomUUID());
            platform = new Platform(catalog, new PgConnectionTester(), new VersionRegistry(catalog.resolve("versions.json")), null);
            var source = new LinkedHashMap<String, Object>();
            source.put("name", "synthetic"); source.put("dbType", "postgresql"); source.put("host", "127.0.0.1");
            source.put("port", pg.port); source.put("database", "postgres"); source.put("schema", "public");
            source.put("username", "lingye"); source.put("password", "fixture-password");
            platform.testConnection(JSON.valueToTree(source));
            datasource = (String) platform.createSource(JSON.valueToTree(source)).get("id");
            app = (String) platform.createApp(JSON.valueToTree(Map.of("name", "budget", "code", "budget"))).get("id");
        }
        ObjectNode endpoint(String expression) {
            var result = JSON.createObjectNode().put("name", "budget").put("path", "/response")
                    .put("method", "POST").put("datasourceId", datasource).put("responseEncoding", "structured")
                    .put("maxReturnRows", 1000).put("maxAffectedRows", 10)
                    .put("sql", "INSERT INTO response_budget_markers(id) VALUES (:marker); SELECT " + expression + " AS payload");
            result.set("params", JSON.valueToTree(List.of(parameter("marker", "string"), parameter("size", "integer"))));
            return result;
        }
        String create(ObjectNode config) { return (String) platform.createEndpoint(app, config).get("id"); }
        String publish(ObjectNode config) {
            String id = create(config);
            var tested = platform.testEndpoint(app, id, JSON.valueToTree(Map.of("payload", Map.of("size", 1, "marker", marker()))));
            assertEquals("passed", tested.get("outcome"), tested.toString());
            assertEquals(true, platform.publish(app, id).get("ok"));
            return id;
        }
        JsonNode invoke(int size, String marker) {
            return JSON.valueToTree(platform.openInvoke("POST", "budget/response",
                    JSON.valueToTree(Map.of("size", size, "marker", marker))));
        }
        @Override public void close() { platform.close(); }
    }
}
