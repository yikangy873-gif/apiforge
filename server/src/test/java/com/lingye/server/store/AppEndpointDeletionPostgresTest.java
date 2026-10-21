package com.lingye.server.store;

import com.lingye.server.RuleException;
import com.lingye.server.bootstrap.LingyeApplication;
import com.lingye.server.contract.ContractServer;
import com.lingye.server.contract.Platform;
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
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.config.SingletonBeanRegistry;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

/** Real catalog and business SQL use only the fresh random-port cluster owned by each test. */
class AppEndpointDeletionPostgresTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String QUERY = "SELECT id, label FROM deletion_business ORDER BY id";
    @TempDir Path dir;

    @Test void jdkEndpointDeleteRemovesPublishedConfigAndRetainsHistoryLogsAcrossReopen() throws Exception {
        endpointDelete(false);
    }

    @Test void bootEndpointDeleteRemovesPublishedConfigAndRetainsHistoryLogsAcrossReopen() throws Exception {
        endpointDelete(true);
    }

    @Test void jdkAppDeleteRequiresEmptyAppAndPreservesSharedDataAcrossReopen() throws Exception {
        appDelete(false);
    }

    @Test void bootAppDeleteRequiresEmptyAppAndPreservesSharedDataAcrossReopen() throws Exception {
        appDelete(true);
    }

    private void endpointDelete(boolean boot) throws Exception {
        try (var pg = new IsolatedPostgres(dir)) {
            Fixture f = new Fixture(pg, boot);
            try (f) {
                f.assertWrongTargetsCannotDelete();
                // DELETE intentionally has no rowVersion/CAS body, including an edited v2 endpoint.
                f.noContent(f.endpointPath(f.app, f.endpoint));
                f.response("DELETE", f.endpointPath(f.app, f.endpoint), 404);
                f.response("GET", f.endpointPath(f.app, f.endpoint), 404);
                f.response("GET", f.endpointPath(f.app, f.endpoint) + "/revisions", 404);
                for (String revision : f.revisions) {
                    f.response("GET", f.endpointPath(f.app, f.endpoint) + "/revisions/" + revision, 404);
                }
                f.assertRouteRemoved("/api/open/delete_me/query");
                f.assertEndpointRowsGone(f.endpoint);
                assertEquals(1, f.platform.listEndpoints(f.app).size());
                assertEquals(f.sibling, f.platform.listEndpoints(f.app).getFirst().get("id"));
                assertEquals(f.assetBefore, f.platform.getSqlAsset(f.app, f.asset));
                f.assertAssetReferencesPresent();
                f.assertLogs(f.platform);
                f.assertHttpLogs();
                f.assertUnrelated(f.platform);
            }
            try (Platform reopened = f.open()) {
                assertEquals(404, assertThrows(RuleException.class, () -> reopened.getEndpoint(f.app, f.endpoint)).status);
                assertFalse(reopened.hasPublishedRoute("POST", "/api/open/delete_me/query"));
                assertTrue(reopened.hasPublishedRoute("POST", "/api/open/delete_me/second"));
                assertEquals(1, reopened.listEndpoints(f.app).size());
                assertEquals(f.assetBefore, reopened.getSqlAsset(f.app, f.asset));
                f.assertAssetReferencesPresent();
                f.assertEndpointRowsGone(f.endpoint);
                f.assertLogs(reopened);
                f.assertUnrelated(reopened);
            }
        }
    }

    private void appDelete(boolean boot) throws Exception {
        try (var pg = new IsolatedPostgres(dir)) {
            Fixture f = new Fixture(pg, boot);
            try (f) {
                f.assertWrongTargetsCannotDelete();
                f.assertAssetReferencesPresent();
                // An application with configured interfaces must be emptied first.
                JsonNode blocked = JSON.readTree(f.response("DELETE", "/api/apps/" + f.app, 409).body());
                JsonNode blockedDetails = blocked.has("endpointCount") ? blocked : blocked.path("details");
                assertEquals(2, blockedDetails.path("endpointCount").asInt(), blocked.toString());
                assertEquals(2, f.platform.listEndpoints(f.app).size());
                assertTrue(f.platform.hasPublishedRoute("POST", "/api/open/delete_me/query"));
                f.noContent(f.endpointPath(f.app, f.endpoint));
                f.noContent(f.endpointPath(f.app, f.sibling));
                f.noContent("/api/apps/" + f.app);
                f.response("DELETE", "/api/apps/" + f.app, 404);
                f.response("GET", "/api/apps/" + f.app, 404);
                f.response("GET", "/api/apps/" + f.app + "/endpoints", 404);
                f.response("GET", "/api/apps/" + f.app + "/sql-assets/" + f.asset, 404);
                for (String endpoint : List.of(f.endpoint, f.sibling)) {
                    f.response("GET", f.endpointPath(f.app, endpoint), 404);
                    f.response("GET", f.endpointPath(f.app, endpoint) + "/revisions", 404);
                    f.assertEndpointRowsGone(endpoint);
                }
                f.assertRouteRemoved("/api/open/delete_me/query");
                f.assertRouteRemoved("/api/open/delete_me/second");
                f.assertAppRowsGone();
                f.assertLogs(f.platform);
                f.assertHttpLogs();
                f.assertUnrelated(f.platform);
            }
            try (Platform reopened = f.open()) {
                assertEquals(404, assertThrows(RuleException.class, () -> reopened.getApp(f.app)).status);
                assertEquals(404, assertThrows(RuleException.class, () -> reopened.getSqlAsset(f.app, f.asset)).status);
                assertFalse(reopened.hasPublishedRoute("POST", "/api/open/delete_me/query"));
                assertFalse(reopened.hasPublishedRoute("POST", "/api/open/delete_me/second"));
                f.assertAppRowsGone();
                f.assertEndpointRowsGone(f.endpoint);
                f.assertEndpointRowsGone(f.sibling);
                f.assertLogs(reopened);
                f.assertUnrelated(reopened);
            }
        }
    }

    private final class Fixture implements AutoCloseable {
        final IsolatedPostgres pg;
        final Path data = dir.resolve("catalog");
        final Platform platform;
        final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        ContractServer jdk;
        ConfigurableApplicationContext boot;
        int port;
        String app, otherApp, source, endpoint, sibling, otherEndpoint, asset, otherAsset;
        List<String> revisions;
        JsonNode assetBefore, otherAppBefore, otherEndpointBefore, otherAssetBefore, sourceBefore, logsBefore;

        Fixture(IsolatedPostgres pg, boolean useBoot) throws Exception {
            this.pg = pg;
            platform = open();
            try {
                try (var connection = pg.connection(); var statement = connection.createStatement()) {
                    statement.execute("CREATE TABLE deletion_business(id integer PRIMARY KEY, label text NOT NULL)");
                    statement.execute("INSERT INTO deletion_business VALUES (1, 'keep-one'), (2, 'keep-two')");
                }
                app = createApp("delete_me");
                otherApp = createApp("keep_me");
                ObjectNode config = JSON.valueToTree(Map.of("name", "shared-fixture", "host", "127.0.0.1", "port", pg.port,
                        "database", "postgres", "schema", "public", "username", "lingye", "password", "fixture-password"));
                assertEquals(true, platform.testConnection(config).get("ok"));
                source = (String) platform.createSource(config).get("id");
                ObjectNode assetConfig = JSON.createObjectNode().put("name", "lookup").put("code", "lookup")
                        .put("datasourceId", source).put("sql", QUERY);
                assetConfig.putArray("params");
                asset = platform.createSqlAsset(app, assetConfig).path("id").asString();
                platform.updateSqlAsset(app, asset, assetConfig.deepCopy().put("rowVersion", 1)
                        .put("sql", "SELECT id, label FROM deletion_business WHERE id=1"));
                otherAsset = platform.createSqlAsset(otherApp, assetConfig).path("id").asString();
                endpoint = publish(app, "query", "/query");
                ObjectNode edited = JSON.valueToTree(platform.getEndpoint(app, endpoint));
                edited.put("sql", "SELECT id, label FROM deletion_business WHERE id=1");
                platform.updateEndpoint(app, endpoint, edited);
                publishExisting(app, endpoint);
                sibling = publishAssetSibling();
                otherEndpoint = publish(otherApp, "retained", "/retained");
                revisions = platform.listRevisions(app, endpoint).stream().map(row -> (String) row.get("revisionId")).toList();
                assertEquals(2, revisions.size(), "the deletion fixture must contain real published history");
                assertEquals(2, count("ly_endpoint_revision", "endpoint_id", uuid(endpoint)));
                assertEquals(2, count("ly_sql_asset_revision", "asset_id", asset));
                assertAssetReferencesPresent();
                if (useBoot) startBoot();
                else { jdk = new ContractServer(platform); port = jdk.start(0); }
                response("POST", "/api/open/delete_me/query", 200);
                response("POST", "/api/open/delete_me/second", 200);
                assetBefore = platform.getSqlAsset(app, asset);
                otherAppBefore = JSON.valueToTree(platform.getApp(otherApp));
                otherEndpointBefore = endpointIdentity(platform);
                otherAssetBefore = platform.getSqlAsset(otherApp, otherAsset);
                sourceBefore = sourceIdentity(platform);
                logsBefore = awaitDurableLogItems();
            } catch (Exception | Error failure) {
                close();
                throw failure;
            }
        }

        Platform open() {
            // Every reopen creates an independent repository against this test's owned cluster.
            return Platform.openPostgres(data, "jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres", "lingye", "fixture-password");
        }

        void startBoot() {
            SpringApplication application = new SpringApplication(LingyeApplication.class);
            application.addInitializers(context -> {
                if (!(context instanceof GenericApplicationContext generic)) throw new IllegalStateException("Expected generic Boot context");
                generic.addBeanFactoryPostProcessor(factory -> {
                    if (factory instanceof BeanDefinitionRegistry registry && registry.containsBeanDefinition("platform")) registry.removeBeanDefinition("platform");
                    ((SingletonBeanRegistry) factory).registerSingleton("platform", platform);
                });
            });
            boot = application.run("--server.port=0", "--server.address=127.0.0.1", "--spring.main.banner-mode=off",
                    "--lingye.data=" + data.toAbsolutePath(),
                    "--spring.datasource.url=jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres",
                    "--spring.datasource.username=lingye", "--spring.datasource.password=fixture-password", "--spring.flyway.enabled=false");
            assertSame(platform, boot.getBean(Platform.class), "Boot must use the real PostgreSQL Platform");
            port = ((WebServerApplicationContext) boot).getWebServer().getPort();
        }

        String createApp(String code) {
            return (String) platform.createApp(JSON.createObjectNode().put("name", code).put("code", code)).get("id");
        }

        String publish(String appId, String name, String path) {
            ObjectNode config = JSON.createObjectNode().put("name", name).put("method", "POST").put("path", path)
                    .put("datasourceId", source).put("sql", QUERY).put("responseEncoding", "structured");
            config.putArray("params");
            String id = (String) platform.createEndpoint(appId, config).get("id");
            publishExisting(appId, id);
            return id;
        }

        String publishAssetSibling() {
            ObjectNode config = JSON.createObjectNode().put("name", "second").put("method", "POST").put("path", "/second")
                    .put("datasourceId", source).put("mode", "workflow").put("responseEncoding", "structured");
            config.set("workflow", JSON.valueToTree(Map.of("schemaVersion", 1, "steps", List.of(Map.of(
                    "name", "lookup", "type", "sql", "sqlAssetCode", "lookup", "sqlRevision", 1, "output", "many")))));
            config.set("responseMapping", JSON.valueToTree(Map.of("rows", Map.of("ref", "/steps/lookup/data"))));
            String id = (String) platform.createEndpoint(app, config).get("id");
            publishExisting(app, id);
            return id;
        }

        void publishExisting(String appId, String id) {
            Map<String, Object> tested = platform.testEndpoint(appId, id, JSON.createObjectNode());
            assertEquals("passed", tested.get("outcome"), tested.toString());
            String revision = (String) platform.getEndpoint(appId, id).get("revisionId");
            assertEquals(true, platform.publish(appId, id, JSON.createObjectNode().put("expectedRevisionId", revision)).get("ok"));
        }

        String endpointPath(String appId, String id) { return "/api/apps/" + appId + "/endpoints/" + id; }

        HttpResponse<String> response(String method, String path, int expected) throws Exception {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json");
            request.method(method, method.equals("POST") ? HttpRequest.BodyPublishers.ofString("{}") : HttpRequest.BodyPublishers.noBody());
            HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(expected, response.statusCode(), method + " " + path + " " + response.body());
            return response;
        }

        void noContent(String path) throws Exception {
            assertEquals("", response("DELETE", path, 204).body(), "successful DELETE has an empty body");
        }

        void assertRouteRemoved(String path) throws Exception {
            assertFalse(platform.hasPublishedRoute("POST", path));
            // Public invocation retains its existing 400 contract for an unknown route.
            JsonNode error = JSON.readTree(response("POST", path, 400).body());
            assertEquals("VALIDATION", error.path("code").asString());
            assertEquals("没有这个接口", error.path("message").asString());
        }

        void assertWrongTargetsCannotDelete() throws Exception {
            response("DELETE", endpointPath(otherApp, endpoint), 404);
            response("DELETE", endpointPath(UUID.randomUUID().toString(), endpoint), 404);
            response("DELETE", endpointPath(app, UUID.randomUUID().toString()), 404);
            response("DELETE", "/api/apps/" + UUID.randomUUID(), 404);
            assertEquals(endpoint, platform.getEndpoint(app, endpoint).get("id"));
            assertEquals(2, platform.listEndpoints(app).size());
            assertTrue(platform.hasPublishedRoute("POST", "/api/open/delete_me/query"));
        }

        void assertEndpointRowsGone(String id) throws Exception {
            assertEquals(0, count("ly_endpoint", "id", uuid(id)));
            for (String table : List.of("ly_active_route", "ly_release", "ly_endpoint_draft_state", "ly_endpoint_draft",
                    "ly_endpoint_revision", "ly_test_run", "ly_endpoint_sql_ref")) {
                assertEquals(0, count(table, "endpoint_id", uuid(id)), table + " retained deleted endpoint config");
            }
        }

        void assertAssetReferencesPresent() throws Exception {
            assertTrue(count("ly_endpoint_sql_ref", "endpoint_id", uuid(sibling)) > 0,
                    "the sibling fixture must have real asset-backed endpoint references");
            assertTrue(count("ly_endpoint_sql_ref", "asset_id", asset) > 0,
                    "the asset fixture must be referenced before cascade deletion");
        }

        void assertAppRowsGone() throws Exception {
            assertEquals(0, count("ly_app", "id", uuid(app)));
            assertEquals(0, count("ly_endpoint", "app_id", uuid(app)));
            assertEquals(0, count("ly_sql_asset", "id", asset));
            assertEquals(0, count("ly_sql_asset_revision", "asset_id", asset));
            assertEquals(0, count("ly_endpoint_sql_ref", "asset_id", asset));
        }

        JsonNode sourceIdentity(Platform current) {
            ObjectNode view = JSON.valueToTree(current.getSource(source));
            view.remove("references");
            return view;
        }

        JsonNode endpointIdentity(Platform current) {
            ObjectNode view = JSON.valueToTree(current.getEndpoint(otherApp, otherEndpoint));
            // The ephemeral HTTP port is transport state, not saved configuration.
            view.remove("callUrl");
            view.remove("callUrls");
            return view;
        }

        void assertUnrelated(Platform current) throws Exception {
            assertEquals(otherAppBefore, JSON.valueToTree(current.getApp(otherApp)));
            assertEquals(otherEndpointBefore, endpointIdentity(current));
            assertEquals(otherAssetBefore, current.getSqlAsset(otherApp, otherAsset));
            assertEquals(sourceBefore, sourceIdentity(current));
            assertEquals(1, current.listSources().size());
            assertEquals(1, count("ly_datasource", "id", uuid(source)));
            assertEquals(1, count("ly_datasource_revision", "datasource_id", uuid(source)));
            assertEquals(1, count("ly_sql_asset_revision", "asset_id", otherAsset));
            assertTrue(current.hasPublishedRoute("POST", "/api/open/keep_me/retained"));
            List<List<Object>> actual = new ArrayList<>();
            try (var connection = pg.connection(); var statement = connection.createStatement();
                    var rows = statement.executeQuery("SELECT id, label FROM deletion_business ORDER BY id")) {
                while (rows.next()) actual.add(List.of(rows.getInt(1), rows.getString(2)));
            }
            assertEquals(List.of(List.of(1, "keep-one"), List.of(2, "keep-two")), actual, "config deletion must not write business rows");
        }

        JsonNode logPage(Platform current) {
            return JSON.valueToTree(current.listCallLogs(app, null, "success", "20", "0"));
        }

        JsonNode awaitDurableLogItems() throws InterruptedException {
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            JsonNode page;
            do {
                page = logPage(platform);
                boolean ready = page.path("total").asInt() == 2 && page.path("items").size() == 2
                        && page.path("persistence").path("durable").asBoolean();
                for (JsonNode item : page.path("items")) ready &= item.path("durable").asBoolean();
                if (ready) return page.path("items");
                Thread.sleep(20);
            } while (System.nanoTime() < deadline);
            fail("the two baseline call logs did not become durable within 5 seconds: " + page);
            return null;
        }

        void assertDurablePage(JsonNode page, int expected) {
            assertEquals(expected, page.path("total").asInt());
            assertEquals(expected, page.path("items").size());
            assertTrue(page.path("persistence").path("durable").asBoolean(), page.toString());
            for (JsonNode item : page.path("items")) assertTrue(item.path("durable").asBoolean(), item.toString());
        }

        void assertLogs(Platform current) {
            JsonNode global = logPage(current);
            assertDurablePage(global, 2);
            assertEquals(logsBefore, global.path("items"), "historical identity and response payloads survive config deletion/reopen");
            Map<String, Object> single = current.listCalls(app, endpoint, 20, 0);
            assertEquals(1, single.get("total"));
            assertDurablePage(JSON.valueToTree(single), 1);
            JsonNode entry = JSON.valueToTree(single.get("items")).get(0);
            assertEquals("delete_me", entry.path("appName").asString());
            assertEquals("query", entry.path("endpointName").asString());
            assertEquals("/api/open/delete_me/query", entry.path("path").asString());
            assertEquals("published", entry.path("source").asString());
            assertFalse(entry.path("test").asBoolean());
            assertTrue(revisions.contains(entry.path("revisionId").asString()));
        }

        void assertHttpLogs() throws Exception {
            JsonNode global = JSON.readTree(response("GET", "/api/admin/call-logs?appId=" + app, 200).body());
            assertDurablePage(global, 2);
            assertEquals(logsBefore, global.path("items"));
            JsonNode endpointLogs = JSON.readTree(response("GET", "/api/admin/call-logs?appId=" + app + "&endpointId=" + endpoint, 200).body());
            assertDurablePage(endpointLogs, 1);
        }

        long count(String table, String column, Object id) throws Exception {
            try (var connection = pg.connection(); var query = connection.prepareStatement("SELECT count(*) FROM " + table + " WHERE " + column + "=?")) {
                query.setObject(1, id);
                try (var rows = query.executeQuery()) { assertTrue(rows.next()); return rows.getLong(1); }
            }
        }

        public void close() {
            try { if (boot != null) boot.close(); }
            finally {
                try { if (jdk != null) jdk.stop(); }
                finally { platform.close(); http.close(); }
            }
        }
    }

    private static UUID uuid(String id) { return UUID.fromString(id); }
}
