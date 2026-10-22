package com.lingye.server.contract;

import com.lingye.server.support.TestServer;
import com.lingye.server.RuleException;
import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.sql.SqlSession;
import com.lingye.server.support.IsolatedPostgres;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

class TestInputPersistenceTest {
    final ObjectMapper json = new ObjectMapper();
    final HttpClient http = HttpClient.newHttpClient();
    @TempDir Path dir;
    int port;

    Platform platform() {
        return new Platform(dir, request -> ConnectionTester.Probe.ok("16", 16, true),
                new VersionRegistry(dir.resolve("versions.json")), (source, secrets, timeout) -> new SqlSession() {
                    public void begin(int timeout) {}
                    public QueryResult execute(String sql, List<Object> params, int timeout, int maxRows) {
                        return new QueryResult(List.of("n"), List.of(List.of(1)), -1, true);
                    }
                    public void commit() {} public boolean rollback() { return true; } public void close() {}
                });
    }

    ObjectNode config() { return json.createObjectNode().put("name", "query").put("path", "/query").put("sql", "SELECT 1 AS n"); }
    String app(Platform p) { return (String) p.createApp(json.valueToTree(Map.of("name", "demo", "code", "demo"))).get("id"); }
    JsonNode detail(Platform p, String app, String id) { return json.valueToTree(p.getEndpoint(app, id)); }

    String revisionFingerprintWithoutInput(IsolatedPostgres pg, String id, int expectedDrafts) throws Exception {
        try (var connection = pg.connection()) {
            try (var revisions = connection.prepareStatement("SELECT count(*) FROM ly_endpoint_revision WHERE endpoint_id=?")) {
                revisions.setObject(1, java.util.UUID.fromString(id));
                try (var rows = revisions.executeQuery()) {
                    assertTrue(rows.next());
                    assertEquals(0, rows.getInt(1), "saving a draft must not insert ly_endpoint_revision");
                }
            }
            try (var query = connection.prepareStatement(
                    "SELECT runtime_json::text,config_fingerprint FROM ly_endpoint_draft_state WHERE endpoint_id=?")) {
                query.setObject(1, java.util.UUID.fromString(id));
                try (var rows = query.executeQuery()) {
                    int count = 0; String fingerprint = null;
                    while (rows.next()) {
                        assertFalse(json.readTree(rows.getString(1)).has("testInput"), "draft projection must exclude editor test input");
                        fingerprint = rows.getString(2); count++;
                    }
                    assertEquals(expectedDrafts, count);
                    return fingerprint;
                }
            }
        }
    }

