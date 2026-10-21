package com.lingye.server.contract;

import com.lingye.server.support.TestServer;
import com.lingye.server.RuleException;
import com.lingye.server.bootstrap.LingyeApplication;
import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.SecretBox;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.sql.SqlSession;
import com.lingye.server.store.DurableCallLogStore;
import com.lingye.server.support.IsolatedPostgres;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

/** 正式调用日志只在唯一已发布快照上记录，查询返回脱敏副本且不改历史文件。 */
class IndependentCallLogTest {
    private static final String NESTED_PASSWORD = "nested-password-value";
    private static final String NESTED_TOKEN = "nested-token-value";
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicReference<Runnable> duringExecute = new AtomicReference<>(() -> {});

    @Test void publishedSuccessAndParameterFailureAreRecordedButUnconfirmedCallsAreNot(@TempDir Path dir) throws Exception {
        try (Platform platform = open(dir)) {
            String app = app(platform, "shop", "shop");
            String source = source(platform);
            ObjectNode plain = endpoint(source, "plain", "/plain", false, "SELECT 1 AS n", List.of());
            String plainId = (String) platform.createEndpoint(app, plain).get("id");
            assertEquals("passed", platform.testEndpoint(app, plainId, json.createObjectNode()).get("outcome"));
            String plainPath = String.valueOf(platform.getEndpoint(app, plainId).get("requestPath"));
            int afterDraft = stored(dir);
            platform.openHttp("POST", plainPath, "{}", null, Map.of(), "127.0.0.1", "unpublished");
            int afterUnpublished = stored(dir);
            assertEquals(true, platform.publish(app, plainId).get("ok"));
            assertEquals("passed", platform.testEndpoint(app, plainId, json.createObjectNode()).get("outcome"));
            int afterRetest = stored(dir);
            platform.openHttp("GET", plainPath, null, null, Map.of(), "127.0.0.1", "wrong-method");
            int afterWrongMethod = stored(dir);
            platform.openHttp("POST", "/no/such/call", "{}", null, Map.of(), "127.0.0.1", "unknown");
            int afterUnknown = stored(dir);

            ObjectNode need = endpoint(source, "need", "/need", false, "SELECT :q AS q", List.of(Map.of(
                    "sourceKey", "q", "name", "q", "type", "string", "required", true)));
            String needId = (String) platform.createEndpoint(app, need).get("id");
            assertEquals("passed", platform.testEndpoint(app, needId, json.valueToTree(Map.of("payload", Map.of("q", "ok")))).get("outcome"));
            int afterSecondDraft = stored(dir);
            String needPath = String.valueOf(platform.getEndpoint(app, needId).get("requestPath"));
            platform.openHttp("POST", needPath, "{\"q\":\"ok\"}", null, Map.of(), "127.0.0.1", "need-unpublished");
            int afterSecondUnpublished = stored(dir);
            assertEquals(true, platform.publish(app, needId).get("ok"));

            String rich = json.writeValueAsString(Map.of(
                    "profile", Map.of("name", "ada", "Password", NESTED_PASSWORD),
                    "batch", List.of(Map.of("apiToken", NESTED_TOKEN, "note", "keep")),
                    "plain", "visible"));
            Platform.InvocationResponse success = platform.openHttp("POST", plainPath, rich, null, Map.of(), "127.0.0.1", "success");
            int afterSuccess = stored(dir);
            Platform.InvocationResponse missing = platform.openHttp("POST", needPath, "{}", null, Map.of(), "127.0.0.1", "missing");
            int afterMissing = stored(dir);
            Platform.InvocationResponse invalid = platform.openHttp("POST", plainPath, "{", null, Map.of(), "127.0.0.1", "invalid-json");
            int afterInvalid = stored(dir);
            String raw = Files.readString(dir.resolve("open-calls.jsonl"));
            JsonNode calls = json.valueToTree(platform.listCalls(app, plainId, 20, 0).get("items"));
            JsonNode found = null;
            for (JsonNode row : calls) if ("success".equals(row.path("outcome").asString())) found = row;
            JsonNode logged = found;

            assertAll(
                    () -> assertEquals(0, afterDraft, "draft test"),
                    () -> assertEquals(0, afterUnpublished, "unpublished"),
                    () -> assertEquals(0, afterRetest, "published endpoint retest"),
                    () -> assertEquals(0, afterWrongMethod, "wrong method"),
                    () -> assertEquals(0, afterUnknown, "unknown path"),
                    () -> assertEquals(0, afterSecondDraft, "second draft test"),
                    () -> assertEquals(0, afterSecondUnpublished, "second unpublished"),
                    () -> assertEquals(200, success.status()),
                    () -> assertEquals(1, afterSuccess, "published success"),
                    () -> assertEquals(400, missing.status()),
                    () -> assertEquals(2, afterMissing, "published parameter failure"),
                    () -> assertEquals(400, invalid.status()),
                    () -> assertEquals(3, afterInvalid, "published invalid json"),
                    () -> assertNotNull(logged),
                    () -> assertEquals("/api/open/shop/plain", logged.path("path").asString()),
                    () -> assertEquals("POST", logged.path("method").asString()),
                    () -> assertEquals("shop", logged.path("appCode").asString()),
                    () -> assertEquals("shop", logged.path("appName").asString()),
                    () -> assertEquals("plain", logged.path("endpointName").asString()),
                    () -> assertEquals(false, logged.path("test").asBoolean()),
                    () -> assertEquals("published", logged.path("source").asString()),
                    () -> assertEquals(platform.getEndpoint(app, plainId).get("publishedRevisionId"), logged.path("revisionId").asString()),
                    () -> assertEquals("***", logged.path("requestParams").path("profile").path("Password").asString()),
                    () -> assertEquals("***", logged.path("requestParams").path("batch").get(0).path("apiToken").asString()),
                    () -> assertEquals("ada", logged.path("requestParams").path("profile").path("name").asString()),
                    () -> assertEquals("keep", logged.path("requestParams").path("batch").get(0).path("note").asString()),
                    () -> assertEquals("visible", logged.path("requestParams").path("plain").asString()),
                    () -> assertFalse(raw.contains(NESTED_PASSWORD), "stored log keeps a nested password"),
                    () -> assertFalse(raw.contains(NESTED_TOKEN), "stored log keeps a nested token"));
        }
    }

