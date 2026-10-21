package com.lingye.server.contract;

import com.lingye.server.support.TestServer;
import com.lingye.server.support.IsolatedPostgres;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class CrudPgTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newHttpClient();
    private int port;
    private String endpointsPath, sourceId;

    @Test void httpCrudSeparatesTestRollbackFromPublishedCommitsAndRollsBackDeleteLimit(@TempDir Path dir) throws Exception {
        try (var pg = new IsolatedPostgres(dir)) {
            try (var connection = pg.connection(); var statement = connection.createStatement()) {
                statement.execute("CREATE TABLE crud_items(id integer PRIMARY KEY, label text NOT NULL)");
            }
            var server = new TestServer(Platform.open(dir.resolve("app")));
            port = server.start(0);
            try {
                String appId = call("POST", "/api/apps", Map.of("name", "crud", "code", "crud")).path("id").asString();
                endpointsPath = "/api/apps/" + appId + "/endpoints";
                var source = Map.of("name", "crud", "dbType", "postgresql", "host", "127.0.0.1", "port", pg.port,
                        "database", "postgres", "schema", "public", "username", "lingye", "password", "fixture-password");
                assertTrue(call("POST", "/api/datasources/test-connection", source).path("ok").asBoolean());
                var saved = call("POST", "/api/datasources", source);
                assertEquals("connected", saved.path("status").asString());
                sourceId = saved.path("id").asString();

                String insert = create("insert", "POST", "INSERT INTO crud_items(id, label) VALUES (:id, :label) RETURNING id, label", true);
                var original = row(1, "original");
                assertTestRollback(insert, original, List.of(original), 1);
                assertDatabase(pg, List.of());
                publish(insert);
                assertRows(call("POST", "/api/open/crud/insert", original), List.of(original));
                assertDatabase(pg, List.of(original));

                String select = create("select", "GET", "SELECT id, label FROM crud_items WHERE id = :id", false);
                assertTestRollback(select, Map.of("id", 1), List.of(original), -1);
                assertDatabase(pg, List.of(original));
                publish(select);
                assertRows(call("GET", "/api/open/crud/select?id=1", null), List.of(original));
                assertDatabase(pg, List.of(original));

                String update = create("update", "POST", "UPDATE crud_items SET label = :label WHERE id = :id RETURNING id, label", true);
                var updated = row(1, "updated");
                assertTestRollback(update, updated, List.of(updated), 1);
                assertDatabase(pg, List.of(original));
                publish(update);
                assertRows(call("POST", "/api/open/crud/update", updated), List.of(updated));
                assertDatabase(pg, List.of(updated));

                String delete = create("delete", "POST", "DELETE FROM crud_items WHERE id >= :id RETURNING id, label", false);
                assertTestRollback(delete, Map.of("id", 1), List.of(updated), 1);
                assertDatabase(pg, List.of(updated));
                publish(delete);
                assertRows(call("POST", "/api/open/crud/delete", Map.of("id", 1)), List.of(updated));
                assertDatabase(pg, List.of());
                assertRows(call("POST", "/api/open/crud/delete", Map.of("id", 999)), List.of());
                assertDatabase(pg, List.of());

                try (var connection = pg.connection(); var statement = connection.createStatement()) {
                    statement.execute("INSERT INTO crud_items VALUES (2, 'two'), (3, 'three')");
                }
                var remaining = List.of(row(2, "two"), row(3, "three"));
                JsonNode limitTest = call("POST", endpointsPath + "/" + delete + "/test", Map.of("payload", Map.of("id", 2)));
                assertEquals("failed", limitTest.path("outcome").asString(), limitTest.toString());
                assertFalse(limitTest.path("committed").asBoolean());
                assertTrue(limitTest.path("rolledBack").asBoolean());
                assertEquals("rolled_back", limitTest.path("transactionStatus").asString());
                assertEquals("maxAffectedRows", limitTest.path("limitExceeded").asString());
                assertEquals(400, limitTest.path("responsePreview").path("status").asInt());
                assertDatabase(pg, remaining);
                JsonNode limitInvoke = call("POST", "/api/open/crud/delete", Map.of("id", 2), 400);
                assertTrue(limitInvoke.path("message").asString().contains("影响行数"), limitInvoke.toString());
                assertFalse(limitInvoke.path("errorId").asString().isBlank());
                assertDatabase(pg, remaining);
            } finally {
                server.stop();
            }
        }
    }

    private String create(String name, String method, String sql, boolean label) throws Exception {
        var params = new ArrayList<Map<String, Object>>();
        params.add(Map.of("sourceKey", "id", "name", "id", "type", "integer", "required", true));
        if (label) params.add(Map.of("sourceKey", "label", "name", "label", "type", "string", "required", true));
        return call("POST", endpointsPath, Map.of("name", name, "path", "/" + name, "method", method,
                "datasourceId", sourceId, "sql", sql, "params", params, "timeoutSec", 5,
                "maxReturnRows", 10, "maxAffectedRows", 1)).path("id").asString();
    }

    private void assertTestRollback(String id, Map<String, Object> payload, List<Map<String, Object>> expected, int affected) throws Exception {
        JsonNode result = call("POST", endpointsPath + "/" + id + "/test", Map.of("payload", payload));
        assertEquals("passed", result.path("outcome").asString(), result.toString());
        assertFalse(result.path("committed").asBoolean());
        assertTrue(result.path("rolledBack").asBoolean());
        assertEquals("rolled_back", result.path("transactionStatus").asString());
        assertEquals(affected, result.path("statements").get(0).path("affectedRows").asInt());
        assertEquals(mapper.valueToTree(expected), result.path("result").path("rows"));
        assertEquals(200, result.path("responsePreview").path("status").asInt());
        assertRows(result.path("responsePreview").path("body"), expected);
    }

    private void publish(String id) throws Exception {
        assertTrue(call("POST", endpointsPath + "/" + id + "/publish", Map.of()).path("ok").asBoolean());
    }

    private static Map<String, Object> row(int id, String label) { return Map.of("id", id, "label", label); }

    private void assertRows(JsonNode response, List<Map<String, Object>> expected) {
        assertEquals(mapper.valueToTree(expected), response.path("rows"), response.toString());
    }

    private void assertDatabase(IsolatedPostgres pg, List<Map<String, Object>> expected) throws Exception {
        var actual = new ArrayList<Map<String, Object>>();
        try (var connection = pg.connection(); var statement = connection.createStatement();
                var rows = statement.executeQuery("SELECT id, label FROM crud_items ORDER BY id")) {
            while (rows.next()) actual.add(row(rows.getInt("id"), rows.getString("label")));
        }
        assertEquals(expected, actual);
    }

    private JsonNode call(String method, String path, Object body) throws Exception { return call(method, path, body, 200); }

    private JsonNode call(String method, String path, Object body, int status) throws Exception {
        if ("POST".equals(method) && path.endsWith("/publish") && body instanceof Map<?, ?> map && map.isEmpty()) {
            body = Map.of("expectedRevisionId", call("GET", path.substring(0, path.length() - 8), null, 200).path("revisionId").asString());
        }
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(15));
        if (body == null) request.method(method, HttpRequest.BodyPublishers.noBody());
        else request.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(status, response.statusCode(), response.body());
        return mapper.readTree(response.body());
    }
}