    JsonNode call(String method, String path, JsonNode body, int expected) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json").method(method, body == null
                        ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body.toString())).build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(expected, response.statusCode(), response.body());
        return json.readTree(response.body());
    }

    @Test void httpCreateUpdateAndGetRoundTripTypedInput() throws Exception {
        try (var p = platform()) {
            String app = app(p), base = "/api/apps/" + app + "/endpoints";
            var server = new TestServer(p); port = server.start(0);
            try {
                var legacy = call("POST", base, config().put("name", "legacy"), 200);
                assertTrue(legacy.has("testInput"));
                assertTrue(legacy.path("testInput").isNull());
                var input = json.readTree("{\"payload\":{\"id\":\"001\",\"zero\":0,\"flag\":false,\"none\":null,\"list\":[1,\"2\"],\"nested\":{\"value\":3}},\"headers\":{\"X-Test\":\"fixture\"},\"query\":{\"page\":2}}");
                var body = config(); body.set("testInput", input);
                var created = call("POST", base, body, 200);
                String path = base + "/" + created.path("id").asString();
                assertEquals(input, created.path("testInput"));
                assertEquals(input, call("GET", path, null, 200).path("testInput"));
                var update = (ObjectNode) created.deepCopy();
                var replacement = json.readTree("{\"payload\":{\"id\":\"new\"},\"headers\":{},\"query\":{}}");
                update.set("testInput", replacement);
                assertEquals(replacement, call("PUT", path, update, 200).path("testInput"));
                assertEquals(replacement, call("GET", path, null, 200).path("testInput"));
            } finally { server.stop(); }
        }
    }

    @Test void omittedChildrenNormalizeAndExplicitEmptyPayloadStaysEmpty() throws Exception {
        try (var p = platform()) {
            String app = app(p);
            var body = config(); body.put("jsonExample", "{\"id\":\"example\"}");
            body.set("testInput", json.readTree("{\"payload\":{}}"));
            var created = p.createEndpoint(app, body); String id = (String) created.get("id");
            var empty = json.readTree("{\"payload\":{},\"headers\":{},\"query\":{}}");
            assertEquals(empty, detail(p, app, id).path("testInput"));
            var update = (ObjectNode) detail(p, app, id); update.set("testInput", json.createObjectNode());
            assertEquals(empty, json.valueToTree(p.updateEndpoint(app, id, update)).path("testInput"));
            assertEquals("{\"id\":\"example\"}", detail(p, app, id).path("jsonExample").asString());
        }
    }

    @Test void oldClientsPreserveInputNullClearsAndStaleVersionCannotOverwrite() throws Exception {
        try (var p = platform()) {
            String app = app(p);
            var input = json.readTree("{\"payload\":{\"id\":42},\"headers\":{},\"query\":{}}");
            var body = config(); body.set("testInput", input);
            var created = p.createEndpoint(app, body); String id = (String) created.get("id");
            var oldClient = config().put("rowVersion", ((Number) created.get("rowVersion")).longValue());
            var saved = p.updateEndpoint(app, id, oldClient);
            assertEquals(input, json.valueToTree(saved).path("testInput"));
            var stale = oldClient.deepCopy(); stale.putNull("testInput");
            assertEquals(409, assertThrows(RuleException.class, () -> p.updateEndpoint(app, id, stale)).status);
            assertEquals(input, detail(p, app, id).path("testInput"));
            var clear = (ObjectNode) json.valueToTree(saved); clear.putNull("testInput");
            assertTrue(json.valueToTree(p.updateEndpoint(app, id, clear)).path("testInput").isNull());
            assertTrue(detail(p, app, id).has("testInput"));
            assertTrue(detail(p, app, id).path("testInput").isNull());
        }
    }

    @Test void malformedInputReturns400AndDoesNotChangeStoredInput() throws Exception {
        try (var p = platform()) {
            String app = app(p), base = "/api/apps/" + app + "/endpoints";
            var server = new TestServer(p); port = server.start(0);
            try {
                var body = config(); body.set("testInput", json.readTree("{\"payload\":{\"id\":1}}"));
                var created = call("POST", base, body, 200); String path = base + "/" + created.path("id").asString();
                var cases = List.of(
                        Map.entry("[]", "testInput"), Map.entry("\"text\"", "testInput"),
                        Map.entry("{\"payload\":[]}", "testInput.payload"), Map.entry("{\"payload\":null}", "testInput.payload"),
                        Map.entry("{\"headers\":false}", "testInput.headers"), Map.entry("{\"query\":2}", "testInput.query"),
                        Map.entry("{\"headers\":{\"X-Test\":1}}", "testInput.headers.X-Test"),
                        Map.entry("{\"headers\":{\"X-Test\":null}}", "testInput.headers.X-Test"));
                for (var invalid : cases) {
                    var update = (ObjectNode) created.deepCopy(); update.set("testInput", json.readTree(invalid.getKey()));
                    assertEquals(invalid.getValue(), call("PUT", path, update, 400).path("field").asString());
                    var unchanged = call("GET", path, null, 200);
                    for (String field : List.of("testInput", "rowVersion", "revisionId", "updatedAt", "sql"))
                        assertEquals(created.path(field), unchanged.path(field), field);
                    assertEquals(invalid.getValue(), call("POST", base, update, 400).path("field").asString());
                }
            } finally { server.stop(); }
        }
    }

    @Test void inputOnlySaveKeepsProofRevisionAndPublishedContractOutOfTestMetadata() throws Exception {
        try (var p = platform()) {
            var source = ProofIsolationTest.source("fixture"); p.testConnection(json.valueToTree(source));
            String ds = (String) p.createSource(json.valueToTree(source)).get("id"), app = app(p);
            var body = config().put("datasourceId", ds); body.set("testInput", json.readTree("{\"payload\":{\"id\":\"saved\"}}"));
            var created = p.createEndpoint(app, body); String id = (String) created.get("id");
            p.testEndpoint(app, id, json.readTree("{\"payload\":{\"id\":\"temporary\"}}"));
            assertEquals("saved", detail(p, app, id).path("testInput").path("payload").path("id").asString());
            assertEquals(true, p.publish(app, id, json.valueToTree(Map.of("expectedRevisionId", created.get("revisionId")))).get("ok"));
            var before = detail(p, app, id); var revisions = json.valueToTree(p.listRevisions(app, id));
            var update = (ObjectNode) before.deepCopy(); update.set("testInput", json.readTree("{\"payload\":{\"id\":\"changed\"},\"headers\":{},\"query\":{}}"));
            var after = json.valueToTree(p.updateEndpoint(app, id, update));
            for (String field : List.of("revisionId", "testedRevisionId", "testedStamp", "testedAt", "testStatus", "testCurrent", "lastTest", "published", "publishedAt", "publishedRevisionId", "publishedContract", "callUrl", "jsonExample"))
                assertEquals(before.path(field), after.path(field), field);
            assertEquals(before.path("rowVersion").asLong() + 1, after.path("rowVersion").asLong());
            assertEquals(revisions, json.valueToTree(p.listRevisions(app, id)));
            assertFalse(after.path("publishedContract").has("testInput"));
            var stored = json.readTree(Files.readString(dir.resolve("contract-catalog.json"))).path("endpoints").get(0);
            assertFalse(stored.path("publishedSnapshot").has("testInput"));
            // A config change updates the draft. The published snapshot stays, and neither copy stores test input.
            var changed = (ObjectNode) after.deepCopy(); changed.put("sql", "SELECT 2 AS n"); p.updateEndpoint(app, id, changed);
            stored = json.readTree(Files.readString(dir.resolve("contract-catalog.json"))).path("endpoints").get(0);
            assertEquals("SELECT 2 AS n", stored.path("sql").asString());
            assertEquals(1, stored.path("revisionHistory").size());
            assertEquals("SELECT 1 AS n", stored.path("revisionHistory").get(0).path("sql").asString());
            for (JsonNode snapshot : stored.path("revisionHistory")) assertFalse(snapshot.has("testInput"));
        }
    }

    @Test void fileCatalogReopenRestoresInputAndExplicitClear() throws Exception {
        String app, id; var input = json.readTree("{\"payload\":{\"id\":\"kept\"},\"headers\":{},\"query\":{}}");
        try (var p = platform()) {
            app = app(p); var body = config(); body.set("testInput", input);
            id = (String) p.createEndpoint(app, body).get("id");
        }
        try (var reopened = platform()) {
            assertEquals(input, detail(reopened, app, id).path("testInput"));
            var clear = (ObjectNode) detail(reopened, app, id); clear.putNull("testInput"); reopened.updateEndpoint(app, id, clear);
        }
        try (var reopened = platform()) { assertTrue(detail(reopened, app, id).path("testInput").isNull()); }
    }

    @Test void postgresReopenAndSecondInstanceReadPersistedInput() throws Exception {
        try (var pg = new IsolatedPostgres(dir)) {
            String url = "jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres"; Path catalog = dir.resolve("catalog");
            var input = json.readTree("{\"payload\":{\"nested\":{\"list\":[0,false,null,\"001\"]}},\"headers\":{\"X-Test\":\"kept\"},\"query\":{\"n\":1}}");
            String app, id;
            try (var p = Platform.openPostgres(catalog, url, "lingye", "fixture-password")) {
                app = app(p); var body = config(); body.set("testInput", input); id = (String) p.createEndpoint(app, body).get("id");
            }
            String originalFingerprint = revisionFingerprintWithoutInput(pg, id, 1);
            try (var connection = pg.connection(); var query = connection.prepareStatement("SELECT runtime_json::text FROM ly_endpoint WHERE id=?")) {
                query.setObject(1, java.util.UUID.fromString(id));
                try (var rows = query.executeQuery()) { assertTrue(rows.next()); assertEquals(input, json.readTree(rows.getString(1)).path("testInput")); }
            }
            try (var reopened = Platform.openPostgres(catalog, url, "lingye", "fixture-password");
                 var second = Platform.openPostgres(catalog, url, "lingye", "fixture-password")) {
                assertEquals(input, detail(reopened, app, id).path("testInput"));
                assertEquals(input, detail(second, app, id).path("testInput"));
                var update = (ObjectNode) detail(second, app, id); update.set("testInput", json.readTree("{\"payload\":{}}"));
                second.updateEndpoint(app, id, update);
                assertEquals(json.readTree("{\"payload\":{},\"headers\":{},\"query\":{}}"), detail(reopened, app, id).path("testInput"));
                assertEquals(originalFingerprint, revisionFingerprintWithoutInput(pg, id, 1));
            }
            assertFalse(Files.exists(catalog.resolve("contract-catalog.json")));
            try (var reopened = Platform.openPostgres(catalog, url, "lingye", "fixture-password")) {
                assertEquals(json.readTree("{\"payload\":{},\"headers\":{},\"query\":{}}"), detail(reopened, app, id).path("testInput"));
                var configChange = (ObjectNode) detail(reopened, app, id); configChange.put("sql", "SELECT 2 AS n");
                reopened.updateEndpoint(app, id, configChange);
                assertNotEquals(originalFingerprint, revisionFingerprintWithoutInput(pg, id, 1));
            }
        }
    }
}