    @Test void ambiguousRoutesAndBrokenSnapshotsAreNotRecorded(@TempDir Path dir) throws Exception {
        Path data = dir.resolve("catalog");
        try (Platform platform = open(data)) {
            String app = app(platform, "shop", "shop");
            String source = source(platform);
            publish(platform, app, source, "left", "/left", true, "SELECT 1 AS n", List.of());
            publish(platform, app, source, "right", "/right", true, "SELECT 1 AS n", List.of());
        }
        ObjectNode catalog = (ObjectNode) json.readTree(Files.readString(data.resolve("contract-catalog.json")));
        ((ObjectNode) catalog.path("endpoints").get(0)).put("publishedStamp", "stamp-does-not-match");
        Files.writeString(data.resolve("contract-catalog.json"), json.writeValueAsString(catalog));
        try (Platform platform = open(data)) {
            int before = stored(data);
            Platform.InvocationResponse broken = platform.openHttp("POST", "/left", "{}", null, Map.of(), "127.0.0.1", "broken-stamp");
            assertTrue(broken.status() >= 400);
            assertEquals(before, stored(data), "inconsistent snapshot");
        }
        catalog = (ObjectNode) json.readTree(Files.readString(data.resolve("contract-catalog.json")));
        for (JsonNode endpoint : catalog.path("endpoints")) {
            ((ObjectNode) endpoint).put("publishedStamp", endpoint.path("publishedSnapshot").path("stamp").asString());
            ((ObjectNode) endpoint.path("publishedSnapshot")).put("path", "/collide");
        }
        Files.writeString(data.resolve("contract-catalog.json"), json.writeValueAsString(catalog));
        try (Platform platform = open(data)) {
            int before = stored(data);
            Platform.InvocationResponse ambiguous = platform.openHttp("POST", "/collide", "{}", null, Map.of(), "127.0.0.1", "ambiguous");
            assertTrue(ambiguous.status() >= 400);
            assertEquals(before, stored(data), "ambiguous route");
        }
    }

    @Test void callLogsPathIsReservedBySegment(@TempDir Path dir) {
        try (Platform platform = open(dir)) {
            String app = app(platform, "shop", "shop");
            String source = source(platform);
            for (String path : List.of("/call-logs", "/call-logs/detail")) {
                RuleException error = assertThrows(RuleException.class, () -> platform.createEndpoint(app, endpoint(source, "blocked", path, true, "SELECT 1 AS n", List.of())), path);
                assertEquals("path", error.field, path);
                assertEquals(400, error.status, path);
            }
            Map<String, Object> extra = platform.createEndpoint(app, endpoint(source, "extra", "/call-logs-extra", true, "SELECT 1 AS n", List.of()));
            assertEquals("/call-logs-extra", extra.get("requestPath"));
            Map<String, Object> nested = platform.createEndpoint(app, endpoint(source, "nested", "/call-logs-extra/item", true, "SELECT 1 AS n", List.of()));
            assertEquals("/call-logs-extra/item", nested.get("requestPath"));
        }
    }

