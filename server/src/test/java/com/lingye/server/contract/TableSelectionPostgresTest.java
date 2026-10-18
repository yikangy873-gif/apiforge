package com.lingye.server.contract;

import com.lingye.server.support.IsolatedPostgres;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

/** Real PostgreSQL catalog coverage: editor table context never changes executable configuration. */
class TableSelectionPostgresTest {
    private final ObjectMapper json = new ObjectMapper();
    private final PublishOnlySnapshotTest fixture = new PublishOnlySnapshotTest();

    @Test
    void selectedTablesPersistAcrossPostgresReopenWithoutChangingRevisionFingerprintOrProof(@TempDir Path dir) throws Exception {
        try (IsolatedPostgres pg = new IsolatedPostgres(dir.resolve("cluster"))) {
            String url = "jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres";
            Path data = dir.resolve("catalog");
            String app, id;
            JsonNode published;
            DraftIdentity before;
            ArrayNode expected = tables("co_order", "ids_order");
            try (Platform platform = Platform.openPostgres(data, url, "lingye", "fixture-password")) {
                app = fixture.app(platform, "pg_tables");
                String source = source(platform, pg.port, "main");
                ObjectNode body = fixture.endpoint("query", "/query", source, "SELECT 1 AS n");
                body.set("selectedTables", tables("ids_order", "ids_order"));
                var created = platform.createEndpoint(app, body);
                id = (String) created.get("id");
                assertEquals(1, json.valueToTree(created).path("selectedTables").size());
                assertEquals("passed", platform.testEndpoint(app, id, json.createObjectNode()).get("outcome"));
                assertEquals(true, platform.publish(app, id).get("ok"));
                JsonNode current = json.valueToTree(platform.getEndpoint(app, id));
                published = current.path("publishedContract").deepCopy();
                before = draftIdentity(pg, id);
                ObjectNode edit = (ObjectNode) current.deepCopy();
                edit.set("selectedTables", expected.deepCopy());
                JsonNode updated = json.valueToTree(platform.updateEndpoint(app, id, edit));
                assertEquals(current.path("revisionId"), updated.path("revisionId"));
                assertEquals(current.path("revisionNumber"), updated.path("revisionNumber"));
                assertEquals(published, updated.path("publishedContract"));
                assertFalse(updated.path("publishedContract").has("selectedTables"));
                assertEquals("passed", updated.path("testStatus").asString());
                assertTrue(updated.path("testCurrent").asBoolean());
                assertFalse(updated.path("draftDiffersFromPublished").asBoolean());
                assertEquals(before, draftIdentity(pg, id));
                assertEquals(expected, storedSelections(pg, id));
                assertEquals(true, platform.publish(app, id).get("ok"), "selection-only edits must preserve publish eligibility");
                assertEquals(before, draftIdentity(pg, id));
                assertEquals(1, json.valueToTree(platform.openInvoke("POST", "pg_tables/query", json.createObjectNode())).path("rows").get(0).path("n").asInt());
            }
            try (Platform reopened = Platform.openPostgres(data, url, "lingye", "fixture-password")) {
                JsonNode restored = json.valueToTree(reopened.getEndpoint(app, id));
                assertEquals(expected, restored.path("selectedTables"));
                assertEquals(published, restored.path("publishedContract"));
                assertEquals("passed", restored.path("testStatus").asString());
                assertTrue(restored.path("testCurrent").asBoolean());
                assertEquals(before, draftIdentity(pg, id));
                // Older clients that omit the editor field must preserve the saved context too.
                ObjectNode oldClient = (ObjectNode) restored.deepCopy();
                oldClient.remove("selectedTables");
                assertEquals(expected, json.valueToTree(reopened.updateEndpoint(app, id, oldClient)).path("selectedTables"));
                assertEquals(before, draftIdentity(pg, id));
            }
        }
    }

