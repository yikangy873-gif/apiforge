package com.lingye.server.contract;

import com.lingye.server.RuleException;
import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.sql.SqlSession;
import com.lingye.server.store.CatalogRepository;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

class CustomRouteReviewRegressionTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void oldPrefixedPathsMatchExactlyWithoutAllowingEncodedAliases(@TempDir Path dir) {
        try (Fixture fixture = new Fixture(dir)) {
            for (String path : List.of("/query/", "/a//b")) {
                fixture.publish(path, false, false, 201);
                var response = fixture.platform.openHttp("POST", "/api/open/review" + path, "{}", null, Map.of(), "local", "legacy");
                assertEquals(201, response.status(), path);
                assertEquals(1, json.valueToTree(response.body()).path("data").path("rows").get(0).path("n").asInt());
            }
            assertTrue(fixture.platform.openHttp("POST", "/api/open/review/query%2F", "{}", null, Map.of(), "local", "encoded").status() >= 400);
            assertThrows(RuleException.class, () -> fixture.platform.createEndpoint(fixture.app, fixture.config("/custom//invalid", true, false, 201)));
            assertThrows(RuleException.class, () -> fixture.platform.createEndpoint(fixture.app, fixture.config("/custom/invalid/", true, false, 201)));
        }
    }

    @Test void workflowAcquisitionFailureUsesTheCapturedShellAndCallLog(@TempDir Path dir) {
        try (Fixture fixture = new Fixture(dir)) {
            String endpoint = fixture.publish("/workflow/failure", true, true, 201);
            Object revision = fixture.platform.getEndpoint(fixture.app, endpoint).get("publishedRevisionId");
            fixture.openingFailure.set(new IllegalStateException("connection acquisition failed"));
            var response = fixture.platform.openHttp("POST", "/workflow/failure", "{}", null, Map.of(), "local", "workflow-failure");
            assertEquals(503, response.status());
            assertEquals("LIVE_FAILURE", json.valueToTree(response.body()).path("code").asString());
            var rows = json.valueToTree(fixture.platform.listCalls(fixture.app, endpoint, 10, 0).get("items"));
            assertEquals(1, rows.size());
            assertEquals(revision, rows.get(0).path("revisionId").asString());
            assertEquals(503, rows.get(0).path("httpStatus").asInt());
            assertEquals("/workflow/failure", rows.get(0).path("path").asString());
        }
    }

    @Test void oversizedBodyIsRejectedAfterCapturingThePublishedContract(@TempDir Path dir) {
        try (Fixture fixture = new Fixture(dir)) {
            String endpoint = fixture.publish("/body/limit", true, false, 202);
            String oversized = "{\"large\":\"" + "x".repeat(1_000_001) + "\"}";
            var response = fixture.platform.openHttp("POST", "/body/limit", oversized, null, Map.of(), "local", "too-large");
            assertEquals(413, response.status());
            assertEquals("LIVE_FAILURE", json.valueToTree(response.body()).path("code").asString());
            assertTrue(json.valueToTree(response.body()).path("message").asString().contains("请求过大"));
            var row = json.valueToTree(fixture.platform.listCalls(fixture.app, endpoint, 1, 0).get("items")).get(0);
            assertEquals(413, row.path("httpStatus").asInt());
            assertEquals("LIVE_FAILURE", row.path("resultCode").asString());
        }
    }

    @Test void routeCaptureWaitsForTheMetadataCommit(@TempDir Path dir) throws Exception {
        try (Fixture fixture = new Fixture(dir); var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            String endpoint = fixture.publish("/capture/old", true, false, 201);
            fixture.platform.updateEndpoint(fixture.app, endpoint, fixture.config("/capture/new", true, false, 202).put("rowVersion", ((Number)fixture.platform.getEndpoint(fixture.app,endpoint).get("rowVersion")).longValue()));
            assertEquals("passed", fixture.platform.testEndpoint(fixture.app, endpoint, json.createObjectNode()).get("outcome"));
            var sqlStarted = new CountDownLatch(1);
            var callerStarted = new CountDownLatch(1);
            fixture.queryHook.set(sqlStarted::countDown);
            java.util.concurrent.Future<Platform.InvocationResponse> call;
            synchronized (fixture.platform) {
                call = executor.submit(() -> {
                    callerStarted.countDown();
                    return fixture.platform.openHttp("POST", "/capture/old", "{}", null, Map.of(), "local", "during-publish");
                });
                assertTrue(callerStarted.await(2, TimeUnit.SECONDS));
                assertFalse(sqlStarted.await(200, TimeUnit.MILLISECONDS), "an uncommitted route was used while metadata was being updated");
                assertEquals(true, fixture.platform.publish(fixture.app, endpoint).get("ok"));
            }
            assertTrue(call.get(3, TimeUnit.SECONDS).status() >= 400);
            assertEquals(202, fixture.platform.openHttp("POST", "/capture/new", "{}", null, Map.of(), "local", "after-publish").status());
        }
    }

    @Test void sqlRunsOutsideTheMetadataLockAndKeepsTheCapturedAppIdentity(@TempDir Path dir) throws Exception {
        try (Fixture fixture = new Fixture(dir); var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            String endpoint = fixture.publish("/inflight", false, false, 201);
            var sqlStarted = new CountDownLatch(1);
            var sqlContinue = new CountDownLatch(1);
            fixture.queryHook.set(() -> {
                sqlStarted.countDown();
                try { assertTrue(sqlContinue.await(3, TimeUnit.SECONDS)); }
                catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new IllegalStateException(error); }
            });
            var call = executor.submit(() -> fixture.platform.openHttp("POST", "/api/open/review/inflight", "{}", null, Map.of(), "local", "inflight"));
            try {
                assertTrue(sqlStarted.await(2, TimeUnit.SECONDS));
                var rename = executor.submit(() -> fixture.platform.updateApp(fixture.app, json.valueToTree(Map.of("name", "renamed", "code", "renamed", "rowVersion", fixture.platform.getApp(fixture.app).get("rowVersion")))));
                assertEquals("renamed", rename.get(2, TimeUnit.SECONDS).get("code"));
            } finally {
                sqlContinue.countDown();
            }
            assertEquals(201, call.get(3, TimeUnit.SECONDS).status());
            var row = json.valueToTree(fixture.platform.listCalls(fixture.app, endpoint, 1, 0).get("items")).get(0);
            assertEquals("review", row.path("appCode").asString());
            assertEquals("/api/open/review/inflight", row.path("path").asString());
        }
    }

    @Test void unavailableCatalogIsNotReportedAsAnAbsentPublishedRoute(@TempDir Path dir) throws Exception {
        try (Fixture fixture = new Fixture(dir)) {
            fixture.publish("/catalog/unavailable", true, false, 201);
            ObjectNode root = (ObjectNode) json.readTree(Files.readString(dir.resolve("contract-catalog.json")));
            AtomicBoolean broken = new AtomicBoolean();
            CatalogRepository repository = () -> {
                if (broken.get()) throw new IllegalStateException("元库连接失败", new SQLException("connection refused"));
                return new CatalogRepository.Session() {
                    public ObjectNode read() { return root.deepCopy(); }
                    public void save(ObjectNode value) { throw new UnsupportedOperationException(); }
                    public void commit() {}
                    public void close() {}
                };
            };
            try (Platform platform = new Platform(dir, request -> ConnectionTester.Probe.ok("16", 16, true), new VersionRegistry(null), fixture::openSession, repository)) {
                assertTrue(platform.hasPublishedRoute("POST", "/catalog/unavailable"));
                broken.set(true);
                RuleException error = assertThrows(RuleException.class, () -> platform.hasPublishedRoute("POST", "/catalog/unavailable"));
                assertEquals(503, error.status);
            }
        }
    }

    private final class Fixture implements AutoCloseable {
        final AtomicReference<Runnable> queryHook = new AtomicReference<>(() -> {});
        final AtomicReference<RuntimeException> openingFailure = new AtomicReference<>();
        final Platform platform;
        final String app;
        final String source;
        Fixture(Path dir) {
            platform = new Platform(dir, request -> ConnectionTester.Probe.ok("16", 16, true), new VersionRegistry(null), this::openSession);
            app = (String) platform.createApp(json.valueToTree(Map.of("name", "review", "code", "review"))).get("id");
            var input = json.valueToTree(ProofIsolationTest.source("localhost"));
            assertEquals(true, platform.testConnection(input).get("ok"));
            source = (String) platform.createSource(input).get("id");
        }
        ObjectNode config(String path, boolean custom, boolean workflow, int status) {
            ObjectNode node = json.createObjectNode();
            node.put("name", "review" + path.replaceAll("[^A-Za-z0-9]", "_")).put("path", path).put("pathMode", custom ? "custom" : "prefixed").put("successHttpStatus", status)
                    .put("method", "POST").put("datasourceId", source).put("sql", "SELECT 1 AS n")
                    .put("responseTemplate", "{\"code\":\"0\",\"message\":\"m\",\"data\":{{data}}}").put("failureCode", "LIVE_FAILURE");
            node.putArray("params");
            if (workflow) {
                node.put("mode", "workflow");
                node.set("workflow", json.valueToTree(Map.of("steps", List.of(Map.of("name", "query", "sql", "SELECT 1 AS n", "output", "one")))));
                node.set("responseMapping", json.valueToTree(Map.of("n", Map.of("ref", "/steps/query/data/n"))));
            }
            return node;
        }
        String publish(String path, boolean custom, boolean workflow, int status) {
            String endpoint = (String) platform.createEndpoint(app, config(path, custom, workflow, status)).get("id");
            assertEquals("passed", platform.testEndpoint(app, endpoint, json.createObjectNode()).get("outcome"));
            assertEquals(true, platform.publish(app, endpoint).get("ok"));
            return endpoint;
        }
        SqlSession openSession(Source source, com.lingye.server.datasource.SecretBox secrets, int timeout) {
            if (openingFailure.get() != null) throw openingFailure.get();
            return new SqlSession() {
                public void begin(int timeout) {}
                public QueryResult execute(String sql, List<Object> parameters, int timeout, int rows) {
                    queryHook.get().run();
                    return new QueryResult(List.of("n"), List.of(List.of(1)), -1, true);
                }
                public void commit() {}
                public boolean rollback() { return true; }
                public void close() {}
            };
        }
        public void close() { platform.close(); }
    }
}
