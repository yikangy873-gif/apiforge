package com.lingye.server.contract;

import com.lingye.server.support.TestServer;
import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.sql.SqlSession;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

/** Response capture observes the final published result, without changing the caller's body. */
class CallLogResponseTest {
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicReference<SqlSession.QueryResult> result = new AtomicReference<>(
            new SqlSession.QueryResult(List.of("n"), List.of(List.of(1)), -1, true));
    private final AtomicReference<RuntimeException> executeFailure = new AtomicReference<>();
    @TempDir Path dir;

    @Test void finalNestedObjectIsStoredAndSurvivesRestart() throws Exception {
        String requestId = "nested-response";
        JsonNode expected = json.readTree("""
                {"data":{"info":[{"id":1,"labels":["first",null]}]},"empty":null,"ok":true}
                """);
        try (Platform platform = open()) {
            Endpoint endpoint = publish(platform, "nested", """
                    return [data:[info:rows.collect { [id:it.n,labels:['first',null]] }],empty:null,ok:true]
                    """);
            Platform.InvocationResponse response = invoke(platform, endpoint, "{}", requestId);
            assertEquals(200, response.status());
            assertEquals(expected, json.valueToTree(response.body()));
            assertEquals(expected, row(platform, requestId).get("responseBody"));
            assertEquals(expected, diskRow(requestId).get("responseBody"));
        }
        try (Platform restarted = open()) {
            JsonNode row = row(restarted, requestId);
            assertEquals(expected, row.get("responseBody"));
            assertTrue(row.path("durable").asBoolean());
        }
    }

    @Test void finalRootArrayKeepsItsShapeAndNestedValues() throws Exception {
        String requestId = "array-response";
        JsonNode expected = json.readTree("""
                [{"id":1,"detail":{"enabled":false,"values":[1,null,"kept"]}}]
                """);
        try (Platform platform = open()) {
            Endpoint endpoint = publish(platform, "array", """
                    return rows.collect { [id:it.n,detail:[enabled:false,values:[it.n,null,'kept']]] }
                    """);
            Platform.InvocationResponse response = invoke(platform, endpoint, "{}", requestId);
            assertEquals(expected, json.valueToTree(response.body()));
            assertEquals(expected, row(platform, requestId).get("responseBody"));
            assertEquals(expected, diskRow(requestId).get("responseBody"));
        }
        try (Platform restarted = open()) {
            assertEquals(expected, row(restarted, requestId).get("responseBody"));
        }
    }

    @Test void explicitNullResponseRemainsPresentUnlikeLegacyMissingResponse() throws Exception {
        Files.writeString(dir.resolve("open-calls.json"), json.writeValueAsString(List.of(legacy("legacy-missing"))));
        result.set(new SqlSession.QueryResult(List.of("n"), List.of(), -1, true));
        try (Platform platform = open()) {
            Endpoint endpoint = publish(platform, "nullable", "return rows.singleOrNull()");
            Platform.InvocationResponse response = invoke(platform, endpoint, "{}", "null-response");
            assertEquals(200, response.status());
            assertNull(response.body(), "the published script really returned null");
            JsonNode captured = row(platform, "null-response");
            JsonNode stored = diskRow("null-response");
            assertAll(
                    () -> assertTrue(captured.has("responseBody"), "captured null must differ from a historical missing field"),
                    () -> assertTrue(captured.path("responseBody").isNull()),
                    () -> assertTrue(stored.has("responseBody"), "the journal must retain an explicit responseBody:null"),
                    () -> assertTrue(stored.path("responseBody").isNull()),
                    () -> assertFalse(row(platform, "legacy-missing").has("responseBody")));
        }
        try (Platform restarted = open()) {
            assertTrue(row(restarted, "null-response").has("responseBody"));
            assertTrue(row(restarted, "null-response").path("responseBody").isNull());
            assertFalse(row(restarted, "legacy-missing").has("responseBody"));
        }
    }

    @Test void failureCaptureMatchesTheActualHttpStatusAndBody() throws Exception {
        try (Platform platform = open(); TestServer server = new TestServer(platform); HttpClient http = HttpClient.newHttpClient()) {
            Endpoint endpoint = publish(platform, "errors", "return rows.singleOrNull()",
                    List.of(Map.of("sourceKey", "q", "name", "q", "type", "string", "required", true)));
            int port = server.start(0);
            assertHttpFailure(http, port, platform, endpoint, "{", "invalid-json");
            assertHttpFailure(http, port, platform, endpoint, "{}", "missing-parameter");
            executeFailure.set(new IllegalStateException("isolated SQL execution failed"));
            assertHttpFailure(http, port, platform, endpoint, "{\"q\":\"ok\"}", "execution-failure");
        }
        try (Platform restarted = open()) {
            for (String requestId : List.of("invalid-json", "missing-parameter", "execution-failure")) {
                JsonNode row = row(restarted, requestId);
                assertEquals(diskRow(requestId).get("responseBody"), row.get("responseBody"));
                assertEquals("failed", row.path("outcome").asString());
                assertTrue(row.path("responseBody").isObject());
            }
        }
    }

