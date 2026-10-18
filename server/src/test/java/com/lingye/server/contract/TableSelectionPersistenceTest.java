package com.lingye.server.contract;

import com.lingye.server.RuleException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

class TableSelectionPersistenceTest {
    final ObjectMapper json = new ObjectMapper();
    @TempDir Path dir;

    ObjectNode selections(String... names) {
        ObjectNode body = json.createObjectNode();
        var array = body.putArray("selectedTables");
        for (String name : names) array.addObject().put("schema", "public").put("name", name);
        return body;
    }

    @Test void selectedTablesSurviveReopenAndDoNotChangeRuntimeRevision() throws Exception {
        var fixture = new PublishOnlySnapshotTest();
        String app, endpoint;
        try (var platform = fixture.filePlatform(dir)) {
            app = fixture.app(platform, "tables");
            String ds = fixture.source(platform);
            var body = fixture.endpoint("query", "/query", ds, "SELECT 1 AS n");
            body.set("selectedTables", selections("ids_order", "ids_order", "co_order").get("selectedTables"));
            var created = platform.createEndpoint(app, body);
            endpoint = (String) created.get("id");
            var selected = json.valueToTree(created).path("selectedTables");
            assertEquals(2, selected.size());
            var edit = (ObjectNode) json.valueToTree(created);
            edit.set("selectedTables", selections("co_order").get("selectedTables"));
            var updated = platform.updateEndpoint(app, endpoint, edit);
            assertEquals(created.get("revisionId"), updated.get("revisionId"));
            assertEquals(created.get("revisionNumber"), updated.get("revisionNumber"));
            assertEquals("co_order", json.valueToTree(updated).path("selectedTables").get(0).path("name").asString());
            var oldClient = fixture.endpoint("query", "/query", ds, "SELECT 1 AS n").put("rowVersion", ((Number)updated.get("rowVersion")).longValue());
            assertEquals(1, json.valueToTree(platform.updateEndpoint(app, endpoint, oldClient)).path("selectedTables").size());
        }
        try (var reopened = fixture.filePlatform(dir)) {
            assertEquals("co_order", json.valueToTree(reopened.getEndpoint(app, endpoint)).path("selectedTables").get(0).path("name").asString());
        }
    }

    @Test void sourceChangeClearsSelectionsAndInvalidSelectionDoesNotSave() throws Exception {
        var fixture = new PublishOnlySnapshotTest();
        try (var platform = fixture.filePlatform(dir)) {
            String app = fixture.app(platform, "tables");
            String ds = fixture.source(platform);
            var body = fixture.endpoint("query", "/query", ds, "SELECT 1 AS n");
            body.set("selectedTables", selections("ids_order").get("selectedTables"));
            var created = platform.createEndpoint(app, body);
            String id = (String) created.get("id");
            var invalid = (ObjectNode) json.valueToTree(created);
            invalid.put("selectedTables", "oops");
            assertEquals(400, assertThrows(RuleException.class, () -> platform.updateEndpoint(app, id, invalid)).status);
            assertEquals(1, json.valueToTree(platform.getEndpoint(app, id)).path("selectedTables").size());
            var change = fixture.endpoint("query", "/query", null, "SELECT 1 AS n");
            change.putNull("datasourceId");
            change.put("rowVersion", ((Number)created.get("rowVersion")).longValue());
            assertEquals(0, json.valueToTree(platform.updateEndpoint(app, id, change)).path("selectedTables").size());
        }
    }

    @Test void selectionsDoNotInvalidatePassedProofOrChangePublishedContract() throws Exception {
        var fixture = new PublishOnlySnapshotTest();
        try (var platform = fixture.filePlatform(dir)) {
            String app = fixture.app(platform, "tables");
            String ds = fixture.source(platform);
            var created = platform.createEndpoint(app, fixture.endpoint("query", "/query", ds, "SELECT 1 AS n"));
            String id = (String) created.get("id");
            platform.testEndpoint(app, id, json.createObjectNode());
            assertEquals(true, platform.publish(app, id).get("ok"));
            var before = json.valueToTree(platform.getEndpoint(app, id));
            var edit = (ObjectNode) before.deepCopy();
            edit.set("selectedTables", selections("ids_order").get("selectedTables"));
            var after = json.valueToTree(platform.updateEndpoint(app, id, edit));
            assertEquals(before.path("revisionId"), after.path("revisionId"));
            assertEquals(before.path("publishedContract"), after.path("publishedContract"));
            assertEquals("passed", after.path("testStatus").asString());
            assertTrue(after.path("testCurrent").asBoolean());
            assertFalse(after.path("draftDiffersFromPublished").asBoolean());
            assertFalse(after.path("publishedContract").has("selectedTables"));
        }
    }
}
