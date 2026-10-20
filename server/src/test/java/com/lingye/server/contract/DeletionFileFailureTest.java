package com.lingye.server.contract;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

/** Failed deletion must not disappear from the live catalog or a later unrelated save. */
class DeletionFileFailureTest {
    final ObjectMapper json = new ObjectMapper();
    final PublishOnlySnapshotTest fixture = new PublishOnlySnapshotTest();
    @TempDir Path dir;

    @Test void endpointDeleteFailureRestoresItsPositionPublishedStateAndAudit() throws Exception {
        String app, target;
        List<Map<String, Object>> before;
        try (var p = fixture.filePlatform(dir)) {
            app = fixture.app(p, "delete_endpoint");
            String source = fixture.source(p);
            target = (String) p.createEndpoint(app, fixture.endpoint("first", "/first", source, "SELECT 1 AS n")).get("id");
            p.createEndpoint(app, fixture.endpoint("second", "/second", source, "SELECT 1 AS n"));
            p.testEndpoint(app, target, json.createObjectNode());
            assertTrue((Boolean) p.publish(app, target).get("ok"));
            before = p.listEndpoints(app);
            var targetBefore = p.getEndpoint(app, target);
            String auditBefore = Files.readString(dir.resolve("audit.log"));
            withBrokenCatalog(() -> {
                assertThrows(IllegalStateException.class, () -> p.deleteEndpoint(app, target));
                assertEquals(before, p.listEndpoints(app));
                assertEquals(targetBefore, p.getEndpoint(app, target));
                assertEquals(auditBefore, Files.readString(dir.resolve("audit.log")));
            });
            p.updateApp(app, ((ObjectNode) json.valueToTree(p.getApp(app))).put("name", "unrelated"));
        }
        try (var p = fixture.filePlatform(dir)) {
            assertEquals(before, p.listEndpoints(app));
            assertEquals(target, p.getEndpoint(app, target).get("id"));
        }
    }

    @Test void emptyAppDeleteFailureRestoresAssetsOrderAndAuditAndPreservesOtherEndpoints() throws Exception {
        String app, other;
        List<Map<String, Object>> appsBefore, endpointsBefore;
        tools.jackson.databind.JsonNode assetsBefore;
        try (var p = fixture.filePlatform(dir)) {
            app = fixture.app(p, "delete_app");
            other = fixture.app(p, "keep_app");
            String source = fixture.source(p);
            // Only an application without endpoints may reach the deletion persistence step.
            p.createEndpoint(other, fixture.endpoint("one", "/one", source, "SELECT 1 AS n"));
            p.createEndpoint(other, fixture.endpoint("two", "/two", source, "SELECT 1 AS n"));
            p.createSqlAsset(app, json.valueToTree(Map.of("name", "lookup", "code", "lookup", "datasourceId", source,
                    "sql", "SELECT 1 AS n", "params", List.of())));
            appsBefore = p.listApps();
            endpointsBefore = p.listEndpoints(other);
            assertTrue(p.listEndpoints(app).isEmpty());
            assetsBefore = json.valueToTree(p.listSqlAssets(app));
            String auditBefore = Files.readString(dir.resolve("audit.log"));
            withBrokenCatalog(() -> {
                assertThrows(IllegalStateException.class, () -> p.deleteApp(app));
                assertEquals(appsBefore, p.listApps());
                assertTrue(p.listEndpoints(app).isEmpty());
                assertEquals(endpointsBefore, p.listEndpoints(other));
                assertEquals(assetsBefore, json.valueToTree(p.listSqlAssets(app)));
                assertEquals(auditBefore, Files.readString(dir.resolve("audit.log")));
            });
            p.updateApp(other, ((ObjectNode) json.valueToTree(p.getApp(other))).put("name", "unrelated"));
        }
        try (var p = fixture.filePlatform(dir)) {
            assertEquals(app, p.listApps().getFirst().get("id"));
            assertTrue(p.listEndpoints(app).isEmpty());
            assertEquals(endpointsBefore, p.listEndpoints(other));
            assertEquals(assetsBefore, json.valueToTree(p.listSqlAssets(app)));
        }
    }

    private void withBrokenCatalog(CheckedAction action) throws Exception {
        Path catalog = dir.resolve("contract-catalog.json"), backup = dir.resolve("catalog-backup.json");
        Files.move(catalog, backup);
        Files.createDirectory(catalog);
        try { action.run(); }
        finally { Files.delete(catalog); Files.move(backup, catalog); }
    }

    @FunctionalInterface interface CheckedAction { void run() throws Exception; }
}
