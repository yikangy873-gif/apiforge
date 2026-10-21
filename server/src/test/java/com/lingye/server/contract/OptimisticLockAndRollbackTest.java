package com.lingye.server.contract;

import com.lingye.server.support.TestServer;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.sql.SqlSession;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** 乐观锁 409 VERSION_CONFLICT + 历史 revision 回退为新草稿。 */
public class OptimisticLockAndRollbackTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void rowVersionConflictReturns409(@TempDir Path dir) throws Exception {
        FakeSession session = new FakeSession();
        TestServer server = new TestServer(new Platform(dir, okTester(), versions(dir), (s, sec, t) -> session));
        int port = server.start(0);
        try {
            JsonNode app = send(port, "POST", "/api/apps", Map.of("name", "lock", "code", "lock"));
            String appId = app.path("id").asString();
            JsonNode source = send(port, "POST", "/api/datasources", sourceBody());
            String sourceId = source.path("id").asString();
            send(port, "POST", "/api/datasources/test-connection", sourceBody());
            var savedSource = new LinkedHashMap<String,Object>(sourceBody());
            savedSource.put("rowVersion", source.path("rowVersion").asLong());
            send(port, "PUT", "/api/datasources/" + sourceId, savedSource);

            JsonNode created = send(port, "POST", "/api/apps/" + appId + "/endpoints", endpoint("one", "/one", sourceId, "SELECT 1"));
            String epId = created.path("id").asString();
            assertEquals(1L, created.path("rowVersion").asLong());

            Map<String, Object> bodyA = endpoint("one", "/one", sourceId, "SELECT 1 -- a");
            bodyA.put("rowVersion", 1);
            JsonNode savedA = send(port, "PUT", "/api/apps/" + appId + "/endpoints/" + epId, bodyA);
            assertEquals(2L, savedA.path("rowVersion").asLong());
            assertTrue(savedA.path("sql").asString().contains("-- a"));

            Map<String, Object> bodyStale = endpoint("one", "/one", sourceId, "SELECT 1 -- stale");
            bodyStale.put("rowVersion", 1);
            HttpResponse<String> conflict = raw(port, "PUT", "/api/apps/" + appId + "/endpoints/" + epId, bodyStale);
            assertEquals(409, conflict.statusCode());
            JsonNode err = mapper.readTree(conflict.body());
            assertEquals("VERSION_CONFLICT", err.path("code").asString());
            assertTrue(err.path("message").asString().contains("rowVersion"));
            assertEquals(2L, err.path("rowVersion").asLong());
            assertFalse(err.path("requestId").asString("").isBlank());

            JsonNode after = send(port, "GET", "/api/apps/" + appId + "/endpoints/" + epId, null);
            assertEquals(2L, after.path("rowVersion").asLong());
            assertTrue(after.path("sql").asString().contains("-- a"));
            assertFalse(after.path("sql").asString().contains("-- stale"));
        } finally {
            server.stop();
        }
    }

    @Test
    void concurrentPutWithSameRowVersionOneWinsOneConflicts(@TempDir Path dir) throws Exception {
        FakeSession session = new FakeSession();
        TestServer server = new TestServer(new Platform(dir, okTester(), versions(dir), (s, sec, t) -> session));
        int port = server.start(0);
        try {
            JsonNode app = send(port, "POST", "/api/apps", Map.of("name", "conc", "code", "conc"));
            String appId = app.path("id").asString();
            JsonNode source = send(port, "POST", "/api/datasources", sourceBody());
            String sourceId = source.path("id").asString();
            send(port, "POST", "/api/datasources/test-connection", sourceBody());
            var savedSource = new LinkedHashMap<String,Object>(sourceBody());
            savedSource.put("rowVersion", source.path("rowVersion").asLong());
            send(port, "PUT", "/api/datasources/" + sourceId, savedSource);
            JsonNode created = send(port, "POST", "/api/apps/" + appId + "/endpoints", endpoint("c", "/c", sourceId, "SELECT 1"));
            String epId = created.path("id").asString();

            Map<String, Object> a = endpoint("c", "/c", sourceId, "SELECT 1 -- conc-a");
            a.put("rowVersion", 1);
            Map<String, Object> b = endpoint("c", "/c", sourceId, "SELECT 1 -- conc-b");
            b.put("rowVersion", 1);

            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Callable<HttpResponse<String>> taskA = () -> raw(port, "PUT", "/api/apps/" + appId + "/endpoints/" + epId, a);
                Callable<HttpResponse<String>> taskB = () -> raw(port, "PUT", "/api/apps/" + appId + "/endpoints/" + epId, b);
                Future<HttpResponse<String>> fa = pool.submit(taskA);
                Future<HttpResponse<String>> fb = pool.submit(taskB);
                HttpResponse<String> ra = fa.get();
                HttpResponse<String> rb = fb.get();
                List<Integer> codes = List.of(ra.statusCode(), rb.statusCode()).stream().sorted().toList();
                assertEquals(List.of(200, 409), codes);
                HttpResponse<String> ok = ra.statusCode() == 200 ? ra : rb;
                HttpResponse<String> bad = ra.statusCode() == 409 ? ra : rb;
                assertEquals("VERSION_CONFLICT", mapper.readTree(bad.body()).path("code").asString());
                JsonNode okBody = mapper.readTree(ok.body());
                assertEquals(2L, okBody.path("rowVersion").asLong());
            } finally {
                pool.shutdownNow();
            }
        } finally {
            server.stop();
        }
    }

    @Test
    void historicalRevisionRollbackBecomesNewDraft(@TempDir Path dir) throws Exception {
        FakeSession session = new FakeSession();
        TestServer server = new TestServer(new Platform(dir, okTester(), versions(dir), (s, sec, t) -> session));
        int port = server.start(0);
        try {
            JsonNode app = send(port, "POST", "/api/apps", Map.of("name", "rb", "code", "rb"));
            String appId = app.path("id").asString();
            JsonNode source = send(port, "POST", "/api/datasources", sourceBody());
            String sourceId = source.path("id").asString();
            send(port, "POST", "/api/datasources/test-connection", sourceBody());
            var savedSource = new LinkedHashMap<String,Object>(sourceBody());
            savedSource.put("rowVersion", source.path("rowVersion").asLong());
            send(port, "PUT", "/api/datasources/" + sourceId, savedSource);

            JsonNode created = send(port, "POST", "/api/apps/" + appId + "/endpoints",
                    endpoint("e", "/e", sourceId, "SELECT 'v1' AS v"));
            String epId = created.path("id").asString();
            String rev1 = created.path("revisionId").asString();

            send(port, "POST", "/api/apps/" + appId + "/endpoints/" + epId + "/test",
                    testBody("SELECT 'v1' AS v", sourceId));
            JsonNode pub1 = send(port, "POST", "/api/apps/" + appId + "/endpoints/" + epId + "/publish", Map.of());
            assertTrue(pub1.path("ok").asBoolean());
            assertEquals(rev1, pub1.path("publishedRevisionId").asString());

            Map<String, Object> v2 = endpoint("e", "/e", sourceId, "SELECT 'v2' AS v");
            v2.put("rowVersion", send(port, "GET", "/api/apps/" + appId + "/endpoints/" + epId, null).path("rowVersion").asLong());
            JsonNode saved2 = send(port, "PUT", "/api/apps/" + appId + "/endpoints/" + epId, v2);
            String rev2 = saved2.path("revisionId").asString();
            assertNotEquals(rev1, rev2);
            assertTrue(saved2.path("draftDiffersFromPublished").asBoolean());
            assertTrue(saved2.path("published").asBoolean());

            send(port, "POST", "/api/apps/" + appId + "/endpoints/" + epId + "/test",
                    testBody("SELECT 'v2' AS v", sourceId));
            JsonNode pub2 = send(port, "POST", "/api/apps/" + appId + "/endpoints/" + epId + "/publish", Map.of());
            assertTrue(pub2.path("ok").asBoolean());
            assertEquals(rev2, pub2.path("publishedRevisionId").asString());

            // 正式仍走 v2
            HttpResponse<String> openBefore = raw(port, "POST", "/api/open/rb/e", Map.of());
            assertEquals(200, openBefore.statusCode());

            JsonNode rolled = send(port, "POST", "/api/apps/" + appId + "/endpoints/" + epId + "/rollback",
                    Map.of("revisionId", rev1, "rowVersion", saved2.path("rowVersion").asLong()));
            assertTrue(rolled.path("ok").asBoolean());
            assertEquals(rev1, rolled.path("rolledBackFromRevisionId").asString());
            String draftRev = rolled.path("revisionId").asString();
            assertNotEquals(rev1, draftRev); // 新草稿
            assertNotEquals(rev2, draftRev);
            assertEquals("untested", rolled.path("testStatus").asString());
            assertTrue(rolled.path("sql").asString().contains("v1"));
            assertTrue(rolled.path("published").asBoolean()); // 线上仍为 v2
            assertEquals(rev2, rolled.path("publishedRevisionId").asString());
            assertTrue(rolled.path("draftDiffersFromPublished").asBoolean());

            // 历史快照未改写：列表仍含 rev1
            JsonNode revs = send(port, "GET", "/api/apps/" + appId + "/endpoints/" + epId + "/revisions", null);
            assertTrue(revs.isArray());
            boolean sawRev1 = false;
            for (JsonNode r : revs) {
                if (rev1.equals(r.path("revisionId").asString())) sawRev1 = true;
            }
            assertTrue(sawRev1);

            // 正式调用仍是 v2（未再发布）
            HttpResponse<String> openAfter = raw(port, "POST", "/api/open/rb/e", Map.of());
            assertEquals(200, openAfter.statusCode());
        } finally {
            server.stop();
        }
    }

    @Test
    void dualPublishSameRevisionIdempotent(@TempDir Path dir) throws Exception {
        FakeSession session = new FakeSession();
        TestServer server = new TestServer(new Platform(dir, okTester(), versions(dir), (s, sec, t) -> session));
        int port = server.start(0);
        try {
            JsonNode app = send(port, "POST", "/api/apps", Map.of("name", "pub", "code", "pub"));
            String appId = app.path("id").asString();
            JsonNode source = send(port, "POST", "/api/datasources", sourceBody());
            String sourceId = source.path("id").asString();
            send(port, "POST", "/api/datasources/test-connection", sourceBody());
            var savedSource = new LinkedHashMap<String,Object>(sourceBody());
            savedSource.put("rowVersion", source.path("rowVersion").asLong());
            send(port, "PUT", "/api/datasources/" + sourceId, savedSource);
            JsonNode created = send(port, "POST", "/api/apps/" + appId + "/endpoints",
                    endpoint("p", "/p", sourceId, "SELECT 1 AS n"));
            String epId = created.path("id").asString();
            String rev = created.path("revisionId").asString();
            send(port, "POST", "/api/apps/" + appId + "/endpoints/" + epId + "/test",
                    testBody("SELECT 1 AS n", sourceId));
            JsonNode a = send(port, "POST", "/api/apps/" + appId + "/endpoints/" + epId + "/publish", Map.of());
            JsonNode b = send(port, "POST", "/api/apps/" + appId + "/endpoints/" + epId + "/publish", Map.of());
            assertTrue(a.path("ok").asBoolean());
            assertTrue(b.path("ok").asBoolean());
            assertEquals(rev, a.path("publishedRevisionId").asString());
            assertEquals(rev, b.path("publishedRevisionId").asString());
        } finally {
            server.stop();
        }
    }

    private JsonNode send(int port, String method, String path, Object body) throws Exception {
        if ("POST".equals(method) && path.endsWith("/publish") && body instanceof Map<?, ?> map && map.isEmpty()) {
            body = Map.of("expectedRevisionId", send(port, "GET", path.substring(0, path.length() - 8), null).path("revisionId").asString());
        }
        HttpResponse<String> response = raw(port, method, path, body);
        assertTrue(response.statusCode() >= 200 && response.statusCode() < 300, response.statusCode() + " " + response.body());
        if (response.statusCode() == 204 || response.body().isBlank()) return mapper.nullNode();
        return mapper.readTree(response.body());
    }

    private HttpResponse<String> raw(int port, String method, String path, Object body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if (body == null) builder.method(method, HttpRequest.BodyPublishers.noBody());
        else builder.method(method, HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))).header("Content-Type", "application/json");
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static ConnectionTester okTester() {
        return request -> ConnectionTester.Probe.ok("16.15", 16, true);
    }

    private static VersionRegistry versions(Path dir) {
        return new VersionRegistry(dir.resolve("tested-versions.json"));
    }

    private static Map<String, Object> sourceBody() {
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("name", "pg");
        body.put("dbType", "postgresql");
        body.put("host", "127.0.0.1");
        body.put("port", 5432);
        body.put("database", "postgres");
        body.put("schema", "public");
        body.put("username", "lingye");
        body.put("password", "fixture-password-not-real");
        body.put("options", "sslmode=disable");
        return body;
    }

    private static Map<String, Object> endpoint(String name, String path, String sourceId, String sql) {
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("path", path);
        body.put("method", "POST");
        body.put("datasourceId", sourceId);
        body.put("jsonExample", "{}");
        body.put("params", List.of());
        body.put("sql", sql);
        body.put("timeoutSec", 5);
        body.put("maxReturnRows", 1000);
        body.put("maxAffectedRows", 1);
        body.put("responseShape", "object");
        body.put("responseTemplate", "{\"code\":\"x\",\"message\":\"y\",\"data\":{{data}}}");
        body.put("successCode", "0000");
        body.put("successMessage", "成功");
        body.put("failureCode", "9999");
        body.put("failureMessage", "失败");
        return body;
    }

    private static Map<String, Object> testBody(String sql, String sourceId) {
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("method", "POST");
        body.put("datasourceId", sourceId);
        body.put("sql", sql);
        body.put("params", List.of());
        body.put("payload", Map.of());
        body.put("timeoutSec", 5);
        body.put("maxReturnRows", 1000);
        body.put("maxAffectedRows", 1);
        return body;
    }

    static final class FakeSession implements SqlSession {
        @Override public void begin(int timeoutSeconds) {}
        @Override public QueryResult execute(String sql, List<Object> params, int timeoutSeconds, int maxRows) {
            return new QueryResult(List.of("v"), List.of(List.of(1)), 0, true);
        }
        @Override public void commit() {}
        @Override public boolean rollback() { return true; }
        @Override public void close() {}
    }
}