    @Test void legacyQueryMasksACopyAndKeepsTheOriginalFile(@TempDir Path dir) throws Exception {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("profile", Map.of("name", "ada", "Password", NESTED_PASSWORD));
        params.put("batch", List.of(Map.of("apiToken", NESTED_TOKEN, "note", "keep")));
        params.put("plain", "visible");
        List<Map<String, Object>> rows = new ArrayList<>();
        rows.add(legacy("1", "app-old", "ep-old", "rev-old", false, null, params, "success"));
        rows.add(legacy("2", "app-old", "ep-old", "rev-old", true, null, Map.of("plain", "from-test"), "success"));
        rows.add(legacy("3", "app-old", "ep-old", "", false, null, Map.of("plain", "no-revision"), "success"));
        Map<String, Object> incomplete = legacy("4", "app-old", "ep-old", "rev-old", false, "published", Map.of("plain", "incomplete"), "failed");
        incomplete.remove("appName");
        rows.add(incomplete);
        rows.add(legacy("5", "app-old", "ep-old", "rev-old", false, "draft", Map.of("plain", "draft-source"), "failed"));
        Files.writeString(dir.resolve("open-calls.json"), json.writeValueAsString(rows));
        byte[] before = Files.readAllBytes(dir.resolve("open-calls.json"));
        try (Platform platform = open(dir)) {
            Map<String, Object> page = platform.listCalls("app-old", "ep-old", 50, 0);
            assertEquals(1, page.get("total"));
            @SuppressWarnings("unchecked")
            Map<String, Object> item = ((List<Map<String, Object>>) page.get("items")).get(0);
            item.put("outcome", "mutated-by-query");
            JsonNode masked = json.valueToTree(item.get("requestParams"));
            assertEquals("1", item.get("id"));
            assertEquals("***", masked.path("profile").path("Password").asString());
            assertEquals("***", masked.path("batch").get(0).path("apiToken").asString());
            assertEquals("ada", masked.path("profile").path("name").asString());
            assertEquals("keep", masked.path("batch").get(0).path("note").asString());
            assertEquals("visible", masked.path("plain").asString());
            Map<String, Object> again = platform.listCalls("app-old", "ep-old", 50, 0);
            assertEquals("success", ((List<Map<String, Object>>) again.get("items")).get(0).get("outcome"));
            Map<String, Object> global = platform.listCallLogs("app-old", "ep-old", "success", "1", "0");
            assertEquals(List.of("items", "total", "limit", "offset", "persistence"), new ArrayList<>(global.keySet()));
            assertEquals(true, ((Map<?, ?>) global.get("persistence")).get("durable"));
            assertEquals(1, global.get("total"));
            assertEquals(1, global.get("limit"));
            assertEquals(0, global.get("offset"));
            assertEquals(1, ((List<?>) global.get("items")).size());
            Map<String, Object> clamped = platform.listCallLogs("", " ", null, "0", "-8");
            assertEquals(1, clamped.get("total"));
            assertEquals(50, clamped.get("limit"));
            assertEquals(0, clamped.get("offset"));
            Map<String, Object> otherOutcome = platform.listCallLogs("app-old", null, "failed", "20", "0");
            assertEquals(0, otherOutcome.get("total"));
            RuleException outcome = assertThrows(RuleException.class, () -> platform.listCallLogs(null, null, "nope", "10", "0"));
            assertEquals(400, outcome.status);
            assertEquals("outcome", outcome.field);
            RuleException limit = assertThrows(RuleException.class, () -> platform.listCallLogs(null, null, null, "10x", "0"));
            assertEquals("limit", limit.field);
            RuleException offset = assertThrows(RuleException.class, () -> platform.listCallLogs(null, null, "", "10", "1.2"));
            assertEquals("offset", offset.field);
            assertArrayEquals(before, Files.readAllBytes(dir.resolve("open-calls.json")));
        }
    }

    @Test void unreadableCallFileIsLeftUntouched(@TempDir Path dir) throws Exception {
        byte[] garbage = "not-json{".getBytes(StandardCharsets.UTF_8);
        Files.write(dir.resolve("open-calls.json"), garbage);
        try (Platform platform = open(dir)) {
            Map<String, Object> page = platform.listCalls("missing-app", "missing-ep", 10, 0);
            assertEquals(0, page.get("total"));
            assertEquals(List.of(), page.get("items"));
            assertArrayEquals(garbage, Files.readAllBytes(dir.resolve("open-calls.json")));
        }
    }

