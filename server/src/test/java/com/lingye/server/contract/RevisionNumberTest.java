package com.lingye.server.contract;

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
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

/** 接口可读版本号：每个接口独立持久化正整数编号，UUID 仍是身份和门禁依据。 */
class RevisionNumberTest {
    final ObjectMapper json = new ObjectMapper();
    final HttpClient http = HttpClient.newHttpClient();
    int port;

    Platform platform(Path dir) {
        return new Platform(dir, request -> ConnectionTester.Probe.ok("16", 16, true),
                new VersionRegistry(dir.resolve("versions.json")), (source, secrets, timeout) -> new SqlSession() {
                    public void begin(int timeout) {}
                    public QueryResult execute(String sql, List<Object> params, int timeout, int maxRows) {
                        return new QueryResult(List.of("n"), List.of(List.of(1)), -1, true);
                    }
                    public void commit() {}
                    public boolean rollback() { return true; }
                    public void close() {}
                });
    }

    Map<String, Object> source() {
        return ProofIsolationTest.source("first");
    }

    Map<String, Object> endpoint(String name, String path, String ds, String sql) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("path", path);
        body.put("method", "POST");
        body.put("datasourceId", ds);
        body.put("sql", sql);
        body.put("params", List.of());
        return body;
    }

    String app(Platform p) {
        return (String) p.createApp(json.valueToTree(Map.of("name", "rev", "code", "rev"))).get("id");
    }

    String ds(Platform p) {
        var source = json.valueToTree(source());
        p.testConnection(source);
        return (String) p.createSource(source).get("id");
    }

    static long number(Object value) {
        assertNotNull(value, "revision number missing");
        assertTrue(value instanceof Number, String.valueOf(value));
        long n = ((Number) value).longValue();
        assertTrue(n > 0 && n <= 9007199254740991L, "not a positive safe integer: " + n);
        return n;
    }

    static long number(Map<String, Object> row, String field) {
        return number(row.get(field));
    }

    JsonNode call(String method, String path, Object body, int expected) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json").method(method, body == null
                        ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(expected, response.statusCode(), response.body());
        return response.body() == null || response.body().isBlank() ? json.createObjectNode() : json.readTree(response.body());
    }

    @Test
    void createSaveTestPublishRollbackAssignsStableNumbers(@TempDir Path dir) {
        try (var p = platform(dir)) {
            String ds = ds(p), app = app(p);
            Map<String, Object> created = p.createEndpoint(app, json.valueToTree(endpoint("n", "/n", ds, "SELECT 1 AS n")));
            String id = (String) created.get("id");
            assertEquals(1L, ((Number) created.get("revisionNumber")).longValue());
            assertEquals(1L, number(p.listEndpoints(app).get(0), "revisionNumber"));

            ObjectNode same = json.valueToTree(p.getEndpoint(app, id));
            same.put("revisionNumber", 99);
            Map<String, Object> unchanged = p.updateEndpoint(app, id, same);
            assertEquals(created.get("revisionNumber"), unchanged.get("revisionNumber"));
            assertEquals(created.get("revisionId"), unchanged.get("revisionId"));
            p.testEndpoint(app, id, json.createObjectNode());
            Map<String, Object> publishedOriginal = p.publish(app, id, json.valueToTree(Map.of("expectedRevisionId", created.get("revisionId"))));
            assertEquals(1L, ((Number) publishedOriginal.get("publishedRevisionNumber")).longValue());

            ObjectNode edit = json.valueToTree(p.getEndpoint(app, id));
            edit.put("sql", "SELECT 2 AS n");
            edit.put("revisionNumber", 99);
            Map<String, Object> changed = p.updateEndpoint(app, id, edit);
            assertEquals(2L, ((Number) changed.get("revisionNumber")).longValue());
            assertNotEquals(created.get("revisionId"), changed.get("revisionId"));

            Map<String, Object> tested = p.testEndpoint(app, id, json.createObjectNode());
            assertEquals(changed.get("revisionNumber"), tested.get("revisionNumber"));
            assertEquals(changed.get("revisionId"), tested.get("revisionId"));
            assertEquals(changed.get("revisionNumber"), tested.get("testedRevisionNumber"));

            Map<String, Object> receipt = p.publish(app, id, json.valueToTree(Map.of("expectedRevisionId", changed.get("revisionId"))));
            assertEquals(changed.get("revisionNumber"), receipt.get("publishedRevisionNumber"));
            assertEquals(changed.get("revisionNumber"), receipt.get("revisionNumber"));
            assertEquals(changed.get("revisionNumber"), ((Map<?, ?>) receipt.get("publishedContract")).get("revisionNumber"));
            Map<String, Object> published = p.getEndpoint(app, id);
            assertEquals(2L, number(published, "publishedRevisionNumber"));
            assertEquals(2L, number((Map<String, Object>) published.get("publishedContract"), "revisionNumber"));

            Map<String, Object> rolledBack = p.rollback(app, id, json.valueToTree(Map.of("revisionId", created.get("revisionId"))));
            assertEquals(3L, ((Number) rolledBack.get("revisionNumber")).longValue());
            assertEquals("untested", rolledBack.get("testStatus"));
            assertNull(rolledBack.get("testedRevisionId"));
            assertNull(rolledBack.get("testedRevisionNumber"));
            assertEquals(1L, number(rolledBack, "rolledBackFromRevisionNumber"));
            assertEquals(created.get("revisionId"), rolledBack.get("rolledBackFromRevisionId"));
            assertEquals(2L, number(rolledBack, "publishedRevisionNumber"));
            assertNotEquals(created.get("revisionId"), rolledBack.get("revisionId"));
            assertEquals("SELECT 1 AS n", rolledBack.get("sql"));
        }
    }

    @Test
    void repeatSaveTestInputPublishOfflineAndReadDoNotAllocate(@TempDir Path dir) {
        try (var p = platform(dir)) {
            String ds = ds(p), app = app(p);
            Map<String, Object> created = p.createEndpoint(app, json.valueToTree(endpoint("n", "/n", ds, "SELECT 1 AS n")));
            String id = (String) created.get("id");
            ObjectNode input = json.valueToTree(created);
            input.set("testInput", json.readTree("{\"payload\":{\"k\":1},\"headers\":{},\"query\":{}}"));
            Map<String, Object> withInput = p.updateEndpoint(app, id, input);
            assertEquals(1L, number(withInput, "revisionNumber"));
            assertEquals(created.get("revisionId"), withInput.get("revisionId"));
            Map<String, Object> firstTest = p.testEndpoint(app, id, json.createObjectNode());
            Map<String, Object> secondTest = p.testEndpoint(app, id, json.createObjectNode());
            assertEquals(1L, number(firstTest, "revisionNumber"));
            assertEquals(1L, number(secondTest, "revisionNumber"));
            assertEquals(created.get("revisionId"), secondTest.get("testedRevisionId"));
            Map<String, Object> receipt = p.publish(app, id, json.valueToTree(Map.of("expectedRevisionId", created.get("revisionId"))));
            assertEquals(1L, number(receipt, "publishedRevisionNumber"));
            assertEquals(1L, number(p.getEndpoint(app, id), "revisionNumber"));
            p.offline(app, id);
            Map<String, Object> afterOffline = p.getEndpoint(app, id);
            assertEquals(1L, number(afterOffline, "revisionNumber"));
            assertNull(afterOffline.get("publishedRevisionNumber"));
            assertEquals(created.get("revisionId"), afterOffline.get("revisionId"));
            assertEquals(1L, number(p.getEndpoint(app, id), "revisionNumber"));
        }
    }

    @Test
    void twoEndpointsNumberIndependentlyAndWorkflowFollowsSameRules(@TempDir Path dir) {
        try (var p = platform(dir)) {
            String ds = ds(p), app = app(p);
            Map<String, Object> a = p.createEndpoint(app, json.valueToTree(endpoint("a", "/a", ds, "SELECT 1 AS n")));
            Map<String, Object> b = p.createEndpoint(app, json.valueToTree(endpoint("b", "/b", ds, "SELECT 1 AS n")));
            assertEquals(1L, number(a, "revisionNumber"));
            assertEquals(1L, number(b, "revisionNumber"));
            ObjectNode editA = json.valueToTree(a);
            editA.put("sql", "SELECT 2 AS n");
            assertEquals(2L, number(p.updateEndpoint(app, (String) a.get("id"), editA), "revisionNumber"));
            assertEquals(1L, number(p.getEndpoint(app, (String) b.get("id")), "revisionNumber"));

            Map<String, Object> flow = new LinkedHashMap<>();
            flow.put("name", "flow");
            flow.put("path", "/flow");
            flow.put("mode", "workflow");
            flow.put("datasourceId", ds);
            flow.put("workflow", Map.of("steps", List.of(Map.of("name", "query", "sql", "SELECT 1 AS id"))));
            flow.put("responseMapping", Map.of("ref", "/steps/query/data"));
            Map<String, Object> created = p.createEndpoint(app, json.valueToTree(flow));
            String fid = (String) created.get("id");
            assertEquals(1L, number(created, "revisionNumber"));
            ObjectNode changed = json.valueToTree(p.getEndpoint(app, fid));
            changed.set("responseMapping", json.valueToTree(Map.of("ok", Map.of("literal", true))));
            Map<String, Object> v2 = p.updateEndpoint(app, fid, changed);
            assertEquals(2L, number(v2, "revisionNumber"));
            Map<String, Object> tested = p.testEndpoint(app, fid, json.createObjectNode());
            assertEquals(2L, number(tested, "revisionNumber"));
            assertEquals(2L, number(tested, "testedRevisionNumber"));
            Map<String, Object> receipt = p.publish(app, fid, json.valueToTree(Map.of("expectedRevisionId", v2.get("revisionId"))));
            assertEquals(2L, number(receipt, "publishedRevisionNumber"));
            assertEquals(2L, number((Map<String, Object>) receipt.get("publishedContract"), "revisionNumber"));
        }
    }

    @Test
    void fileReopenKeepsNumbersAndOldCatalogBackfillIsStable(@TempDir Path dir) throws Exception {
        String app, id, firstId, secondId, thirdId;
        long firstNo, secondNo, thirdNo;
        try (var p = platform(dir)) {
            String ds = ds(p);
            app = app(p);
            Map<String, Object> created = p.createEndpoint(app, json.valueToTree(endpoint("n", "/n", ds, "SELECT 1 AS n")));
            id = (String) created.get("id");
            firstId = (String) created.get("revisionId");
            firstNo = number(created, "revisionNumber");
            p.testEndpoint(app, id, json.createObjectNode());
            p.publish(app, id, json.valueToTree(Map.of("expectedRevisionId", firstId)));
            ObjectNode v2 = json.valueToTree(p.getEndpoint(app, id));
            v2.put("sql", "SELECT 2 AS n");
            Map<String, Object> changed = p.updateEndpoint(app, id, v2);
            secondId = (String) changed.get("revisionId");
            secondNo = number(changed, "revisionNumber");
            p.testEndpoint(app, id, json.createObjectNode());
            p.publish(app, id, json.valueToTree(Map.of("expectedRevisionId", secondId)));
            ObjectNode v3 = json.valueToTree(p.getEndpoint(app, id));
            v3.put("sql", "SELECT 3 AS n");
            Map<String, Object> draft = p.updateEndpoint(app, id, v3);
            thirdId = (String) draft.get("revisionId");
            thirdNo = number(draft, "revisionNumber");
            assertEquals(1L, firstNo);
            assertEquals(2L, secondNo);
            assertEquals(3L, thirdNo);
        }
        Path catalog = dir.resolve("contract-catalog.json");
        ObjectNode saved = (ObjectNode) json.readTree(Files.readString(catalog));
        assertEquals(3L, saved.path("endpoints").get(0).path("revisionNumber").asLong());
        assertEquals(2L, saved.path("endpoints").get(0).path("publishedSnapshot").path("revisionNumber").asLong());
        try (var reopened = platform(dir)) {
            Map<String, Object> loaded = reopened.getEndpoint(app, id);
            assertEquals(thirdId, loaded.get("revisionId"));
            assertEquals(3L, number(loaded, "revisionNumber"));
            assertEquals(2L, number(loaded, "publishedRevisionNumber"));
            assertNull(loaded.get("testedRevisionId"));
            assertNull(loaded.get("testedRevisionNumber"));
            assertNumbersFor(reopened, app, id, firstId, 1L, secondId, 2L, thirdId, 3L);
        }
        ObjectNode stripped = (ObjectNode) json.readTree(Files.readString(catalog));
        stripNumbers(stripped);
        Files.writeString(catalog, json.writeValueAsString(stripped));
        JsonNode strippedEp = json.readTree(Files.readString(catalog)).path("endpoints").get(0);
        assertFalse(strippedEp.has("revisionNumber"));
        assertFalse(strippedEp.has("revisionSeq"));
        assertFalse(strippedEp.has("testedRevisionNumber"));
        assertFalse(strippedEp.has("publishedRevisionNumber"));
        assertFalse(strippedEp.path("publishedSnapshot").has("revisionNumber"));
        for (JsonNode item : strippedEp.path("revisionHistory")) assertFalse(item.has("revisionNumber"));
        Map<String, Long> firstRead;
        String stamp, revisionId, testedId, publishedId, sql;
        try (var a = platform(dir)) {
            Map<String, Object> loaded = a.getEndpoint(app, id);
            firstRead = numbersByRevision(a, app, id);
            stamp = String.valueOf(loaded.get("testedStamp"));
            revisionId = (String) loaded.get("revisionId");
            testedId = (String) loaded.get("testedRevisionId");
            publishedId = (String) loaded.get("publishedRevisionId");
            sql = (String) loaded.get("sql");
            assertEquals(thirdId, revisionId);
            assertNull(testedId);
            assertEquals(secondId, publishedId);
            assertEquals(1L, firstRead.get(firstId));
            assertEquals(2L, firstRead.get(secondId));
            assertEquals(3L, firstRead.get(thirdId));
            assertEquals(3L, number(loaded, "revisionNumber"));
            assertNull(loaded.get("testedRevisionNumber"));
            assertEquals(2L, number(loaded, "publishedRevisionNumber"));
        }
        try (var b = platform(dir)) {
            Map<String, Object> loaded = b.getEndpoint(app, id);
            assertEquals(firstRead, numbersByRevision(b, app, id));
            assertEquals(stamp, String.valueOf(loaded.get("testedStamp")));
            assertEquals(revisionId, loaded.get("revisionId"));
            assertEquals(testedId, loaded.get("testedRevisionId"));
            assertEquals(publishedId, loaded.get("publishedRevisionId"));
            assertEquals(sql, loaded.get("sql"));
            ObjectNode persist = json.valueToTree(loaded);
            Map<String, Object> savedAgain = b.updateEndpoint(app, id, persist);
            assertEquals(3L, number(savedAgain, "revisionNumber"));
            assertEquals(revisionId, savedAgain.get("revisionId"));
        }
        ObjectNode persisted = (ObjectNode) json.readTree(Files.readString(catalog));
        assertEquals(3L, persisted.path("endpoints").get(0).path("revisionNumber").asLong());
        try (var c = platform(dir)) {
            assertEquals(firstRead, numbersByRevision(c, app, id));
            assertEquals(3L, number(c.getEndpoint(app, id), "revisionNumber"));
        }
    }

    @Test
    void existingNumbersAreKeptGapsFilledAndDraftGetsMaxPlusOne(@TempDir Path dir) throws Exception {
        try (var p = platform(dir)) {
            String ds = ds(p), app = app(p);
            p.createEndpoint(app, json.valueToTree(endpoint("n", "/n", ds, "SELECT 1 AS n")));
        }
        Path catalog = dir.resolve("contract-catalog.json");
        ObjectNode root = (ObjectNode) json.readTree(Files.readString(catalog));
        ObjectNode ep = (ObjectNode) root.path("endpoints").get(0);
        String oldest = UUID.randomUUID().toString();
        String middle = UUID.randomUUID().toString();
        String draftId = UUID.randomUUID().toString();
        ArrayNode history = ep.putArray("revisionHistory");
        history.add(legacySnapshot(oldest, "SELECT 1 AS n"));
        history.add(legacySnapshot(middle, "SELECT 2 AS n"));
        ep.put("revisionId", draftId);
        ep.put("sql", "SELECT 3 AS n");
        stripNumbers(root);
        ((ObjectNode) history.get(0)).put("revisionNumber", 5);
        ((ObjectNode) history.get(1)).put("revisionNumber", "2");
        ep.put("revisionNumber", 0);
        Files.writeString(catalog, json.writeValueAsString(root));
        try (var loaded = platform(dir)) {
            Map<String, Long> numbers = numbersByRevision(loaded, (String) loaded.listApps().get(0).get("id"), ep.path("id").asString());
            assertEquals(5L, numbers.get(oldest));
            assertEquals(1L, numbers.get(middle));
            assertEquals(6L, numbers.get(draftId));
            Map<String, Object> detail = loaded.getEndpoint((String) loaded.listApps().get(0).get("id"), ep.path("id").asString());
            assertEquals(6L, number(detail, "revisionNumber"));
            assertEquals(draftId, detail.get("revisionId"));
        }
    }

    @Test
    void historyTrimContinuesIncrementingAndClientCreateForgeIsIgnored(@TempDir Path dir) {
        try (var p = platform(dir)) {
            String ds = ds(p), app = app(p);
            ObjectNode forged = json.valueToTree(endpoint("n", "/n", ds, "SELECT 0 AS n"));
            forged.put("revisionNumber", 99);
            Map<String, Object> created = p.createEndpoint(app, forged);
            String id = (String) created.get("id");
            assertEquals(1L, number(created, "revisionNumber"));
            long current = 1;
            for (int i = 1; i <= 51; i++) {
                ObjectNode body = json.valueToTree(p.getEndpoint(app, id));
                body.put("sql", "SELECT " + i + " AS n");
                body.put("revisionNumber", 99);
                Map<String, Object> saved = p.updateEndpoint(app, id, body);
                current++;
                assertEquals(current, number(saved, "revisionNumber"));
            }
            assertEquals(52L, current);
            List<Map<String, Object>> revisions = p.listRevisions(app, id);
            assertEquals(1, revisions.size(), "保存不累积历史快照");
            assertEquals(Boolean.TRUE, revisions.get(0).get("currentDraft"));
            assertEquals(52L, number(revisions.get(0), "revisionNumber"));
            ObjectNode next = json.valueToTree(p.getEndpoint(app, id));
            next.put("sql", "SELECT 99 AS n");
            assertEquals(53L, number(p.updateEndpoint(app, id, next), "revisionNumber"));
        }
    }

    @Test
    void postgresTwoInstancesHttpConflictRollbackAndPublish(@TempDir Path dir) throws Exception {
        try (var pg = new IsolatedPostgres(dir)) {
            String url = "jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres";
            Path data = dir.resolve("catalog");
            try (var first = Platform.openPostgres(data, url, "lingye", "fixture-password");
                 var second = Platform.openPostgres(data, url, "lingye", "fixture-password")) {
                var server = new ContractServer(first);
                port = server.start(0);
                try {
                    var source = new LinkedHashMap<String, Object>(Map.of(
                            "name", "pg", "dbType", "postgresql", "host", "127.0.0.1", "port", pg.port,
                            "database", "postgres", "schema", "public", "username", "lingye", "password", "fixture-password"));
                    assertEquals(true, call("POST", "/api/datasources/test-connection", source, 200).path("ok").asBoolean());
                    String ds = call("POST", "/api/datasources", source, 200).path("id").asString();
                    String app = call("POST", "/api/apps", Map.of("name", "rev", "code", "revpg"), 200).path("id").asString();
                    String base = "/api/apps/" + app + "/endpoints";
                    JsonNode created = call("POST", base, endpoint("n", "/n", ds, "SELECT 1 AS n"), 200);
                    String id = created.path("id").asString();
                    assertEquals(1L, created.path("revisionNumber").asLong());
                    String path = base + "/" + id;
                    call("POST", path + "/test", Map.of(), 200);
                    JsonNode publishedFirst = call("POST", path + "/publish", Map.of("expectedRevisionId", created.path("revisionId").asString()), 200);
                    assertEquals(true, publishedFirst.path("ok").asBoolean());

                    ObjectNode stale = (ObjectNode) created.deepCopy();
                    stale.put("sql", "SELECT 9 AS n");
                    stale.put("rowVersion", 1);
                    var secondEdit = json.valueToTree(endpoint("n", "/n", ds, "SELECT 2 AS n"));
                    ((ObjectNode) secondEdit).put("rowVersion", 1);
                    Map<String, Object> v2 = second.updateEndpoint(app, id, secondEdit);
                    assertEquals(2L, number(v2, "revisionNumber"));
                    JsonNode conflict = call("PUT", path, stale, 409);
                    assertEquals("VERSION_CONFLICT", conflict.path("code").asString());
                    JsonNode afterConflict = call("GET", path, null, 200);
                    assertEquals(2L, afterConflict.path("revisionNumber").asLong());
                    assertEquals(v2.get("revisionId"), afterConflict.path("revisionId").asString());

                    ObjectNode v3body = (ObjectNode) afterConflict.deepCopy();
                    v3body.put("sql", "SELECT 3 AS n");
                    JsonNode v3 = call("PUT", path, v3body, 200);
                    assertEquals(3L, v3.path("revisionNumber").asLong());
                    JsonNode fromSecond = json.valueToTree(second.getEndpoint(app, id));
                    assertEquals(3L, fromSecond.path("revisionNumber").asLong());
                    assertEquals(v3.path("revisionId").asString(), fromSecond.path("revisionId").asString());
                    Set<Long> unique = new HashSet<>();
                    Set<String> revisionIds = new HashSet<>();
                    for (JsonNode row : json.valueToTree(second.listRevisions(app, id))) {
                        assertTrue(unique.add(row.path("revisionNumber").asLong()), row.toString());
                        revisionIds.add(row.path("revisionId").asString());
                    }
                    assertEquals(Set.of(1L, 3L), unique);
                    assertTrue(revisionIds.contains(created.path("revisionId").asString()));
                    assertFalse(revisionIds.contains(String.valueOf(v2.get("revisionId"))));

                    JsonNode tested = call("POST", path + "/test", Map.of(), 200);
                    assertEquals(3L, tested.path("revisionNumber").asLong());
                    assertEquals(3L, tested.path("testedRevisionNumber").asLong());
                    JsonNode receipt = call("POST", path + "/publish", Map.of("expectedRevisionId", v3.path("revisionId").asString()), 200);
                    assertEquals(true, receipt.path("ok").asBoolean(), receipt.toString());
                    assertEquals(3L, receipt.path("revisionNumber").asLong());
                    assertEquals(3L, receipt.path("publishedRevisionNumber").asLong());
                    assertEquals(3L, receipt.path("publishedContract").path("revisionNumber").asLong());
                    JsonNode detail = call("GET", path, null, 200);
                    assertEquals(detail.path("publishedContract"), receipt.path("publishedContract"));

                    JsonNode rolled = call("POST", path + "/rollback", Map.of("revisionId", created.path("revisionId").asString()), 200);
                    assertEquals(4L, rolled.path("revisionNumber").asLong());
                    assertEquals(1L, rolled.path("rolledBackFromRevisionNumber").asLong());
                    assertEquals("untested", rolled.path("testStatus").asString());
                    assertEquals(3L, rolled.path("publishedRevisionNumber").asLong());
                    assertEquals("SELECT 1 AS n", rolled.path("sql").asString());
                    assertEquals(3L, call("GET", path, null, 200).path("publishedContract").path("revisionNumber").asLong());
                    assertFalse(Files.exists(data.resolve("contract-catalog.json")));
                } finally {
                    server.stop();
                }
            }
            try (var again = Platform.openPostgres(data, url, "lingye", "fixture-password");
                 var other = Platform.openPostgres(data, url, "lingye", "fixture-password")) {
                String app = (String) again.listApps().get(0).get("id");
                String id = (String) again.listEndpoints(app).get(0).get("id");
                stripPgNumbers(pg, id);
                Map<String, Long> a = numbersByRevision(again, app, id);
                Map<String, Long> b = numbersByRevision(other, app, id);
                assertEquals(a, b);
                assertEquals(4L, number(again.getEndpoint(app, id), "revisionNumber"));
                assertEquals(4L, number(other.getEndpoint(app, id), "revisionNumber"));
                assertEquals(3L, number(again.getEndpoint(app, id), "publishedRevisionNumber"));
            }
        }
    }

    @SuppressWarnings("unchecked")
    private void assertNumbersFor(Platform p, String app, String id, Object... idAndNumber) {
        Map<String, Long> numbers = numbersByRevision(p, app, id);
        for (int i = 0; i < idAndNumber.length; i += 2) {
            assertEquals(idAndNumber[i + 1], numbers.get(idAndNumber[i]), String.valueOf(idAndNumber[i]));
        }
    }

    private Map<String, Long> numbersByRevision(Platform p, String app, String id) {
        Map<String, Long> numbers = new LinkedHashMap<>();
        Map<String, Object> detail = p.getEndpoint(app, id);
        numbers.put((String) detail.get("revisionId"), number(detail, "revisionNumber"));
        if (detail.get("testedRevisionId") != null) {
            numbers.put((String) detail.get("testedRevisionId"), number(detail, "testedRevisionNumber"));
        }
        if (detail.get("publishedRevisionId") != null) {
            numbers.put((String) detail.get("publishedRevisionId"), number(detail, "publishedRevisionNumber"));
            Map<String, Object> contract = (Map<String, Object>) detail.get("publishedContract");
            if (contract != null) numbers.put((String) contract.get("revisionId"), number(contract, "revisionNumber"));
        }
        for (Map<String, Object> row : p.listRevisions(app, id)) {
            String revisionId = (String) row.get("revisionId");
            long n = number(row, "revisionNumber");
            Long existing = numbers.putIfAbsent(revisionId, n);
            if (existing != null) assertEquals(existing, n, revisionId);
        }
        return numbers;
    }

    private ObjectNode legacySnapshot(String revisionId, String sql) {
        ObjectNode node = json.createObjectNode();
        node.put("revisionId", revisionId);
        node.put("stamp", "legacy");
        node.put("method", "POST");
        node.put("path", "/n");
        node.put("sql", sql);
        node.putArray("params");
        return node;
    }

    private static void stripNumbers(JsonNode node) {
        if (node instanceof ObjectNode object) {
            object.remove("revisionNumber");
            object.remove("revisionSeq");
            object.remove("testedRevisionNumber");
            object.remove("publishedRevisionNumber");
            object.properties().forEach(entry -> stripNumbers(entry.getValue()));
        } else if (node instanceof ArrayNode array) {
            array.forEach(RevisionNumberTest::stripNumbers);
        }
    }

    private void stripPgNumbers(IsolatedPostgres pg, String endpointId) throws Exception {
        try (var connection = pg.connection()) {
            rewriteJsonColumn(connection, "SELECT runtime_json::text FROM ly_endpoint WHERE id=?",
                    "UPDATE ly_endpoint SET runtime_json=?::jsonb WHERE id=?", UUID.fromString(endpointId));
            rewriteJsonColumn(connection, "SELECT runtime_json::text FROM ly_endpoint_revision WHERE endpoint_id=?",
                    "UPDATE ly_endpoint_revision SET runtime_json=?::jsonb WHERE endpoint_id=? AND runtime_json::text=?", UUID.fromString(endpointId));
            rewriteJsonColumn(connection, "SELECT snapshot_json::text FROM ly_active_route WHERE endpoint_id=?",
                    "UPDATE ly_active_route SET snapshot_json=?::jsonb WHERE endpoint_id=?", UUID.fromString(endpointId));
        }
    }

    private void rewriteJsonColumn(java.sql.Connection connection, String select, String update, UUID id) throws Exception {
        try (var query = connection.prepareStatement(select)) {
            query.setObject(1, id);
            try (var rows = query.executeQuery()) {
                List<String> originals = new ArrayList<>();
                while (rows.next()) originals.add(rows.getString(1));
                for (String original : originals) {
                    if (original == null) continue;
                    JsonNode node = json.readTree(original);
                    stripNumbers(node);
                    try (var stmt = connection.prepareStatement(update)) {
                        stmt.setString(1, node.toString());
                        stmt.setObject(2, id);
                        if (stmt.getParameterMetaData().getParameterCount() > 2) stmt.setString(3, original);
                        stmt.executeUpdate();
                    }
                }
            }
        }
    }
}