    @Test void actualHttpNullResponseMatchesTheCapturedNull() throws Exception {
        result.set(new SqlSession.QueryResult(List.of("n"), List.of(), -1, true));
        try (Platform platform = open(); TestServer server = new TestServer(platform); HttpClient http = HttpClient.newHttpClient()) {
            Endpoint endpoint = publish(platform, "http-null", "return rows.singleOrNull()");
            int port = server.start(0);
            HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + endpoint.path()))
                    .timeout(Duration.ofSeconds(5)).header("Content-Type", "application/json").header("X-Request-Id", "http-null")
                    .POST(HttpRequest.BodyPublishers.ofString("{}")).build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            assertEquals("null", response.body(), "a published null must remain JSON null on the wire");
            assertTrue(row(platform, "http-null").has("responseBody"));
            assertEquals(json.readTree(response.body()), row(platform, "http-null").get("responseBody"));
            assertEquals(json.readTree(response.body()), diskRow("http-null").get("responseBody"));
        }
    }

    @Test void responseSecretsAreMaskedRecursivelyWithoutChangingTheReturnedObject() throws Exception {
        JsonNode original = json.readTree("""
                {"Password":"root-password","data":{"pwd":"nested-pwd","items":[{"apiToken":"array-token","detail":{"clientSecret":"deep-secret","name":"ada"}}]},"plain":"kept"}
                """);
        JsonNode masked = json.readTree("""
                {"Password":"***","data":{"pwd":"***","items":[{"apiToken":"***","detail":{"clientSecret":"***","name":"ada"}}]},"plain":"kept"}
                """);
        try (Platform platform = open()) {
            Endpoint endpoint = publish(platform, "secrets", """
                    return [Password:'root-password',data:[pwd:'nested-pwd',items:[[apiToken:'array-token',detail:[clientSecret:'deep-secret',name:'ada']]]],plain:'kept']
                    """);
            Platform.InvocationResponse response = invoke(platform, endpoint, "{}", "masked-response");
            assertEquals(200, response.status());
            assertEquals(original, json.valueToTree(response.body()), "capture must not redact the caller's object");
            assertEquals(masked, row(platform, "masked-response").get("responseBody"));
            assertEquals(masked, diskRow("masked-response").get("responseBody"));
            assertEquals(original, json.valueToTree(response.body()), "reading logs must not mutate the caller's object");
            assertSecretsAbsent(Files.readString(dir.resolve("open-calls.jsonl")), original);
        }
        try (Platform restarted = open()) {
            assertEquals(masked, row(restarted, "masked-response").get("responseBody"));
        }
    }

    @Test void templateResponseSecretsAreMaskedBeforeWritingTheJournal() throws Exception {
        try (Platform platform = open()) {
            String app = app(platform);
            ObjectNode body = endpoint(source(platform), "template", "", List.of());
            body.put("responseTemplate", """
                    {"data":{{payload}},"profile":{"Password":"template-password","batch":[{"apiToken":"template-token","name":"ada"}]}}
                    """);
            Endpoint endpoint = publish(platform, app, body);
            Platform.InvocationResponse response = invoke(platform, endpoint, "{}", "template-response");
            JsonNode caller = json.valueToTree(response.body());
            JsonNode expected = json.readTree("""
                    {"data":{"rows":[{"n":1}]},"profile":{"Password":"***","batch":[{"apiToken":"***","name":"ada"}]}}
                    """);
            assertEquals(200, response.status());
            assertEquals("template-password", caller.path("profile").path("Password").asString());
            assertEquals(expected, row(platform, "template-response").get("responseBody"));
            assertEquals(expected, diskRow("template-response").get("responseBody"), "JSON tree responses must be redacted on disk too");
            assertEquals("template-token", json.valueToTree(response.body()).path("profile").path("batch").get(0).path("apiToken").asString());
            String raw = Files.readString(dir.resolve("open-calls.jsonl"));
            assertFalse(raw.contains("template-password"));
            assertFalse(raw.contains("template-token"));
        }
    }

    @Test void legacyResponseIsMaskedOnReadWithoutRewritingOrSharingItsNestedObjects() throws Exception {
        Map<String, Object> legacy = legacy("legacy-response");
        legacy.put("responseBody", Map.of("profile", Map.of("Password", "legacy-password", "name", "ada"),
                "items", List.of(Map.of("apiToken", "legacy-token", "enabled", true))));
        Path file = dir.resolve("open-calls.json");
        Files.writeString(file, json.writeValueAsString(List.of(legacy)));
        byte[] before = Files.readAllBytes(file);
        JsonNode expected = json.readTree("""
                {"profile":{"Password":"***","name":"ada"},"items":[{"apiToken":"***","enabled":true}]}
                """);
        try (Platform platform = open()) {
            assertEquals(expected, row(platform, "legacy-response").get("responseBody"));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> items = (List<Map<String, Object>>) platform.listCallLogs("", "", "", "50", "0").get("items");
            @SuppressWarnings("unchecked")
            Map<String, Object> body = (Map<String, Object>) items.getFirst().get("responseBody");
            @SuppressWarnings("unchecked")
            Map<String, Object> profile = (Map<String, Object>) body.get("profile");
            profile.put("name", "changed-by-reader");
            assertEquals(expected, row(platform, "legacy-response").get("responseBody"));
            assertArrayEquals(before, Files.readAllBytes(file));
        }
    }

    private void assertHttpFailure(HttpClient http, int port, Platform platform, Endpoint endpoint, String body, String requestId) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + endpoint.path()))
                .timeout(Duration.ofSeconds(5)).header("Content-Type", "application/json").header("X-Request-Id", requestId)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertTrue(response.statusCode() >= 400, response.body());
        JsonNode captured = row(platform, requestId);
        assertEquals(response.statusCode(), captured.path("httpStatus").asInt());
        assertEquals(json.readTree(response.body()), captured.get("responseBody"));
        assertEquals(captured.get("responseBody"), diskRow(requestId).get("responseBody"));
    }

    private void assertSecretsAbsent(String raw, JsonNode original) {
        for (String secret : List.of("root-password", "nested-pwd", "array-token", "deep-secret")) {
            assertTrue(original.toString().contains(secret));
            assertFalse(raw.contains(secret), "journal contains " + secret);
        }
    }

    private Platform.InvocationResponse invoke(Platform platform, Endpoint endpoint, String body, String requestId) {
        return platform.openHttp("POST", endpoint.path(), body, null, Map.of(), "127.0.0.1", requestId);
    }

    private JsonNode row(Platform platform, String requestId) {
        JsonNode rows = json.valueToTree(platform.listCallLogs("", "", "", "50", "0").get("items"));
        for (JsonNode row : rows) if (requestId.equals(row.path("requestId").asString())) return row;
        throw new AssertionError("No call log for " + requestId + ": " + rows);
    }

    private JsonNode diskRow(String requestId) throws Exception {
        for (String line : Files.readAllLines(dir.resolve("open-calls.jsonl"))) {
            JsonNode record = json.readTree(line).path("record");
            if (requestId.equals(record.path("requestId").asString())) return record;
        }
        throw new AssertionError("No journal record for " + requestId);
    }

    private Endpoint publish(Platform platform, String name, String script) {
        return publish(platform, name, script, List.of());
    }

    private Endpoint publish(Platform platform, String name, String script, List<Map<String, Object>> params) {
        String app = app(platform);
        return publish(platform, app, endpoint(source(platform), name, script, params));
    }

    private Endpoint publish(Platform platform, String app, ObjectNode body) {
        String id = (String) platform.createEndpoint(app, body).get("id");
        ObjectNode request = json.createObjectNode();
        request.putObject("payload").put("q", "ok");
        assertEquals("passed", platform.testEndpoint(app, id, request).get("outcome"));
        assertEquals(true, platform.publish(app, id).get("ok"));
        return new Endpoint(String.valueOf(platform.getEndpoint(app, id).get("requestPath")));
    }

    private ObjectNode endpoint(String source, String name, String script, List<Map<String, Object>> params) {
        ObjectNode body = json.createObjectNode().put("name", name).put("path", "/" + name).put("method", "POST")
                .put("datasourceId", source).put("sql", params.isEmpty() ? "SELECT 1 AS n" : "SELECT :q AS n")
                .put("responseEncoding", "structured").put("responseScript", script);
        body.set("params", json.valueToTree(params));
        return body;
    }

    private String app(Platform platform) {
        return (String) platform.createApp(json.valueToTree(Map.of("name", "responses", "code", "responses"))).get("id");
    }

    private String source(Platform platform) {
        JsonNode source = json.valueToTree(Map.of("name", "isolated-fixture", "host", "127.0.0.1", "database", "fixture",
                "schema", "public", "username", "fixture", "password", "fixture-password"));
        assertEquals(true, platform.testConnection(source).get("ok"));
        return (String) platform.createSource(source).get("id");
    }

    private Platform open() {
        return new Platform(dir, request -> ConnectionTester.Probe.ok("16", 16, true),
                new VersionRegistry(dir.resolve("versions.json")), (source, secrets, timeout) -> new SqlSession() {
                    public void begin(int seconds) {}
                    public QueryResult execute(String sql, List<Object> params, int seconds, int maxRows) {
                        RuntimeException failure = executeFailure.get();
                        if (failure != null) throw failure;
                        return result.get();
                    }
                    public void commit() {}
                    public boolean rollback() { return true; }
                    public void close() {}
                });
    }

    private Map<String, Object> legacy(String requestId) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", "old-call");
        row.put("at", "2026-01-01T00:00:00+08:00");
        row.put("appId", "old-app");
        row.put("endpointId", "old-endpoint");
        row.put("revisionId", "old-revision");
        row.put("requestId", requestId);
        row.put("outcome", "success");
        row.put("test", false);
        return row;
    }

    private record Endpoint(String path) {}
}