    @Test void inflightRepublishKeepsTheCapturedIdentity(@TempDir Path dir) throws Exception {
        AtomicBoolean once = new AtomicBoolean();
        try (Platform platform = open(dir)) {
            String app = app(platform, "shop", "shop");
            String source = source(platform);
            String id = publish(platform, app, source, "live", "/inflight", true, "SELECT 1 AS n", List.of());
            String revision = String.valueOf(platform.getEndpoint(app, id).get("publishedRevisionId"));
            String name = String.valueOf(platform.getEndpoint(app, id).get("name"));
            duringExecute.set(() -> {
                if (!once.compareAndSet(false, true)) return;
                platform.offline(app, id);
                ObjectNode renamed = endpoint(source, "renamed", "/inflight", true, "SELECT 2 AS n", List.of());
                renamed.put("rowVersion", ((Number)platform.getEndpoint(app,id).get("rowVersion")).longValue());
                platform.updateEndpoint(app, id, renamed);
                assertEquals("passed", platform.testEndpoint(app, id, json.createObjectNode()).get("outcome"));
                assertEquals(true, platform.publish(app, id).get("ok"));
                platform.updateApp(app, json.valueToTree(Map.of("name", "other", "code", "shop", "rowVersion", platform.getApp(app).get("rowVersion"))));
            });
            Platform.InvocationResponse response = platform.openHttp("POST", "/inflight", "{}", null, Map.of(), "127.0.0.1", "inflight");
            assertEquals(200, response.status());
            assertNotEquals(revision, platform.getEndpoint(app, id).get("publishedRevisionId"));
            JsonNode row = json.valueToTree(platform.listCalls(app, id, 10, 0).get("items")).get(0);
            assertEquals(revision, row.path("revisionId").asString());
            assertEquals(name, row.path("endpointName").asString());
            assertEquals("shop", row.path("appName").asString());
            assertEquals("/inflight", row.path("path").asString());
            assertEquals("published", row.path("source").asString());
            assertEquals(false, row.path("test").asBoolean());
        } finally {
            duringExecute.set(() -> {});
        }
    }

    @Test void deletedEndpointHistoryRemainsQueryable(@TempDir Path dir) {
        AtomicBoolean once = new AtomicBoolean();
        try (Platform platform = open(dir)) {
            String app = app(platform, "shop", "shop");
            String source = source(platform);
            String id = publish(platform, app, source, "gone", "/gone", true, "SELECT 1 AS n", List.of());
            String revision = String.valueOf(platform.getEndpoint(app, id).get("publishedRevisionId"));
            duringExecute.set(() -> {
                if (!once.compareAndSet(false, true)) return;
                platform.deleteEndpoint(app, id);
            });
            assertEquals(200, platform.openHttp("POST", "/gone", "{}", null, Map.of(), "127.0.0.1", "delete-during-call").status());
            assertThrows(RuleException.class, () -> platform.getEndpoint(app, id));
            Map<String, Object> page = platform.listCalls(app, id, 10, 0);
            assertEquals(1, page.get("total"));
            JsonNode row = json.valueToTree(page.get("items")).get(0);
            assertEquals(revision, row.path("revisionId").asString());
            assertEquals("gone", row.path("endpointName").asString());
            assertEquals("shop", row.path("appName").asString());
            assertEquals("/gone", row.path("path").asString());
            assertEquals(1, platform.listCallLogs(app, id, "success", null, null).get("total"));
        } finally {
            duringExecute.set(() -> {});
        }
    }

