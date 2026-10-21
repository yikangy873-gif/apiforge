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

/** 发布时分配可读版本号；保存和测试仍使用 UUID 修订作为身份与门禁。 */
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

    Map<String, Object> publishCurrent(Platform p, String app, String id) {
        return p.publish(app, id, json.valueToTree(Map.of("expectedRevisionId", p.getEndpoint(app, id).get("revisionId"))));
    }

    Map<String, Object> editSql(Platform p, String app, String id, int value) {
        ObjectNode edit = json.valueToTree(p.getEndpoint(app, id));
        edit.put("sql", "SELECT " + value + " AS n");
        edit.put("revisionNumber", 999);
        return p.updateEndpoint(app, id, edit);
    }

    @Test
    void createSaveTestPublishRollbackAssignsOnlyPublishedNumbers(@TempDir Path dir) {
        try (var p = platform(dir)) {
            String ds = ds(p), app = app(p);
            Map<String, Object> created = p.createEndpoint(app, json.valueToTree(endpoint("n", "/n", ds, "SELECT 0 AS n")));
            String id = (String) created.get("id");
            assertNull(created.get("revisionNumber"));
            assertNull(p.listEndpoints(app).get(0).get("revisionNumber"));
            String previousId = (String) created.get("revisionId");
            for (int i = 1; i <= 5; i++) {
                Map<String, Object> saved = editSql(p, app, id, i);
                assertNull(saved.get("revisionNumber"), "未发布保存不取得版本号");
                assertNotEquals(previousId, saved.get("revisionId"), "UUID继续区分配置修订");
                previousId = (String) saved.get("revisionId");
            }
            assertEquals(1, p.listRevisions(app, id).size());
            assertNull(p.listRevisions(app, id).get(0).get("revisionNumber"));
            Map<String, Object> firstTest = p.testEndpoint(app, id, json.createObjectNode());
            assertEquals(previousId, firstTest.get("testedRevisionId"));
            assertNull(firstTest.get("revisionNumber"));
            assertNull(firstTest.get("testedRevisionNumber"));
            Map<String, Object> original = publishCurrent(p, app, id);
            assertEquals(1L, number(original, "revisionNumber"));
            assertEquals(1L, number(original, "publishedRevisionNumber"));
            String firstId = previousId;

            for (int i = 6; i <= 10; i++) assertNull(editSql(p, app, id, i).get("revisionNumber"));
            Map<String, Object> changed = p.getEndpoint(app, id);
            assertEquals(1L, number(changed, "publishedRevisionNumber"));
            assertEquals("untested", changed.get("testStatus"));
            assertNull(changed.get("testedRevisionId"));
            Map<String, Object> tested = p.testEndpoint(app, id, json.createObjectNode());
            assertEquals(changed.get("revisionId"), tested.get("revisionId"));
            assertNull(tested.get("revisionNumber"));
            assertNull(tested.get("testedRevisionNumber"));
            Map<String, Object> receipt = publishCurrent(p, app, id);
            assertEquals(2L, number(receipt, "revisionNumber"));
            assertEquals(2L, number(receipt, "publishedRevisionNumber"));
            assertEquals(2L, number(((Map<?, ?>) receipt.get("publishedContract")).get("revisionNumber")));

            Map<String, Object> rolled = p.rollback(app, id, json.valueToTree(Map.of("revisionId", firstId,
                    "rowVersion", p.getEndpoint(app, id).get("rowVersion"))));
            assertNull(rolled.get("revisionNumber"));
            assertEquals("untested", rolled.get("testStatus"));
            assertNull(rolled.get("testedRevisionId"));
            assertNull(rolled.get("testedRevisionNumber"));
            assertEquals(1L, number(rolled, "rolledBackFromRevisionNumber"));
            assertEquals(2L, number(rolled, "publishedRevisionNumber"));
            assertNotEquals(firstId, rolled.get("revisionId"));
            assertEquals("SELECT 5 AS n", rolled.get("sql"));
            p.testEndpoint(app, id, json.createObjectNode());
            assertEquals(3L, number(publishCurrent(p, app, id), "publishedRevisionNumber"));
            assertEquals(1L, number(p.getRevision(app, id, firstId), "revisionNumber"));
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
            input.put("revisionNumber", 99);
            Map<String, Object> withInput = p.updateEndpoint(app, id, input);
            assertNull(withInput.get("revisionNumber"));
            assertEquals(created.get("revisionId"), withInput.get("revisionId"));
            Map<String, Object> firstTest = p.testEndpoint(app, id, json.createObjectNode());
            Map<String, Object> secondTest = p.testEndpoint(app, id, json.createObjectNode());
            assertNull(firstTest.get("revisionNumber"));
            assertNull(secondTest.get("revisionNumber"));
            assertEquals(created.get("revisionId"), secondTest.get("testedRevisionId"));
            assertEquals(1L, number(publishCurrent(p, app, id), "publishedRevisionNumber"));
            assertEquals(1L, number(publishCurrent(p, app, id), "publishedRevisionNumber"));
            assertEquals(1, p.listRevisions(app, id).size(), "同修订重复发布不新增快照");
            ObjectNode same = json.valueToTree(p.getEndpoint(app, id));
            same.put("revisionNumber", 99);
            Map<String, Object> unchanged = p.updateEndpoint(app, id, same);
            assertEquals(created.get("revisionId"), unchanged.get("revisionId"));
            assertEquals(1L, number(unchanged, "revisionNumber"));
            p.offline(app, id);
            Map<String, Object> afterOffline = p.getEndpoint(app, id);
            assertEquals(1L, number(afterOffline, "revisionNumber"));
            assertNull(afterOffline.get("publishedRevisionNumber"));
            assertEquals(created.get("revisionId"), afterOffline.get("revisionId"));
            assertEquals(1L, number(publishCurrent(p, app, id), "publishedRevisionNumber"));
            assertEquals(1, p.listRevisions(app, id).size(), "下线再发布同修订仍复用原号");
        }
    }

    @Test
    void twoScriptEndpointsNumberTheirPublicationsIndependently(@TempDir Path dir) {
        try (var p = platform(dir)) {
            String ds = ds(p), app = app(p);
            Map<String, Object> a = p.createEndpoint(app, json.valueToTree(endpoint("a", "/a", ds, "SELECT 1 AS n")));
            Map<String, Object> b = p.createEndpoint(app, json.valueToTree(endpoint("b", "/b", ds, "SELECT 1 AS n")));
            String aid = (String) a.get("id"), bid = (String) b.get("id");
            assertNull(a.get("revisionNumber"));
            assertNull(b.get("revisionNumber"));
            editSql(p, app, aid, 2);
            p.testEndpoint(app, aid, json.createObjectNode());
            assertEquals(1L, number(publishCurrent(p, app, aid), "publishedRevisionNumber"));
            editSql(p, app, aid, 3);
            p.testEndpoint(app, aid, json.createObjectNode());
            assertEquals(2L, number(publishCurrent(p, app, aid), "publishedRevisionNumber"));
            assertNull(p.getEndpoint(app, bid).get("revisionNumber"));
            p.testEndpoint(app, bid, json.createObjectNode());
            assertEquals(1L, number(publishCurrent(p, app, bid), "publishedRevisionNumber"));
        }
    }

    @Test
    void fileReopenKeepsNumbersAndOldCatalogBackfillIsStable(@TempDir Path dir) throws Exception {
        String app, id, firstId, secondId, thirdId;
        try (var p = platform(dir)) {
            String ds = ds(p);
            app = app(p);
            Map<String, Object> created = p.createEndpoint(app, json.valueToTree(endpoint("n", "/n", ds, "SELECT 1 AS n")));
            id = (String) created.get("id");
            firstId = (String) created.get("revisionId");
            p.testEndpoint(app, id, json.createObjectNode());
            assertEquals(1L, number(publishCurrent(p, app, id), "publishedRevisionNumber"));
            secondId = (String) editSql(p, app, id, 2).get("revisionId");
            p.testEndpoint(app, id, json.createObjectNode());
            assertEquals(2L, number(publishCurrent(p, app, id), "publishedRevisionNumber"));
            thirdId = (String) editSql(p, app, id, 3).get("revisionId");
            p.testEndpoint(app, id, json.createObjectNode());
        }
        Path catalog = dir.resolve("contract-catalog.json");
        ObjectNode saved = (ObjectNode) json.readTree(Files.readString(catalog));
        assertTrue(saved.path("endpoints").get(0).path("revisionNumber").isNull());
        assertEquals(2L, saved.path("endpoints").get(0).path("publishedSnapshot").path("revisionNumber").asLong());
        try (var reopened = platform(dir)) {
            Map<String, Object> loaded = reopened.getEndpoint(app, id);
            assertEquals(thirdId, loaded.get("revisionId"));
            assertNull(loaded.get("revisionNumber"));
            assertEquals(2L, number(loaded, "publishedRevisionNumber"));
            assertEquals(thirdId, loaded.get("testedRevisionId"));
            assertNull(loaded.get("testedRevisionNumber"));
            assertEquals(true, loaded.get("testCurrent"));
            assertNumbersFor(reopened, app, id, firstId, 1L, secondId, 2L, thirdId, null);
        }
        stripNumbers(saved);
        Files.writeString(catalog, json.writeValueAsString(saved));
        Map<String, Long> firstRead;
        String stamp, sql;
        try (var a = platform(dir)) {
            Map<String, Object> loaded = a.getEndpoint(app, id);
            firstRead = numbersByRevision(a, app, id);
            stamp = String.valueOf(loaded.get("testedStamp"));
            sql = (String) loaded.get("sql");
            assertEquals(firstId, a.listRevisions(app, id).get(0).get("revisionId"));
            assertEquals(1L, firstRead.get(firstId));
            assertEquals(2L, firstRead.get(secondId));
            assertTrue(firstRead.containsKey(thirdId));
            assertNull(firstRead.get(thirdId));
            assertEquals(true, loaded.get("testCurrent"));
        }
        try (var b = platform(dir)) {
            Map<String, Object> loaded = b.getEndpoint(app, id);
            assertEquals(firstRead, numbersByRevision(b, app, id));
            assertEquals(stamp, String.valueOf(loaded.get("testedStamp")));
            assertEquals(thirdId, loaded.get("revisionId"));
            assertEquals(thirdId, loaded.get("testedRevisionId"));
            assertEquals(secondId, loaded.get("publishedRevisionId"));
            assertEquals(sql, loaded.get("sql"));
            Map<String, Object> savedAgain = b.updateEndpoint(app, id, json.valueToTree(loaded));
            assertNull(savedAgain.get("revisionNumber"));
            assertEquals(thirdId, savedAgain.get("revisionId"));
        }
        try (var c = platform(dir)) {
            assertEquals(firstRead, numbersByRevision(c, app, id));
            assertEquals(3L, number(publishCurrent(c, app, id), "publishedRevisionNumber"));
            assertEquals(1L, number(c.getRevision(app, id, firstId), "revisionNumber"));
            assertEquals(2L, number(c.getRevision(app, id, secondId), "revisionNumber"));
        }
    }

    @Test
    void existingSnapshotNumbersAreKeptAndOnlySnapshotsReceiveBackfill(@TempDir Path dir) throws Exception {
        String app, id;
        try (var p = platform(dir)) {
            String ds = ds(p); app = app(p);
            id = (String) p.createEndpoint(app, json.valueToTree(endpoint("n", "/n", ds, "SELECT 3 AS n"))).get("id");
        }
        Path catalog = dir.resolve("contract-catalog.json");
        ObjectNode root = (ObjectNode) json.readTree(Files.readString(catalog));
        ObjectNode ep = (ObjectNode) root.path("endpoints").get(0);
        String oldest = UUID.randomUUID().toString(), middle = UUID.randomUUID().toString();
        ArrayNode history = ep.putArray("revisionHistory");
        history.add(legacySnapshot(oldest, "SELECT 1 AS n"));
        history.add(legacySnapshot(middle, "SELECT 2 AS n"));
        stripNumbers(root);
        ((ObjectNode) history.get(0)).put("revisionNumber", 5);
        ((ObjectNode) history.get(1)).put("revisionNumber", "2");
        ep.put("revisionNumber", 0);
        Files.writeString(catalog, json.writeValueAsString(root));
        try (var loaded = platform(dir)) {
            Map<String, Long> numbers = numbersByRevision(loaded, app, id);
            assertEquals(5L, numbers.get(oldest));
            assertEquals(1L, numbers.get(middle));
            assertNull(loaded.getEndpoint(app, id).get("revisionNumber"));
            pAssertTestAndPublish(loaded, app, id, 6L);
            assertEquals(5L, number(loaded.getRevision(app, id, oldest), "revisionNumber"));
        }
    }

    @Test
    void publishedHistoryTrimContinuesAndClientNumberForgeIsIgnored(@TempDir Path dir) throws Exception {
        String app, id;
        try (var p = platform(dir)) {
            String ds = ds(p); app = app(p);
            ObjectNode forged = json.valueToTree(endpoint("n", "/n", ds, "SELECT 0 AS n"));
            forged.put("revisionNumber", 99);
            forged.put("revisionSeq", 99);
            Map<String, Object> created = p.createEndpoint(app, forged);
            id = (String) created.get("id");
            assertNull(created.get("revisionNumber"));
            for (int i = 1; i <= 52; i++) {
                assertNull(editSql(p, app, id, i).get("revisionNumber"));
                pAssertTestAndPublish(p, app, id, i);
            }
            List<Map<String, Object>> revisions = p.listRevisions(app, id);
            assertEquals(50, revisions.size(), "发布历史遵循既有50条上限");
            assertEquals(3L, number(revisions.get(0), "revisionNumber"));
            assertEquals(52L, number(revisions.get(49), "revisionNumber"));
            p.offline(app, id);
        }
        try (var reopened = platform(dir)) {
            assertEquals(52L, number(publishCurrent(reopened, app, id), "publishedRevisionNumber"));
            assertNull(editSql(reopened, app, id, 53).get("revisionNumber"));
            pAssertTestAndPublish(reopened, app, id, 53L);
        }
    }

    @Test
    void legacyUnpublishedSaveCounterDoesNotPreallocateFirstPublication(@TempDir Path dir) throws Exception {
        String app, id, revisionId;
        try (var p = platform(dir)) {
            String ds = ds(p); app = app(p);
            Map<String, Object> created = p.createEndpoint(app, json.valueToTree(endpoint("n", "/n", ds, "SELECT 1 AS n")));
            id = (String) created.get("id"); revisionId = (String) created.get("revisionId");
            p.testEndpoint(app, id, json.createObjectNode());
        }
        Path catalog = dir.resolve("contract-catalog.json");
        ObjectNode root = (ObjectNode) json.readTree(Files.readString(catalog));
        ObjectNode ep = (ObjectNode) root.path("endpoints").get(0);
        ep.put("revisionNumber", 52); ep.put("testedRevisionNumber", 52); ep.put("revisionSeq", 52);
        ObjectNode oldSummary = (ObjectNode) json.readTree(ep.path("lastTest").asString());
        oldSummary.put("revisionNumber", 52).put("testedRevisionNumber", 52);
        ep.put("lastTest", json.writeValueAsString(oldSummary));
        Files.writeString(catalog, json.writeValueAsString(root));
        try (var loaded = platform(dir)) {
            Map<String, Object> detail = loaded.getEndpoint(app, id);
            assertEquals(revisionId, detail.get("revisionId"));
            assertEquals(revisionId, detail.get("testedRevisionId"));
            assertEquals(true, detail.get("testCurrent"));
            assertNull(detail.get("revisionNumber"));
            assertNull(detail.get("testedRevisionNumber"));
            assertTrue(json.valueToTree(detail.get("lastTest")).path("revisionNumber").isNull());
            assertTrue(json.valueToTree(detail.get("lastTest")).path("testedRevisionNumber").isNull());
            assertEquals(1L, number(publishCurrent(loaded, app, id), "publishedRevisionNumber"));
        }
    }

    @Test
    void legacyPublishedV8WithDraftV9AndCounter99PublishesV9(@TempDir Path dir) throws Exception {
        String app, id, originalId, draftId;
        try (var p = platform(dir)) {
            String ds = ds(p); app = app(p);
            Map<String, Object> created = p.createEndpoint(app, json.valueToTree(endpoint("n", "/n", ds, "SELECT 1 AS n")));
            id = (String) created.get("id"); originalId = (String) created.get("revisionId");
            pAssertTestAndPublish(p, app, id, 1L);
            draftId = (String) editSql(p, app, id, 2).get("revisionId");
            p.testEndpoint(app, id, json.createObjectNode());
        }
        Path catalog = dir.resolve("contract-catalog.json");
        ObjectNode root = (ObjectNode) json.readTree(Files.readString(catalog));
        ObjectNode ep = (ObjectNode) root.path("endpoints").get(0);
        ep.put("revisionNumber", 9); ep.put("testedRevisionNumber", 9); ep.put("revisionSeq", 99);
        ep.put("publishedRevisionNumber", 8);
        ((ObjectNode) ep.path("publishedSnapshot")).put("revisionNumber", 8);
        ((ObjectNode) ep.path("revisionHistory").get(0)).put("revisionNumber", 8);
        JsonNode originalSnapshot = ep.path("revisionHistory").get(0).deepCopy();
        Files.writeString(catalog, json.writeValueAsString(root));
        try (var loaded = platform(dir)) {
            Map<String, Object> detail = loaded.getEndpoint(app, id);
            assertEquals(draftId, detail.get("revisionId"));
            assertNull(detail.get("revisionNumber"));
            assertNull(detail.get("testedRevisionNumber"));
            assertEquals(8L, number(detail, "publishedRevisionNumber"));
            assertEquals(true, detail.get("testCurrent"));
            assertEquals(9L, number(publishCurrent(loaded, app, id), "publishedRevisionNumber"));
            assertEquals(8L, number(loaded.getRevision(app, id, originalId), "revisionNumber"));
        }
        JsonNode persisted = json.readTree(Files.readString(catalog)).path("endpoints").get(0);
        assertEquals(originalSnapshot, persisted.path("revisionHistory").get(0), "旧发布快照不得重写或重新编号");
    }

    @Test
    void blockedAndRouteConflictPublishesDoNotConsumeNumbers(@TempDir Path dir) {
        try (var p = platform(dir)) {
            String ds = ds(p), app = app(p);
            String live = (String) p.createEndpoint(app, json.valueToTree(endpoint("live", "/taken", ds, "SELECT 1 AS n"))).get("id");
            pAssertTestAndPublish(p, app, live, 1L);
            String id = (String) p.createEndpoint(app, json.valueToTree(endpoint("candidate", "/taken", ds, "SELECT 2 AS n"))).get("id");
            assertEquals(false, publishCurrent(p, app, id).get("ok"));
            assertNull(p.getEndpoint(app, id).get("revisionNumber"));
            p.testEndpoint(app, id, json.createObjectNode());
            List<Map<String, Object>> before = p.listRevisions(app, id);
            assertEquals(409, assertThrows(RuleException.class, () -> publishCurrent(p, app, id)).status);
            assertEquals(before, p.listRevisions(app, id));
            assertNull(p.getEndpoint(app, id).get("revisionNumber"));
            ObjectNode free = json.valueToTree(p.getEndpoint(app, id));
            free.put("path", "/free");
            p.updateEndpoint(app, id, free);
            pAssertTestAndPublish(p, app, id, 1L);
            ObjectNode conflict = json.valueToTree(p.getEndpoint(app, id));
            conflict.put("path", "/taken");
            p.updateEndpoint(app, id, conflict);
            p.testEndpoint(app, id, json.createObjectNode());
            assertEquals(409, assertThrows(RuleException.class, () -> publishCurrent(p, app, id)).status);
            assertNull(p.getEndpoint(app, id).get("revisionNumber"));
            assertEquals(1L, number(p.getEndpoint(app, id), "publishedRevisionNumber"));
            ObjectNode next = json.valueToTree(p.getEndpoint(app, id));
            next.put("path", "/free-v2");
            p.updateEndpoint(app, id, next);
            pAssertTestAndPublish(p, app, id, 2L);
        }
    }

    @Test
    void postgresTwoInstancesHttpConflictRollbackAndPublish(@TempDir Path dir) throws Exception {
        try (var pg = new IsolatedPostgres(dir)) {
            String url = "jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres";
            Path data = dir.resolve("catalog");
            try (var first = Platform.openPostgres(data, url, "lingye", "fixture-password");
                 var second = Platform.openPostgres(data, url, "lingye", "fixture-password")) {
                var server = new TestServer(first);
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
                    String id = created.path("id").asString(), path = base + "/" + id;
                    assertTrue(created.path("revisionNumber").isNull());
                    call("POST", path + "/test", Map.of(), 200);
                    JsonNode firstReceipt = call("POST", path + "/publish", Map.of("expectedRevisionId", created.path("revisionId").asString()), 200);
                    assertEquals(true, firstReceipt.path("ok").asBoolean());
                    assertEquals(1L, firstReceipt.path("publishedRevisionNumber").asLong());
                    ObjectNode stale = (ObjectNode) created.deepCopy();
                    stale.put("sql", "SELECT 9 AS n"); stale.put("rowVersion", 1);
                    ObjectNode secondEdit = json.valueToTree(endpoint("n", "/n", ds, "SELECT 2 AS n"));
                    secondEdit.put("rowVersion", 1);
                    Map<String, Object> intermediate = second.updateEndpoint(app, id, secondEdit);
                    assertNull(intermediate.get("revisionNumber"));
                    assertEquals("VERSION_CONFLICT", call("PUT", path, stale, 409).path("code").asString());
                    JsonNode afterConflict = call("GET", path, null, 200);
                    assertTrue(afterConflict.path("revisionNumber").isNull());
                    assertEquals(intermediate.get("revisionId"), afterConflict.path("revisionId").asString());
                    ObjectNode next = (ObjectNode) afterConflict.deepCopy(); next.put("sql", "SELECT 3 AS n");
                    JsonNode draft = call("PUT", path, next, 200);
                    assertTrue(draft.path("revisionNumber").isNull());
                    JsonNode fromSecond = json.valueToTree(second.getEndpoint(app, id));
                    assertTrue(fromSecond.path("revisionNumber").isNull());
                    assertEquals(draft.path("revisionId").asString(), fromSecond.path("revisionId").asString());
                    Set<String> ids = new HashSet<>();
                    for (JsonNode row : json.valueToTree(second.listRevisions(app, id))) ids.add(row.path("revisionId").asString());
                    assertEquals(Set.of(created.path("revisionId").asString(), draft.path("revisionId").asString()), ids);
                    assertFalse(ids.contains(String.valueOf(intermediate.get("revisionId"))));
                    JsonNode tested = call("POST", path + "/test", Map.of(), 200);
                    assertTrue(tested.path("revisionNumber").isNull());
                    assertTrue(tested.path("testedRevisionNumber").isNull());
                    JsonNode receipt = call("POST", path + "/publish", Map.of("expectedRevisionId", draft.path("revisionId").asString()), 200);
                    assertEquals(true, receipt.path("ok").asBoolean(), receipt.toString());
                    assertEquals(2L, receipt.path("revisionNumber").asLong());
                    assertEquals(2L, receipt.path("publishedRevisionNumber").asLong());
                    assertEquals(2L, receipt.path("publishedContract").path("revisionNumber").asLong());
                    assertEquals(call("GET", path, null, 200).path("publishedContract"), receipt.path("publishedContract"));
                    JsonNode rollbackCurrent = call("GET", path, null, 200);
                    JsonNode rolled = call("POST", path + "/rollback", Map.of("revisionId", created.path("revisionId").asString(),
                            "rowVersion", rollbackCurrent.path("rowVersion").asLong()), 200);
                    assertTrue(rolled.path("revisionNumber").isNull());
                    assertEquals(1L, rolled.path("rolledBackFromRevisionNumber").asLong());
                    assertEquals("untested", rolled.path("testStatus").asString());
                    assertEquals(2L, rolled.path("publishedRevisionNumber").asLong());
                    assertEquals("SELECT 1 AS n", rolled.path("sql").asString());
                    assertEquals(2L, call("GET", path, null, 200).path("publishedContract").path("revisionNumber").asLong());
                    assertFalse(Files.exists(data.resolve("contract-catalog.json")));
                } finally { server.stop(); }
            }
            try (var again = Platform.openPostgres(data, url, "lingye", "fixture-password");
                 var other = Platform.openPostgres(data, url, "lingye", "fixture-password")) {
                String app = (String) again.listApps().get(0).get("id");
                String id = (String) again.listEndpoints(app).get(0).get("id");
                stripPgNumbers(pg, id);
                assertEquals(numbersByRevision(again, app, id), numbersByRevision(other, app, id));
                assertNull(again.getEndpoint(app, id).get("revisionNumber"));
                assertNull(other.getEndpoint(app, id).get("revisionNumber"));
                assertEquals(2L, number(again.getEndpoint(app, id), "publishedRevisionNumber"));
                again.testEndpoint(app, id, json.createObjectNode());
                assertEquals(3L, number(publishCurrent(again, app, id), "publishedRevisionNumber"));
                assertEquals(3L, number(other.getEndpoint(app, id), "publishedRevisionNumber"));
            }
        }
    }

    private void pAssertTestAndPublish(Platform p, String app, String id, long expected) {
        assertEquals("passed", p.testEndpoint(app, id, json.createObjectNode()).get("outcome"));
        Map<String, Object> receipt = publishCurrent(p, app, id);
        assertEquals(true, receipt.get("ok"));
        assertEquals(expected, number(receipt, "publishedRevisionNumber"));
    }

    private void assertNumbersFor(Platform p, String app, String id, Object... idAndNumber) {
        Map<String, Long> numbers = numbersByRevision(p, app, id);
        for (int i = 0; i < idAndNumber.length; i += 2) {
            assertTrue(numbers.containsKey(idAndNumber[i]));
            assertEquals(idAndNumber[i + 1], numbers.get(idAndNumber[i]), String.valueOf(idAndNumber[i]));
        }
    }

    private Map<String, Long> numbersByRevision(Platform p, String app, String id) {
        Map<String, Long> numbers = new LinkedHashMap<>();
        Map<String, Object> detail = p.getEndpoint(app, id);
        putNumber(numbers, (String) detail.get("revisionId"), detail.get("revisionNumber"));
        if (detail.get("testedRevisionId") != null) putNumber(numbers, (String) detail.get("testedRevisionId"), detail.get("testedRevisionNumber"));
        if (detail.get("publishedRevisionId") != null) {
            putNumber(numbers, (String) detail.get("publishedRevisionId"), detail.get("publishedRevisionNumber"));
            Map<?, ?> contract = (Map<?, ?>) detail.get("publishedContract");
            if (contract != null) putNumber(numbers, (String) contract.get("revisionId"), contract.get("revisionNumber"));
        }
        for (Map<String, Object> row : p.listRevisions(app, id)) putNumber(numbers, (String) row.get("revisionId"), row.get("revisionNumber"));
        return numbers;
    }

    private void putNumber(Map<String, Long> numbers, String revisionId, Object raw) {
        Long value = raw == null ? null : number(raw);
        if (numbers.containsKey(revisionId)) assertEquals(numbers.get(revisionId), value, revisionId);
        else numbers.put(revisionId, value);
    }

    private ObjectNode legacySnapshot(String revisionId, String sql) {
        ObjectNode node = json.createObjectNode();
        node.put("revisionId", revisionId); node.put("stamp", "legacy"); node.put("method", "POST");
        node.put("path", "/n"); node.put("sql", sql); node.putArray("params");
        return node;
    }

    private static void stripNumbers(JsonNode node) {
        if (node instanceof ObjectNode object) {
            object.remove("revisionNumber"); object.remove("revisionSeq");
            object.remove("testedRevisionNumber"); object.remove("publishedRevisionNumber");
            object.properties().forEach(entry -> stripNumbers(entry.getValue()));
        } else if (node instanceof ArrayNode array) array.forEach(RevisionNumberTest::stripNumbers);
    }

    private void stripPgNumbers(IsolatedPostgres pg, String endpointId) throws Exception {
        try (var connection = pg.connection()) {
            rewriteJsonColumn(connection, "SELECT runtime_json::text FROM ly_endpoint WHERE id=?",
                    "UPDATE ly_endpoint SET runtime_json=?::jsonb WHERE id=?", UUID.fromString(endpointId));
            rewriteJsonColumn(connection, "SELECT runtime_json::text FROM ly_endpoint_draft_state WHERE endpoint_id=?",
                    "UPDATE ly_endpoint_draft_state SET runtime_json=?::jsonb WHERE endpoint_id=?", UUID.fromString(endpointId));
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
                    JsonNode node = json.readTree(original); stripNumbers(node);
                    try (var stmt = connection.prepareStatement(update)) {
                        stmt.setString(1, node.toString()); stmt.setObject(2, id);
                        if (stmt.getParameterMetaData().getParameterCount() > 2) stmt.setString(3, original);
                        stmt.executeUpdate();
                    }
                }
            }
        }
    }
}
