package com.lingye.server.contract;

import com.lingye.server.RuleException;
import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.sql.SqlSession;
import com.lingye.server.support.IsolatedPostgres;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

/** 只有发布成功才写入不可变快照。保存、测试、回退只更新当前草稿。 */
class PublishOnlySnapshotTest {
    final ObjectMapper json = new ObjectMapper();

    Platform filePlatform(Path dir) {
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

    Map<String, Object> sourceBody() {
        return ProofIsolationTest.source("snapshot");
    }

    ObjectNode endpoint(String name, String path, String ds, String sql) {
        ObjectNode body = json.createObjectNode();
        body.put("name", name);
        body.put("path", path);
        body.put("method", "POST");
        body.put("datasourceId", ds);
        body.put("sql", sql);
        body.putArray("params");
        return body;
    }

    String app(Platform platform, String code) {
        return (String) platform.createApp(json.valueToTree(Map.of("name", code, "code", code))).get("id");
    }

    String source(Platform platform) {
        var body = json.valueToTree(sourceBody());
        platform.testConnection(body);
        return (String) platform.createSource(body).get("id");
    }

    static int count(Connection connection, String sql, UUID id) throws Exception {
        try (var query = connection.prepareStatement(sql)) {
            if (id != null) query.setObject(1, id);
            try (var rows = query.executeQuery()) {
                assertTrue(rows.next());
                return rows.getInt(1);
            }
        }
    }

    @Test
    void fileSaveTestAndRollbackDoNotArchiveUntilPublish(@TempDir Path dir) throws Exception {
        String app, id, firstId, publishedId;
        try (var platform = filePlatform(dir)) {
            String ds = source(platform);
            app = app(platform, "snap");
            Map<String, Object> created = platform.createEndpoint(app, endpoint("n", "/n", ds, "SELECT 1 AS n"));
            id = (String) created.get("id");
            firstId = (String) created.get("revisionId");
            for (int i = 2; i <= 4; i++) {
                ObjectNode edit = json.valueToTree(platform.getEndpoint(app, id));
                edit.put("sql", "SELECT " + i + " AS n");
                platform.updateEndpoint(app, id, edit);
            }
            Map<String, Object> draft = platform.getEndpoint(app, id);
            assertEquals("SELECT 4 AS n", draft.get("sql"));
            assertNotEquals(firstId, draft.get("revisionId"));
            RuleException replaced = assertThrows(RuleException.class,
                    () -> platform.rollback(app, id, json.valueToTree(Map.of("revisionId", firstId,
                            "rowVersion", draft.get("rowVersion")))));
            assertEquals(404, replaced.status);
            List<Map<String, Object>> beforePublish = platform.listRevisions(app, id);
            assertEquals(1, beforePublish.size());
            assertEquals(Boolean.TRUE, beforePublish.get(0).get("currentDraft"));
            assertEquals(draft.get("revisionId"), beforePublish.get(0).get("revisionId"));
            ObjectNode stored = (ObjectNode) json.readTree(Files.readString(dir.resolve("contract-catalog.json")));
            assertFalse(stored.path("endpoints").get(0).path("revisionHistory").isArray());

            String current = (String) draft.get("revisionId");
            RuleException wrongRevision = assertThrows(RuleException.class,
                    () -> platform.publish(app, id, json.valueToTree(Map.of("expectedRevisionId", firstId))));
            assertEquals(409, wrongRevision.status);
            Map<String, Object> blocked = platform.publish(app, id, json.valueToTree(Map.of("expectedRevisionId", current)));
            assertEquals(false, blocked.get("ok"));
            assertFalse(json.readTree(Files.readString(dir.resolve("contract-catalog.json"))).path("endpoints").get(0).path("revisionHistory").isArray());

            assertEquals("passed", platform.testEndpoint(app, id, json.createObjectNode()).get("outcome"));
            assertEquals(1, platform.listRevisions(app, id).size());
            Map<String, Object> receipt = platform.publish(app, id, json.valueToTree(Map.of("expectedRevisionId", current)));
            assertEquals(true, receipt.get("ok"));
            publishedId = current;
            Map<String, Object> again = platform.publish(app, id, json.valueToTree(Map.of("expectedRevisionId", current)));
            assertEquals(true, again.get("ok"));
            assertEquals(publishedId, again.get("publishedRevisionId"));
            ObjectNode afterPublish = (ObjectNode) json.readTree(Files.readString(dir.resolve("contract-catalog.json")));
            assertEquals(1, afterPublish.path("endpoints").get(0).path("revisionHistory").size());
            assertEquals(publishedId, afterPublish.path("endpoints").get(0).path("revisionHistory").get(0).path("revisionId").asString());
            assertFalse(afterPublish.path("endpoints").get(0).path("revisionHistory").get(0).has("revisionHistory"));
            assertFalse(afterPublish.path("endpoints").get(0).path("publishedSnapshot").has("revisionHistory"));

            ObjectNode drift = json.valueToTree(platform.getEndpoint(app, id));
            drift.put("sql", "SELECT 9 AS n");
            Map<String, Object> unpublished = platform.updateEndpoint(app, id, drift);
            String replacedDraft = (String) unpublished.get("revisionId");
            assertEquals(false, platform.publish(app, id, json.valueToTree(Map.of("expectedRevisionId", replacedDraft))).get("ok"));
            afterPublish = (ObjectNode) json.readTree(Files.readString(dir.resolve("contract-catalog.json")));
            assertEquals(1, afterPublish.path("endpoints").get(0).path("revisionHistory").size());
            RuleException notHistory = assertThrows(RuleException.class,
                    () -> platform.rollback(app, id, json.valueToTree(Map.of("revisionId", replacedDraft,
                            "rowVersion", unpublished.get("rowVersion")))));
            assertEquals(404, notHistory.status);

            Map<String, Object> rolled = platform.rollback(app, id, json.valueToTree(Map.of("revisionId", publishedId,
                    "rowVersion", unpublished.get("rowVersion"))));
            assertEquals("SELECT 4 AS n", rolled.get("sql"));
            assertEquals("untested", rolled.get("testStatus"));
            assertEquals(publishedId, rolled.get("publishedRevisionId"));
            assertNotEquals(publishedId, rolled.get("revisionId"));
            assertNotEquals(replacedDraft, rolled.get("revisionId"));
            afterPublish = (ObjectNode) json.readTree(Files.readString(dir.resolve("contract-catalog.json")));
            assertEquals(1, afterPublish.path("endpoints").get(0).path("revisionHistory").size());
            assertEquals("SELECT 4 AS n", afterPublish.path("endpoints").get(0).path("publishedSnapshot").path("sql").asString());
            assertNotNull(platform.openInvoke("POST", "snap/n", json.createObjectNode()));
        }
        try (var reopened = filePlatform(dir)) {
            Map<String, Object> loaded = reopened.getEndpoint(app, id);
            assertEquals("SELECT 4 AS n", loaded.get("sql"));
            assertEquals("untested", loaded.get("testStatus"));
            assertEquals(publishedId, loaded.get("publishedRevisionId"));
            assertEquals(1, json.readTree(Files.readString(dir.resolve("contract-catalog.json"))).path("endpoints").get(0).path("revisionHistory").size());
        }
    }

    @Test
    void oldHistoryFixtureRemainsRollbackableAndPublishTrimsOnlyNewArchive(@TempDir Path dir) throws Exception {
        String app, id, legacyId;
        try (var platform = filePlatform(dir)) {
            String ds = source(platform);
            app = app(platform, "old");
            Map<String, Object> created = platform.createEndpoint(app, endpoint("n", "/n", ds, "SELECT 1 AS n"));
            id = (String) created.get("id");
            platform.testEndpoint(app, id, json.createObjectNode());
        }
        Path catalog = dir.resolve("contract-catalog.json");
        ObjectNode root = (ObjectNode) json.readTree(Files.readString(catalog));
        ObjectNode ep = (ObjectNode) root.path("endpoints").get(0);
        legacyId = UUID.randomUUID().toString();
        String datasourceId = ep.path("datasourceId").asString();
        ArrayNode history = ep.putArray("revisionHistory");
        history.add(snapshot(legacyId, "SELECT 7 AS n", 5, datasourceId));
        for (int i = 0; i < 49; i++) history.add(snapshot(UUID.randomUUID().toString(), "SELECT 1 AS n", 1000 + i, datasourceId));
        Files.writeString(catalog, json.writeValueAsString(root));
        try (var platform = filePlatform(dir)) {
            Map<String, Object> rolled = platform.rollback(app, id, json.valueToTree(Map.of("revisionId", legacyId,
                    "rowVersion", platform.getEndpoint(app, id).get("rowVersion"))));
            assertEquals("SELECT 7 AS n", rolled.get("sql"));
            assertEquals("untested", rolled.get("testStatus"));
            assertNotEquals(legacyId, rolled.get("revisionId"));
            platform.testEndpoint(app, id, json.createObjectNode());
            assertEquals(true, platform.publish(app, id, json.valueToTree(Map.of("expectedRevisionId", rolled.get("revisionId")))).get("ok"));
            JsonNode stored = json.readTree(Files.readString(catalog)).path("endpoints").get(0).path("revisionHistory");
            assertEquals(50, stored.size());
            boolean sawLegacy = false;
            boolean sawPublished = false;
            for (JsonNode item : stored) {
                if (legacyId.equals(item.path("revisionId").asString())) sawLegacy = true;
                if (rolled.get("revisionId").equals(item.path("revisionId").asString())) sawPublished = true;
            }
            assertFalse(sawLegacy, "新发布归档超过 50 条时丢掉最旧的一条");
            assertTrue(sawPublished);
            List<Map<String, Object>> listed = platform.listRevisions(app, id);
            assertTrue(listed.stream().noneMatch(row -> legacyId.equals(row.get("revisionId"))));
            assertTrue(listed.stream().anyMatch(row -> rolled.get("revisionId").equals(row.get("revisionId"))));
        }
    }

    @Test
    void failedPublishAtHistoryCapRestoresAllSnapshots(@TempDir Path dir) throws Exception {
        String app, id, ds;
        try (var platform = filePlatform(dir)) {
            ds = source(platform);
            app = app(platform, "cap");
            String live = (String) platform.createEndpoint(app, endpoint("live", "/live", ds, "SELECT 1 AS n")).get("id");
            platform.testEndpoint(app, live, json.createObjectNode());
            assertEquals(true, platform.publish(app, live).get("ok"));
            id = (String) platform.createEndpoint(app, endpoint("draft", "/draft", ds, "SELECT 2 AS n")).get("id");
        }
        Path catalog = dir.resolve("contract-catalog.json");
        ObjectNode root = (ObjectNode) json.readTree(Files.readString(catalog));
        for (JsonNode item : root.path("endpoints")) {
            if (!id.equals(item.path("id").asString())) continue;
            ArrayNode history = ((ObjectNode) item).putArray("revisionHistory");
            for (int i = 0; i < 50; i++) history.add(snapshot(UUID.randomUUID().toString(), "SELECT " + i + " AS n", i + 1L, ds));
        }
        Files.writeString(catalog, json.writeValueAsString(root));
        try (var platform = filePlatform(dir)) {
            ObjectNode edit = json.valueToTree(platform.getEndpoint(app, id));
            edit.put("path", "/live");
            platform.updateEndpoint(app, id, edit);
            platform.testEndpoint(app, id, json.createObjectNode());
            var before = platform.listRevisions(app, id);
            byte[] saved = Files.readAllBytes(catalog);
            RuleException conflict = assertThrows(RuleException.class, () -> platform.publish(app, id));
            assertEquals(409, conflict.status);
            assertEquals(before, platform.listRevisions(app, id), "失败发布必须恢复完整历史，包括被裁掉的最旧快照");
            assertArrayEquals(saved, Files.readAllBytes(catalog));
            platform.createApp(json.valueToTree(Map.of("name", "persist", "code", "persist")));
        }
        try (var reopened = filePlatform(dir)) {
            assertEquals(51, reopened.listRevisions(app, id).size(), "50 条旧历史及当前草稿必须全部保留");
            assertEquals(false, reopened.getEndpoint(app, id).get("published"));
        }
    }

    @Test
    void postgresSavesDoNotInsertRevisionsUntilSuccessfulPublish(@TempDir Path dir) throws Exception {
        try (var pg = new IsolatedPostgres(dir)) {
            String url = "jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres";
            Path data = dir.resolve("catalog");
            String app, id, sourceId, firstId, publishedId;
            try (var first = Platform.openPostgres(data, url, "lingye", "fixture-password");
                 var second = Platform.openPostgres(data, url, "lingye", "fixture-password")) {
                var source = new LinkedHashMap<String, Object>(Map.of(
                        "name", "pg", "dbType", "postgresql", "host", "127.0.0.1", "port", pg.port,
                        "database", "postgres", "schema", "public", "username", "lingye", "password", "fixture-password"));
                assertEquals(true, first.testConnection(json.valueToTree(source)).get("ok"));
                sourceId = (String) first.createSource(json.valueToTree(source)).get("id");
                app = app(first, "pg");
                Map<String, Object> created = first.createEndpoint(app, endpoint("n", "/n", sourceId, "SELECT 1 AS n"));
                id = (String) created.get("id");
                firstId = (String) created.get("revisionId");
                UUID endpointId = UUID.fromString(id);
                assertRevisionCount(pg, endpointId, 0);
                assertDraftCount(pg, endpointId, 1);

                for (int i = 2; i <= 4; i++) {
                    ObjectNode edit = json.valueToTree(second.getEndpoint(app, id));
                    edit.put("sql", "SELECT " + i + " AS n");
                    second.updateEndpoint(app, id, edit);
                    assertRevisionCount(pg, endpointId, 0);
                    assertDraftCount(pg, endpointId, 1);
                }
                assertEquals("SELECT 4 AS n", first.getEndpoint(app, id).get("sql"));
                RuleException missing = assertThrows(RuleException.class,
                        () -> first.rollback(app, id, json.valueToTree(Map.of("revisionId", firstId,
                                "rowVersion", first.getEndpoint(app, id).get("rowVersion")))));
                assertEquals(404, missing.status);
                assertRevisionCount(pg, endpointId, 0);

                ObjectNode conflict = json.valueToTree(first.getEndpoint(app, id));
                conflict.put("sql", "SELECT 5 AS n");
                Map<String, Object> saved = first.updateEndpoint(app, id, conflict);
                ObjectNode stale = json.valueToTree(saved);
                stale.put("sql", "SELECT 6 AS n");
                stale.put("rowVersion", ((Number) saved.get("rowVersion")).longValue() - 1);
                RuleException version = assertThrows(RuleException.class, () -> second.updateEndpoint(app, id, stale));
                assertEquals(409, version.status);
                assertEquals("SELECT 5 AS n", second.getEndpoint(app, id).get("sql"));
                assertRevisionCount(pg, endpointId, 0);

                String untested = (String) first.getEndpoint(app, id).get("revisionId");
                assertEquals(false, first.publish(app, id, json.valueToTree(Map.of("expectedRevisionId", untested))).get("ok"));
                assertRevisionCount(pg, endpointId, 0);
                assertEquals("passed", first.testEndpoint(app, id, json.createObjectNode()).get("outcome"));
                assertRevisionCount(pg, endpointId, 0);
                assertTrue(count(pg.connection(), "SELECT count(*) FROM ly_test_run WHERE endpoint_id=? AND revision_id IS NULL", endpointId) >= 1);
                try (var connection = pg.connection(); var query = connection.prepareStatement(
                        "SELECT runtime_json::text FROM ly_endpoint_draft_state WHERE endpoint_id=?")) {
                    query.setObject(1, endpointId);
                    try (var rows = query.executeQuery()) {
                        assertTrue(rows.next());
                        JsonNode draft = json.readTree(rows.getString(1));
                        assertFalse(draft.has("testInput"));
                        assertFalse(draft.has("revisionHistory"));
                        assertFalse(draft.has("publishedSnapshot"));
                        assertFalse(rows.next());
                    }
                }

                String tested = (String) first.getEndpoint(app, id).get("revisionId");
                RuleException wrongRevision = assertThrows(RuleException.class,
                        () -> first.publish(app, id, json.valueToTree(Map.of("expectedRevisionId", firstId))));
                assertEquals(409, wrongRevision.status);
                assertRevisionCount(pg, endpointId, 0);

                Map<String, Object> receipt = first.publish(app, id, json.valueToTree(Map.of("expectedRevisionId", tested)));
                assertEquals(true, receipt.get("ok"));
                publishedId = tested;
                assertRevisionCount(pg, endpointId, 1);
                first.publish(app, id, json.valueToTree(Map.of("expectedRevisionId", tested)));
                assertRevisionCount(pg, endpointId, 1);
                assertSnapshotShape(pg, endpointId, "SELECT 5 AS n");

                ObjectNode drift = json.valueToTree(second.getEndpoint(app, id));
                drift.put("sql", "SELECT 8 AS n");
                Map<String, Object> drifted = second.updateEndpoint(app, id, drift);
                second.testEndpoint(app, id, json.createObjectNode());
                assertRevisionCount(pg, endpointId, 1);
                assertEquals(5, json.valueToTree(first.openInvoke("POST", "pg/n", json.createObjectNode())).path("rows").get(0).path("n").asInt());
                assertNotEquals(publishedId, drifted.get("revisionId"));
                RuleException draftRollback = assertThrows(RuleException.class,
                        () -> first.rollback(app, id, json.valueToTree(Map.of("revisionId", drifted.get("revisionId"),
                                "rowVersion", first.getEndpoint(app, id).get("rowVersion")))));
                assertEquals(404, draftRollback.status);

                Map<String, Object> flow = new LinkedHashMap<>();
                flow.put("name", "flow");
                flow.put("path", "/flow");
                flow.put("mode", "workflow");
                flow.put("datasourceId", sourceId);
                flow.put("workflow", Map.of("steps", List.of(Map.of("name", "query", "sql", "SELECT 1 AS id", "output", "one"))));
                flow.put("responseMapping", Map.of("value", Map.of("ref", "/steps/query/data/id")));
                Map<String, Object> flowCreated = first.createEndpoint(app, json.valueToTree(flow));
                String flowId = (String) flowCreated.get("id");
                UUID flowUuid = UUID.fromString(flowId);
                assertRevisionCount(pg, flowUuid, 0);
                Map<String, Object> flowTest = first.testEndpoint(app, flowId, json.createObjectNode());
                assertEquals("passed", flowTest.get("outcome"), String.valueOf(flowTest.get("message")));
                assertEquals(true, first.publish(app, flowId, json.valueToTree(Map.of("expectedRevisionId", flowCreated.get("revisionId")))).get("ok"));
                assertRevisionCount(pg, flowUuid, 1);
                ObjectNode flowEdit = json.valueToTree(first.getEndpoint(app, flowId));
                flowEdit.set("responseMapping", json.valueToTree(Map.of("ok", Map.of("literal", true))));
                first.updateEndpoint(app, flowId, flowEdit);
                assertRevisionCount(pg, flowUuid, 1);
                assertEquals(1, json.valueToTree(second.openInvoke("POST", "pg/flow", json.createObjectNode())).path("value").asInt());
                try (var connection = pg.connection(); var query = connection.prepareStatement(
                        "SELECT workflow_json::text FROM ly_endpoint_revision WHERE endpoint_id=?")) {
                    query.setObject(1, flowUuid);
                    try (var rows = query.executeQuery()) {
                        assertTrue(rows.next());
                        assertTrue(rows.getString(1).contains("SELECT 1 AS id"));
                        assertFalse(rows.next());
                    }
                }

                try (var connection = pg.connection(); var statement = connection.createStatement()) {
                    statement.execute("CREATE SCHEMA tenant");
                }
                source.put("schema", "tenant");
                assertEquals(true, first.testConnection(json.valueToTree(source)).get("ok"));
                source.put("rowVersion", first.getSource(sourceId).get("rowVersion"));
                first.updateSource(sourceId, json.valueToTree(source));
                assertEquals(false, first.publish(app, id).get("ok"));
                assertRevisionCount(pg, endpointId, 1);
                assertEquals(5, json.valueToTree(second.openInvoke("POST", "pg/n", json.createObjectNode())).path("rows").get(0).path("n").asInt());

                first.offline(app, id);
                assertRevisionCount(pg, endpointId, 1);
                assertThrows(RuleException.class, () -> second.openInvoke("POST", "pg/n", json.createObjectNode()));
                assertTrue(second.listRevisions(app, id).stream().anyMatch(row -> publishedId.equals(row.get("revisionId"))));
                Map<String, Object> restored = second.rollback(app, id, json.valueToTree(Map.of("revisionId", publishedId,
                        "rowVersion", second.getEndpoint(app, id).get("rowVersion"))));
                assertRevisionCount(pg, endpointId, 1);
                assertEquals("untested", restored.get("testStatus"));
                assertEquals("SELECT 5 AS n", restored.get("sql"));
                assertNull(second.getEndpoint(app, id).get("publishedRevisionId"));
                assertEquals("passed", second.testEndpoint(app, id, json.createObjectNode()).get("outcome"));
                String republished = (String) second.getEndpoint(app, id).get("revisionId");
                assertEquals(true, second.publish(app, id, json.valueToTree(Map.of("expectedRevisionId", republished))).get("ok"));
                assertRevisionCount(pg, endpointId, 2);
                assertNotEquals(publishedId, republished);

                Map<String, Object> clash = first.createEndpoint(app, endpoint("clash", "/n", sourceId, "SELECT 9 AS n"));
                String clashId = (String) clash.get("id");
                assertEquals("passed", first.testEndpoint(app, clashId, json.createObjectNode()).get("outcome"));
                RuleException routeConflict = assertThrows(RuleException.class, () -> first.publish(app, clashId));
                assertEquals(409, routeConflict.status);
                assertRevisionCount(pg, UUID.fromString(clashId), 0);
                assertEquals(5, json.valueToTree(second.openInvoke("POST", "pg/n", json.createObjectNode())).path("rows").get(0).path("n").asInt());

                Map<String, Object> other = first.createEndpoint(app, endpoint("other", "/other", sourceId, "SELECT 9 AS n"));
                String otherId = (String) other.get("id");
                assertEquals("passed", first.testEndpoint(app, otherId, json.createObjectNode()).get("outcome"));
                try (var connection = pg.connection(); var statement = connection.createStatement()) {
                    statement.execute("CREATE FUNCTION reject_route() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RAISE EXCEPTION ''fixture route failure''; END'");
                    statement.execute("CREATE TRIGGER reject_route BEFORE INSERT ON ly_active_route FOR EACH ROW EXECUTE FUNCTION reject_route()");
                }
                try {
                    assertThrows(IllegalStateException.class, () -> first.publish(app, otherId));
                    assertRevisionCount(pg, UUID.fromString(otherId), 0);
                    assertEquals(false, second.getEndpoint(app, otherId).get("published"));
                    assertEquals(5, json.valueToTree(second.openInvoke("POST", "pg/n", json.createObjectNode())).path("rows").get(0).path("n").asInt());
                } finally {
                    try (var connection = pg.connection(); var statement = connection.createStatement()) {
                        statement.execute("DROP TRIGGER reject_route ON ly_active_route");
                    }
                }
                assertFalse(Files.exists(data.resolve("contract-catalog.json")));
            }
            try (var again = Platform.openPostgres(data, url, "lingye", "fixture-password");
                 var other = Platform.openPostgres(data, url, "lingye", "fixture-password")) {
                assertEquals("SELECT 5 AS n", again.getEndpoint(app, id).get("sql"));
                assertEquals("passed", again.getEndpoint(app, id).get("testStatus"));
                assertEquals("SELECT 5 AS n", other.getEndpoint(app, id).get("sql"));
                assertEquals(2, count(pg.connection(), "SELECT count(*) FROM ly_endpoint_revision WHERE endpoint_id=?", UUID.fromString(id)));
                assertDraftCount(pg, UUID.fromString(id), 1);
            }
        }
    }

    @Test
    void sourceChangeCreatesNewDraftIdentityWithoutDuplicatingPublishedSnapshot(@TempDir Path dir) throws Exception {
        try (var pg = new IsolatedPostgres(dir)) {
            String url = "jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres";
            try (var platform = Platform.openPostgres(dir.resolve("catalog"), url, "lingye", "fixture-password")) {
                ObjectNode source = json.valueToTree(Map.of("name", "pg", "dbType", "postgresql", "host", "127.0.0.1", "port", pg.port,
                        "database", "postgres", "schema", "public", "username", "lingye", "password", "fixture-password"));
                platform.testConnection(source);
                String ds = (String) platform.createSource(source).get("id");
                String app = app(platform, "source");
                String id = (String) platform.createEndpoint(app, endpoint("n", "/n", ds, "SELECT 1 AS n")).get("id");
                platform.testEndpoint(app, id, json.createObjectNode());
                platform.publish(app, id);
                String published = (String) platform.getEndpoint(app, id).get("revisionId");
                try (var connection = pg.connection()) { connection.createStatement().execute("CREATE SCHEMA tenant"); }
                source.put("schema", "tenant");
                platform.testConnection(source);
                source.put("rowVersion", ((Number) platform.getSource(ds).get("rowVersion")).longValue());
                platform.updateSource(ds, source);
                Map<String, Object> draft = platform.getEndpoint(app, id);
                assertNotEquals(published, draft.get("revisionId"), "数据源变更后的新发布配置必须使用新的修订标识");
                assertEquals(published, draft.get("publishedRevisionId"));
                assertRevisionCount(pg, UUID.fromString(id), 1);
                assertEquals("untested", draft.get("testStatus"));
                platform.testEndpoint(app, id, json.createObjectNode());
                assertEquals(true, platform.publish(app, id).get("ok"));
                assertRevisionCount(pg, UUID.fromString(id), 2);
                platform.publish(app, id);
                assertRevisionCount(pg, UUID.fromString(id), 2);
                assertEquals(2, platform.listRevisions(app, id).size());
            }
        }
    }

    private ObjectNode snapshot(String revisionId, String sql, long number, String datasourceId) {
        ObjectNode node = json.createObjectNode();
        node.put("revisionId", revisionId);
        node.put("revisionNumber", number);
        node.put("stamp", "legacy");
        node.put("method", "POST");
        node.put("path", "/n");
        node.put("contentType", "application/json");
        node.put("datasourceId", datasourceId);
        node.put("sql", sql);
        node.putArray("params");
        node.put("timeoutSec", 5);
        node.put("maxReturnRows", 1000);
        node.put("maxAffectedRows", 1);
        node.put("responseShape", "rows");
        node.put("responseTemplate", "");
        node.put("successCode", "0000");
        node.put("successMessage", "成功");
        node.put("failureCode", "9999");
        node.put("failureMessage", "失败");
        node.put("jsonExample", "");
        return node;
    }

    private void assertRevisionCount(IsolatedPostgres pg, UUID endpointId, int expected) throws Exception {
        assertEquals(expected, count(pg.connection(), "SELECT count(*) FROM ly_endpoint_revision WHERE endpoint_id=?", endpointId));
    }

    private void assertDraftCount(IsolatedPostgres pg, UUID endpointId, int expected) throws Exception {
        assertEquals(expected, count(pg.connection(), "SELECT count(*) FROM ly_endpoint_draft_state WHERE endpoint_id=?", endpointId));
    }

    private void assertSnapshotShape(IsolatedPostgres pg, UUID endpointId, String sql) throws Exception {
        try (var connection = pg.connection(); var query = connection.prepareStatement(
                "SELECT sql_text, runtime_json::text, path_mode, success_http_status FROM ly_endpoint_revision WHERE endpoint_id=?")) {
            query.setObject(1, endpointId);
            try (var rows = query.executeQuery()) {
                assertTrue(rows.next());
                assertEquals(sql, rows.getString(1));
                JsonNode runtime = json.readTree(rows.getString(2));
                assertFalse(runtime.has("revisionHistory"));
                assertFalse(runtime.has("publishedSnapshot"));
                assertFalse(runtime.has("testInput"));
                assertEquals(sql, runtime.path("sql").asString());
                assertEquals("prefixed", rows.getString(3));
                assertEquals(200, rows.getInt(4));
                assertFalse(rows.next());
            }
        }
    }
}