    @Test void bothHttpEntriesServeCallLogsWithoutRecordingTheLookup(@TempDir Path dir) throws Exception {
        IsolatedPostgres pg = new IsolatedPostgres(dir.resolve("cluster"));
        Path data = dir.resolve("catalog");
        Platform platform = open(data);
        TestServer contract = null;
        ConfigurableApplicationContext boot = null;
        try {
            String app = app(platform, "shop", "shop");
            String source = source(platform);
            String id = publish(platform, app, source, "plain", "/plain", false, "SELECT 1 AS n", List.of());
            String path = String.valueOf(platform.getEndpoint(app, id).get("requestPath"));
            assertEquals(200, platform.openHttp("POST", path, "{}", null, Map.of(), "127.0.0.1", "ok").status());
            assertEquals(400, platform.openHttp("POST", path, "{", null, Map.of(), "127.0.0.1", "bad-json").status());
            assertEquals(2, stored(data));
            contract = new TestServer(platform);
            int contractPort = contract.start(0);
            boot = SpringApplication.run(LingyeApplication.class,
                    "--server.port=0", "--server.address=127.0.0.1", "--spring.main.banner-mode=off",
                    "--lingye.data=" + data.toAbsolutePath(),
                    "--spring.datasource.url=jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres",
                    "--spring.datasource.username=lingye", "--spring.datasource.password=fixture-password",
                    "--spring.flyway.enabled=false");
            int bootPort = ((WebServerApplicationContext) boot).getWebServer().getPort();
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            for (int port : List.of(contractPort, bootPort)) {
                HttpResponse<String> all = get(http, port, "/api/admin/call-logs");
                assertEquals(200, all.statusCode(), port + " " + all.body());
                JsonNode body = json.readTree(all.body());
                assertEquals(2, body.path("total").asInt(), port + " " + all.body());
                assertEquals(50, body.path("limit").asInt(), all.body());
                assertEquals(0, body.path("offset").asInt(), all.body());
                assertEquals(2, body.path("items").size(), all.body());
                assertEquals("failed", body.path("items").get(0).path("outcome").asString(), all.body());
                assertEquals("success", body.path("items").get(1).path("outcome").asString(), all.body());
                assertEquals("shop", body.path("items").get(0).path("appName").asString(), all.body());
                assertEquals("published", body.path("items").get(0).path("source").asString(), all.body());
                assertEquals(path, body.path("items").get(0).path("path").asString(), all.body());
                assertFalse(body.has("requestId"), all.body());
                HttpResponse<String> success = get(http, port, "/api/admin/call-logs?appId=" + app + "&endpointId=" + id + "&outcome=success");
                assertEquals(200, success.statusCode(), success.body());
                assertEquals(1, json.readTree(success.body()).path("total").asInt(), success.body());
                assertEquals("success", json.readTree(success.body()).path("items").get(0).path("outcome").asString());
                HttpResponse<String> blanks = get(http, port, "/api/admin/call-logs?appId=&endpointId=&outcome=");
                assertEquals(200, blanks.statusCode(), blanks.body());
                assertEquals(2, json.readTree(blanks.body()).path("total").asInt(), blanks.body());
                HttpResponse<String> none = get(http, port, "/api/admin/call-logs?appId=missing&outcome=failed");
                assertEquals(200, none.statusCode(), none.body());
                assertEquals(0, json.readTree(none.body()).path("total").asInt());
                assertEquals(0, json.readTree(none.body()).path("items").size());
                HttpResponse<String> clamped = get(http, port, "/api/admin/call-logs?limit=0&offset=-4");
                assertEquals(200, clamped.statusCode(), clamped.body());
                assertEquals(50, json.readTree(clamped.body()).path("limit").asInt());
                assertEquals(0, json.readTree(clamped.body()).path("offset").asInt());
                HttpResponse<String> max = get(http, port, "/api/admin/call-logs?limit=500&offset=1");
                assertEquals(200, max.statusCode(), max.body());
                JsonNode maxBody = json.readTree(max.body());
                assertEquals(200, maxBody.path("limit").asInt());
                assertEquals(1, maxBody.path("offset").asInt());
                assertEquals(2, maxBody.path("total").asInt());
                assertEquals(1, maxBody.path("items").size());
                HttpResponse<String> badOutcome = get(http, port, "/api/admin/call-logs?outcome=nope");
                assertEquals(400, badOutcome.statusCode(), badOutcome.body());
                assertEquals("outcome", json.readTree(badOutcome.body()).path("field").asString(), badOutcome.body());
                HttpResponse<String> badLimit = get(http, port, "/api/admin/call-logs?limit=abc");
                assertEquals(400, badLimit.statusCode(), badLimit.body());
                assertEquals("limit", json.readTree(badLimit.body()).path("field").asString(), badLimit.body());
                HttpResponse<String> badOffset = get(http, port, "/api/admin/call-logs?offset=1.5");
                assertEquals(400, badOffset.statusCode(), badOffset.body());
                assertEquals("offset", json.readTree(badOffset.body()).path("field").asString(), badOffset.body());
                HttpResponse<String> oldApi = get(http, port, "/api/apps/" + app + "/endpoints/" + id + "/calls?limit=20&offset=0");
                assertEquals(200, oldApi.statusCode(), oldApi.body());
                assertEquals(2, json.readTree(oldApi.body()).path("total").asInt(), oldApi.body());
                assertEquals(2, json.readTree(oldApi.body()).path("items").size(), oldApi.body());
            }
            assertEquals(2, stored(data), "admin and legacy queries must not append a call");
        } finally {
            if (boot != null) boot.close();
            if (contract != null) contract.stop();
            else platform.close();
            pg.close();
        }
    }