    @Test
    void rollbackToDifferentDataSourceClearsStaleTableSelectionsAndPersistsThatCleanup(@TempDir Path dir) throws Exception {
        try (IsolatedPostgres pg = new IsolatedPostgres(dir.resolve("cluster"))) {
            String url = "jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres";
            Path data = dir.resolve("catalog");
            String app, id, originalSource;
            JsonNode published;
            try (Platform platform = Platform.openPostgres(data, url, "lingye", "fixture-password")) {
                app = fixture.app(platform, "pg_rollback_tables");
                originalSource = source(platform, pg.port, "original");
                String otherSource = source(platform, pg.port, "other");
                var created = platform.createEndpoint(app, fixture.endpoint("query", "/query", originalSource, "SELECT 1 AS n"));
                id = (String) created.get("id");
                platform.testEndpoint(app, id, json.createObjectNode());
                assertEquals(true, platform.publish(app, id).get("ok"));
                JsonNode current = json.valueToTree(platform.getEndpoint(app, id));
                String publishedRevision = current.path("publishedRevisionId").asString();
                published = current.path("publishedContract").deepCopy();
                ObjectNode edit = (ObjectNode) current.deepCopy();
                edit.put("datasourceId", otherSource);
                edit.set("selectedTables", tables("other_source_only"));
                assertEquals(1, json.valueToTree(platform.updateEndpoint(app, id, edit)).path("selectedTables").size());
                JsonNode rolled = json.valueToTree(platform.rollback(app, id, json.valueToTree(Map.of("revisionId", publishedRevision, "rowVersion", platform.getEndpoint(app,id).get("rowVersion")))));
                assertEquals(originalSource, rolled.path("datasourceId").asString());
                assertTrue(rolled.path("selectedTables").isEmpty(), "table selections from the previous data source cannot survive rollback");
                assertEquals(published, rolled.path("publishedContract"));
                assertEquals("untested", rolled.path("testStatus").asString());
                assertTrue(storedSelections(pg, id).isEmpty());
                assertEquals(1, json.valueToTree(platform.openInvoke("POST", "pg_rollback_tables/query", json.createObjectNode())).path("rows").get(0).path("n").asInt());
            }
            try (Platform reopened = Platform.openPostgres(data, url, "lingye", "fixture-password")) {
                JsonNode restored = json.valueToTree(reopened.getEndpoint(app, id));
                assertEquals(originalSource, restored.path("datasourceId").asString());
                assertTrue(restored.path("selectedTables").isEmpty());
                assertEquals(published, restored.path("publishedContract"));
            }
        }
    }

    private String source(Platform platform, int port, String name) {
        JsonNode body = json.valueToTree(Map.of("name", name, "dbType", "postgresql", "host", "127.0.0.1", "port", port,
                "database", "postgres", "schema", "public", "username", "lingye", "password", "fixture-password"));
        assertEquals(true, platform.testConnection(body).get("ok"));
        return (String) platform.createSource(body).get("id");
    }
    private ArrayNode tables(String... names) {
        ArrayNode values = json.createArrayNode();
        for (String name : names) values.addObject().put("schema", "public").put("name", name);
        return values;
    }
    private DraftIdentity draftIdentity(IsolatedPostgres pg, String endpoint) throws Exception {
        try (Connection connection = pg.connection(); var query = connection.prepareStatement("SELECT revision_id::text, revision_no, config_fingerprint FROM ly_endpoint_draft_state WHERE endpoint_id=?")) {
            query.setObject(1, UUID.fromString(endpoint));
            try (var rows = query.executeQuery()) {
                assertTrue(rows.next());
                return new DraftIdentity(rows.getString(1), rows.getLong(2), rows.getString(3));
            }
        }
    }
    private JsonNode storedSelections(IsolatedPostgres pg, String endpoint) throws Exception {
        try (Connection connection = pg.connection(); var query = connection.prepareStatement("SELECT runtime_json->'selectedTables' FROM ly_endpoint WHERE id=?")) {
            query.setObject(1, UUID.fromString(endpoint));
            try (var rows = query.executeQuery()) {
                assertTrue(rows.next());
                return json.readTree(rows.getString(1));
            }
        }
    }
    private record DraftIdentity(String revision, long revisionNumber, String fingerprint) {}
}