    @Test void postgresOwnerRetainsConcurrentCallsAcrossRestart(@TempDir Path dir) throws Exception {
        try (IsolatedPostgres pg = new IsolatedPostgres(dir.resolve("cluster"))) {
            String url = "jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres";
            Path data = dir.resolve("catalog");
            String app;
            String endpoint;
            try (Platform platform = Platform.openPostgres(data, url, "lingye", "fixture-password")) {
                app = app(platform, "demo", "demo");
                ObjectNode source = json.valueToTree(Map.of("name", "pg", "dbType", "postgresql", "host", "127.0.0.1", "port", pg.port,
                        "database", "postgres", "schema", "public", "username", "lingye", "password", "fixture-password"));
                assertEquals(true, platform.testConnection(source).get("ok"));
                String sourceId = (String) platform.createSource(source).get("id");
                endpoint = publish(platform, app, sourceId, "query", "/query", false, "SELECT 1 AS n", List.of());
                assertEquals(200, platform.openHttp("POST", "/api/open/demo/query", "{}", null, Map.of(), "127.0.0.1", "warm").status());
                try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                    var calls = new ArrayList<java.util.concurrent.Future<Platform.InvocationResponse>>();
                    for (int i = 0; i < 8; i++) {
                        int n = i;
                        calls.add(executor.submit(() -> platform.openHttp("POST", "/api/open/demo/query", "{}", null, Map.of(), "127.0.0.1", "c" + n)));
                    }
                    for (var call : calls) assertEquals(200, call.get().status());
                }
                assertEquals(9, platform.listCalls(app, endpoint, 100, 0).get("total"));
            }
            try (Platform restarted = Platform.openPostgres(data, url, "lingye", "fixture-password")) {
                Map<String, Object> page = restarted.listCalls(app, endpoint, 100, 0);
                assertEquals(9, page.get("total"));
                JsonNode first = json.valueToTree(page.get("items")).get(0);
                assertEquals("demo", first.path("appName").asString());
                assertEquals("query", first.path("endpointName").asString());
                assertEquals("published", first.path("source").asString());
                assertEquals("/api/open/demo/query", first.path("path").asString());
                assertEquals(false, first.path("test").asBoolean());
                assertEquals(9, stored(data));
            }
        }
    }

    @Test void workflowCallsRecordMaskedRequestParams(@TempDir Path dir) throws Exception {
        String queryToken = "query-token-value";
        String headerSecret = "header-secret-not-logged";
        try (Platform platform = open(dir)) {
            String app = app(platform, "shop", "shop");
            String source = source(platform);
            String postId = publishWorkflow(platform, app, source, "flow", "POST", "/flow");
            String getId = publishWorkflow(platform, app, source, "lookup", "GET", "/lookup");
            String postPath = String.valueOf(platform.getEndpoint(app, postId).get("requestPath"));
            String getPath = String.valueOf(platform.getEndpoint(app, getId).get("requestPath"));
            String rich = json.writeValueAsString(Map.of(
                    "profile", Map.of("name", "ada", "Password", NESTED_PASSWORD),
                    "batch", List.of(Map.of("apiToken", NESTED_TOKEN, "note", "keep")),
                    "plain", "visible"));

            Platform.InvocationResponse success = platform.openHttp("POST", postPath, rich, null, Map.of("authorization", headerSecret), "127.0.0.1", "wf-ok");
            duringExecute.set(() -> { throw new IllegalStateException("workflow step failed"); });
            Platform.InvocationResponse failed;
            try {
                failed = platform.openHttp("POST", postPath, rich, null, Map.of("authorization", headerSecret), "127.0.0.1", "wf-fail");
            } finally {
                duringExecute.set(() -> {});
            }
            Platform.InvocationResponse lookup = platform.openHttp("GET", getPath, null, "customer=ada&accessToken=" + queryToken + "&note=keep", Map.of("authorization", headerSecret), "127.0.0.1", "wf-get");
            String raw = Files.readString(dir.resolve("open-calls.jsonl"));
            JsonNode postRows = json.valueToTree(platform.listCallLogs(app, postId, null, "20", "0").get("items"));
            JsonNode successRow = row(postRows, "success");
            JsonNode failedRow = row(postRows, "failed");
            JsonNode getRows = json.valueToTree(platform.listCallLogs(app, getId, null, "20", "0").get("items"));

            assertAll(
                    () -> assertEquals(200, success.status(), String.valueOf(success.body())),
                    () -> assertTrue(failed.status() >= 400, String.valueOf(failed.body())),
                    () -> assertEquals(200, lookup.status(), String.valueOf(lookup.body())),
                    () -> assertEquals(2, postRows.size()),
                    () -> assertEquals(1, getRows.size()),
                    () -> assertEquals("published", successRow.path("source").asString()),
                    () -> assertEquals("POST", successRow.path("method").asString()),
                    () -> assertEquals("/api/open/shop/flow", successRow.path("path").asString()),
                    () -> assertEquals(0, successRow.path("requestParams").path("query").size()),
                    () -> assertTrue(successRow.path("requestParams").path("query").isObject()),
                    () -> assertEquals("***", successRow.path("requestParams").path("body").path("profile").path("Password").asString()),
                    () -> assertEquals("ada", successRow.path("requestParams").path("body").path("profile").path("name").asString()),
                    () -> assertEquals("***", successRow.path("requestParams").path("body").path("batch").get(0).path("apiToken").asString()),
                    () -> assertEquals("keep", successRow.path("requestParams").path("body").path("batch").get(0).path("note").asString()),
                    () -> assertEquals("visible", successRow.path("requestParams").path("body").path("plain").asString()),
                    () -> assertEquals("failed", failedRow.path("outcome").asString()),
                    () -> assertEquals(0, failedRow.path("requestParams").path("query").size()),
                    () -> assertTrue(failedRow.path("requestParams").path("query").isObject()),
                    () -> assertEquals("***", failedRow.path("requestParams").path("body").path("profile").path("Password").asString()),
                    () -> assertEquals("***", failedRow.path("requestParams").path("body").path("batch").get(0).path("apiToken").asString()),
                    () -> assertEquals("visible", failedRow.path("requestParams").path("body").path("plain").asString()),
                    () -> assertEquals("GET", getRows.get(0).path("method").asString()),
                    () -> assertEquals("/api/open/shop/lookup", getRows.get(0).path("path").asString()),
                    () -> assertEquals(0, getRows.get(0).path("requestParams").path("body").size()),
                    () -> assertTrue(getRows.get(0).path("requestParams").path("body").isObject()),
                    () -> assertEquals("ada", getRows.get(0).path("requestParams").path("query").path("customer").asString()),
                    () -> assertEquals("keep", getRows.get(0).path("requestParams").path("query").path("note").asString()),
                    () -> assertEquals("***", getRows.get(0).path("requestParams").path("query").path("accessToken").asString()),
                    () -> assertFalse(raw.contains(NESTED_PASSWORD)),
                    () -> assertFalse(raw.contains(NESTED_TOKEN)),
                    () -> assertFalse(raw.contains(queryToken)),
                    () -> assertFalse(raw.contains(headerSecret)));
        }
    }

    @Test void callLogsSupportTimeRangeAndFuzzyMatchingForAppEndpointAndMaskedPayload(@TempDir Path dir) throws Exception {
        Map<String, Object> row1 = legacy("log-1", "app-order", "ep-create", "rev-1", false, "published",
                Map.of("orderNo", "ORD-20261017-001", "secretPassword", NESTED_PASSWORD), "success");
        row1.put("at", "2026-10-17T10:15:30+08:00");
        row1.put("appCode", "order_center");
        row1.put("appName", "订单中心");
        row1.put("endpointName", "创建订单");
        row1.put("method", "POST");
        row1.put("path", "/api/open/order_center/create");
        row1.put("responseBody", Map.of("code", "0000", "data", Map.of("traceTag", "TRACE-ALPHA-99")));

        Map<String, Object> row2 = legacy("log-2", "app-member", "ep-profile", "rev-2", false, "published",
                Map.of("memberId", "MEM-888"), "failed");
        row2.put("at", "2026-10-17T14:40:00+08:00");
        row2.put("appCode", "member_hub");
        row2.put("appName", "会员中心");
        row2.put("endpointName", "查询会员画像");
        row2.put("method", "GET");
        row2.put("path", "/api/open/member_hub/profile");
        row2.put("errorMessage", "上游连接超时: member-db");
        row2.put("responseBody", Map.of("code", "9999", "message", "上游连接超时: member-db"));

        Files.writeString(dir.resolve("open-calls.json"), json.writeValueAsString(List.of(row1, row2)));
        try (Platform platform = open(dir)) {
            assertEquals(1, platform.listCallLogs(null, null, null, "订单", null, null, null, null, "50", "0").get("total"));
            assertEquals(1, platform.listCallLogs(null, null, null, "MEMBER_HUB", null, null, null, null, "50", "0").get("total"));
            assertEquals(1, platform.listCallLogs(null, null, null, null, "会员画像", null, null, null, "50", "0").get("total"));
            assertEquals(1, platform.listCallLogs(null, null, null, null, "/order_center/create", null, null, null, "50", "0").get("total"));
            assertEquals(1, platform.listCallLogs(null, null, null, null, null, "ORD-20261017-001", null, null, "50", "0").get("total"));
            assertEquals(1, platform.listCallLogs(null, null, null, null, null, "TRACE-ALPHA-99", null, null, "50", "0").get("total"));
            assertEquals(1, platform.listCallLogs(null, null, null, null, null, "上游连接超时", null, null, "50", "0").get("total"));
            assertEquals(0, platform.listCallLogs(null, null, null, null, null, NESTED_PASSWORD, null, null, "50", "0").get("total"));
            assertEquals(1, platform.listCallLogs(null, null, null, null, null, null, "ORD-20261017-001", null, null, null, "50", "0").get("total"));
            assertEquals(0, platform.listCallLogs(null, null, null, null, null, null, "TRACE-ALPHA-99", null, null, null, "50", "0").get("total"));
            assertEquals(0, platform.listCallLogs(null, null, null, null, null, null, NESTED_PASSWORD, null, null, null, "50", "0").get("total"));
            assertEquals(1, platform.listCallLogs(null, null, null, null, null, null, null, "TRACE-ALPHA-99", null, null, "50", "0").get("total"));
            assertEquals(1, platform.listCallLogs(null, null, null, null, null, null, null, "上游连接超时", null, null, "50", "0").get("total"));
            assertEquals(0, platform.listCallLogs(null, null, null, null, null, null, null, "ORD-20261017-001", null, null, "50", "0").get("total"));
            assertEquals(1, platform.listCallLogs(null, null, null, null, null, null, "2026-10-17T10:00", "2026-10-17T11:00", "50", "0").get("total"));
            assertEquals(1, platform.listCallLogs(null, null, null, null, null, null, "2026-10-17T12:00", "2026-10-17T15:00", "50", "0").get("total"));
            assertEquals(2, platform.listCallLogs(null, null, null, null, null, null, "2026-10-17", "2026-10-17", "50", "0").get("total"));
            assertEquals(0, platform.listCallLogs(null, null, null, null, null, null, "2026-10-18T00:00", null, "50", "0").get("total"));
        }
    }

    private String publishWorkflow(Platform platform, String app, String source, String name, String method, String path) {
        ObjectNode node = endpoint(source, name, path, false, "SELECT 1 AS n", List.of());
        node.put("method", method);
        node.put("mode", "workflow");
        node.set("workflow", json.valueToTree(Map.of("steps", List.of(Map.of("name", "query", "sql", "SELECT 1 AS n", "output", "one")))));
        node.set("responseMapping", json.valueToTree(Map.of("n", Map.of("ref", "/steps/query/data/n"))));
        String id = (String) platform.createEndpoint(app, node).get("id");
        assertEquals("passed", platform.testEndpoint(app, id, json.createObjectNode()).get("outcome"), name);
        assertEquals(true, platform.publish(app, id).get("ok"), name);
        return id;
    }

    private static JsonNode row(JsonNode rows, String outcome) {
        for (JsonNode row : rows) if (outcome.equals(row.path("outcome").asString())) return row;
        return null;
    }

    private HttpResponse<String> get(HttpClient http, int port, String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(8)).GET().build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private Platform open(Path dir) {
        return new Platform(dir, request -> ConnectionTester.Probe.ok("16", 16, true), new VersionRegistry(dir.resolve("versions.json")), this::session);
    }

    private SqlSession session(Platform.Source source, SecretBox secrets, int timeout) {
        return new SqlSession() {
            public void begin(int timeout) {}
            public QueryResult execute(String sql, List<Object> params, int timeout, int maxRows) {
                duringExecute.get().run();
                return new QueryResult(List.of("n"), List.of(List.of(1)), -1, true);
            }
            public void commit() {}
            public boolean rollback() { return true; }
            public void close() {}
        };
    }

    private String app(Platform platform, String name, String code) {
        return (String) platform.createApp(json.valueToTree(Map.of("name", name, "code", code))).get("id");
    }

    private String source(Platform platform) {
        Map<String, Object> source = new LinkedHashMap<>(ProofIsolationTest.source("fixture"));
        assertEquals(true, platform.testConnection(json.valueToTree(source)).get("ok"));
        return (String) platform.createSource(json.valueToTree(source)).get("id");
    }

    private String publish(Platform platform, String app, String source, String name, String path, boolean custom, String sql, List<Map<String, Object>> params) {
        String id = (String) platform.createEndpoint(app, endpoint(source, name, path, custom, sql, params)).get("id");
        ObjectNode test = json.createObjectNode();
        if (!params.isEmpty()) test.putObject("payload").put("q", "ok");
        assertEquals("passed", platform.testEndpoint(app, id, test).get("outcome"), name);
        assertEquals(true, platform.publish(app, id).get("ok"), name);
        return id;
    }

    private ObjectNode endpoint(String source, String name, String path, boolean custom, String sql, List<Map<String, Object>> params) {
        ObjectNode node = json.createObjectNode();
        node.put("name", name).put("path", path).put("method", "POST").put("datasourceId", source).put("sql", sql);
        if (custom) node.put("pathMode", "custom");
        node.set("params", json.valueToTree(params));
        return node;
    }

    private Map<String, Object> legacy(String id, String appId, String endpointId, String revisionId, boolean test, String source, Map<String, Object> params, String outcome) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("at", "2026-01-01T00:00:00+08:00");
        row.put("appId", appId);
        row.put("appCode", "old");
        row.put("appName", "old-app");
        row.put("endpointId", endpointId);
        row.put("endpointName", "old-endpoint");
        row.put("method", "POST");
        row.put("path", "/old");
        row.put("revisionId", revisionId);
        row.put("clientAddress", "127.0.0.1");
        row.put("requestParams", params);
        row.put("outcome", outcome);
        row.put("httpStatus", 200);
        row.put("durationMs", 0);
        row.put("test", test);
        if (source != null) row.put("source", source);
        return row;
    }

    private int stored(Path dir) throws Exception {
        Path file = dir.resolve("open-calls.jsonl");
        if (!Files.exists(file)) return 0;
        try (var store = new DurableCallLogStore(dir, 100_000, Duration.ZERO)) {
            assertEquals(true, store.status().get("durable"));
            return store.snapshot().size();
        }
    }
}
