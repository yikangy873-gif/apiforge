package com.lingye.server.contract;

import com.lingye.server.RuleException;
import com.lingye.server.support.IsolatedPostgres;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

/** 文件与 PostgreSQL 的发布冲突、迁移和存储失败保持同一条旧路由。 */
class CustomRoutePostgresTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void persistedRouteKeysFollowAppCodeAndRejectContradictoryRows(@TempDir Path dir) throws Exception {
        try (IsolatedPostgres pg = new IsolatedPostgres(dir.resolve("db"))) {
            String url = "jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres";
            Path data = dir.resolve("catalog");
            String app;
            String prefixed;
            String custom;
            Object prefixedRevision;
            Object customRevision;
            Object prefixedNumber;
            Object customNumber;
            try (Platform platform = Platform.openPostgres(data, url, "lingye", "fixture-password")) {
                app = app(platform, "before");
                String source = source(platform, pg.port);
                prefixed = publish(platform, app, endpoint(source, "prefixed", "POST", "/query", "prefixed", 201, "SELECT 1 AS n"));
                custom = publish(platform, app, endpoint(source, "custom", "POST", "/partner/query", "custom", 202, "SELECT 2 AS n"));
                prefixedRevision = platform.getEndpoint(app, prefixed).get("publishedRevisionId");
                customRevision = platform.getEndpoint(app, custom).get("publishedRevisionId");
                prefixedNumber = platform.getEndpoint(app, prefixed).get("publishedRevisionNumber");
                customNumber = platform.getEndpoint(app, custom).get("publishedRevisionNumber");
                platform.updateApp(app, json.valueToTree(Map.of("name", "after", "code", "after", "rowVersion", platform.getApp(app).get("rowVersion"))));
            }
            try (Connection connection = pg.connection(); var statement = connection.createStatement()) {
                try (ResultSet rows = statement.executeQuery("SELECT path_normalized, request_path FROM ly_active_route ORDER BY path_normalized")) {
                    assertTrue(rows.next());
                    assertEquals("/partner/query", rows.getString(1));
                    assertEquals("/partner/query", rows.getString(2));
                    assertTrue(rows.next());
                    assertEquals("/query", rows.getString(1));
                    assertEquals("/api/open/after/query", rows.getString(2));
                }
                statement.executeUpdate("UPDATE ly_endpoint SET runtime_json=jsonb_set(jsonb_set(runtime_json,'{pathMode}','\"prefixed\"'::jsonb),'{successHttpStatus}','200'::jsonb)");
                statement.executeUpdate("UPDATE ly_active_route SET snapshot_json=jsonb_set(jsonb_set(snapshot_json,'{pathMode}','\"prefixed\"'::jsonb),'{successHttpStatus}','200'::jsonb)");
            }
            try (Platform restarted = Platform.openPostgres(data, url, "lingye", "fixture-password")) {
                assertEquals(prefixedRevision, restarted.getEndpoint(app, prefixed).get("publishedRevisionId"));
                assertEquals(customRevision, restarted.getEndpoint(app, custom).get("publishedRevisionId"));
                assertEquals(prefixedNumber, restarted.getEndpoint(app, prefixed).get("publishedRevisionNumber"));
                assertEquals(customNumber, restarted.getEndpoint(app, custom).get("publishedRevisionNumber"));
                assertEquals(201, restarted.openHttp("POST", "/api/open/after/query", "{}", null, Map.of(), "local", "renamed").status());
                assertEquals(202, restarted.openHttp("POST", "/partner/query", "{}", null, Map.of(), "local", "custom").status());
                assertTrue(restarted.openHttp("POST", "/api/open/before/query", "{}", null, Map.of(), "local", "old").status() >= 400);
                assertEquals("custom", json.valueToTree(restarted.getEndpoint(app, custom).get("publishedContract")).path("pathMode").asString());
                try (Connection connection = pg.connection(); var statement = connection.createStatement()) {
                    statement.executeUpdate("UPDATE ly_active_route SET request_path='/contradictory/path' WHERE path_normalized='/partner/query'");
                }
                IllegalStateException error = assertThrows(IllegalStateException.class, () -> restarted.getEndpoint(app, custom));
                StringBuilder causes = new StringBuilder();
                for (Throwable current = error; current != null; current = current.getCause()) causes.append(current.getMessage());
                assertTrue(causes.toString().contains("路由路径不一致"), causes.toString());
            }
        }
    }

    @Test
    void fileAndPostgresConflictsStayCallable(@TempDir Path dir) throws Exception {
        try (IsolatedPostgres pg = new IsolatedPostgres(dir.resolve("db"))) {
            String url = "jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres";
            try (Platform file = Platform.open(dir.resolve("file"))) {
                String source = source(file, pg.port);
                assertConflictsAndCodeChange(file, source);
                String extraApp = app(file, "extra");
                String extra = publishReady(file, extraApp, endpoint(source, "extra", "POST", "/extra/new", "custom", 201, "SELECT 9 AS n"));
                Path catalog = dir.resolve("file/contract-catalog.json");
                catalog.toFile().setWritable(false, false);
                try {
                    IllegalStateException denied = assertThrows(IllegalStateException.class, () -> file.publish(extraApp, extra));
                    assertTrue(denied.getMessage().contains("无法保存目录"), denied.getMessage());
                } finally {
                    catalog.toFile().setWritable(true, false);
                }
                assertEquals(false, file.getEndpoint(extraApp, extra).get("published"));
                assertEquals(1, json.valueToTree(file.openInvoke("POST", "alpha/query", json.createObjectNode())).path("rows").get(0).path("n").asInt());
            }
            try (Platform first = Platform.openPostgres(dir.resolve("pg-a"), url, "lingye", "fixture-password");
                 Platform second = Platform.openPostgres(dir.resolve("pg-b"), url, "lingye", "fixture-password")) {
                String source = source(first, pg.port);
                assertConflictsAndCodeChange(first, source);
                String leftApp = app(first, "left");
                String rightApp = app(first, "right");
                String left = publishReady(first, leftApp, endpoint(source, "race", "POST", "/race/path", "custom", 201, "SELECT 11 AS n"));
                String right = publishReady(first, rightApp, endpoint(source, "race", "POST", "/race/path", "custom", 202, "SELECT 22 AS n"));
                var latch = new CountDownLatch(1);
                try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                    List<Future<Integer>> tasks = List.of(
                            executor.submit(() -> publishCode(first, leftApp, left, latch)),
                            executor.submit(() -> publishCode(second, rightApp, right, latch)));
                    latch.countDown();
                    int wins = 0;
                    int conflicts = 0;
                    for (Future<Integer> task : tasks) {
                        int code = task.get();
                        if (code == 200) wins++;
                        else if (code == 409) conflicts++;
                    }
                    assertEquals(1, wins);
                    assertEquals(1, conflicts);
                }
                int winner = json.valueToTree(first.openHttp("POST", "/race/path", "{}", null, Map.of(), "127.0.0.1", "race").body()).path("rows").get(0).path("n").asInt();
                assertTrue(winner == 11 || winner == 22, "winner=" + winner);
                String blockedApp = app(first, "blocked");
                String blocked = publishReady(first, blockedApp, endpoint(source, "blocked", "POST", "/blocked/path", "custom", 207, "SELECT 7 AS n"));
                try (Connection connection = pg.connection(); var statement = connection.createStatement()) {
                    statement.execute("CREATE FUNCTION reject_route() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RAISE EXCEPTION ''fixture route failure''; END'");
                    statement.execute("CREATE TRIGGER reject_route BEFORE INSERT ON ly_active_route FOR EACH ROW EXECUTE FUNCTION reject_route()");
                }
                try {
                    assertThrows(IllegalStateException.class, () -> first.publish(blockedApp, blocked));
                    assertEquals(false, first.getEndpoint(blockedApp, blocked).get("published"));
                    assertEquals(winner, json.valueToTree(first.openHttp("POST", "/race/path", "{}", null, Map.of(), "127.0.0.1", "race-again").body()).path("rows").get(0).path("n").asInt());
                } finally {
                    try (Connection connection = pg.connection(); var statement = connection.createStatement()) {
                        statement.execute("DROP TRIGGER reject_route ON ly_active_route");
                    }
                }
                try (Connection connection = pg.connection()) {
                    connection.setAutoCommit(false);
                    assertSqlState(connection, "UPDATE ly_endpoint_revision SET success_http_status=204", "23514");
                    assertSqlState(connection, "UPDATE ly_endpoint_revision SET success_http_status=205", "23514");
                    try (var statement = connection.createStatement()) {
                        assertTrue(statement.executeUpdate("UPDATE ly_endpoint_revision SET success_http_status=201 WHERE id=(SELECT id FROM ly_endpoint_revision LIMIT 1)") >= 1);
                    }
                    connection.rollback();
                }
            }
            try (Platform restarted = Platform.openPostgres(dir.resolve("pg-a"), url, "lingye", "fixture-password")) {
                Platform.InvocationResponse response = restarted.openHttp("POST", "/race/path", "{}", null, Map.of(), "127.0.0.1", "restart");
                int value = json.valueToTree(response.body()).path("rows").get(0).path("n").asInt();
                assertTrue(value == 11 || value == 22);
                assertEquals(value == 11 ? 201 : 202, response.status());
            }
        }
    }

    @Test
    void v3RowsKeepIdentityAndReject204(@TempDir Path dir) throws Exception {
        try (IsolatedPostgres pg = new IsolatedPostgres(dir.resolve("db"))) {
            String url = "jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres";
            Path data = dir.resolve("legacy");
            String revisionId;
            String stamp;
            long revisionNumber;
            String runtime;
            try (Platform file = Platform.open(data)) {
                String app = app(file, "legacy");
                String source = source(file, pg.port);
                String id = publish(file, app, endpoint(source, "item", "POST", "/item", "prefixed", null, "SELECT 1 AS n"));
                Map<String, Object> detail = file.getEndpoint(app, id);
                revisionId = (String) detail.get("revisionId");
                revisionNumber = ((Number) detail.get("revisionNumber")).longValue();
                stamp = json.readTree(Files.readString(data.resolve("contract-catalog.json"))).path("endpoints").get(0).path("publishedStamp").asString();
                assertEquals(1L, revisionNumber);
                assertFalse(stamp.isBlank());
            }
            Flyway.configure().dataSource(url, "lingye", "fixture-password").locations("classpath:db/migration").target(MigrationVersion.fromVersion("3")).load().migrate();
            ObjectNode catalog = (ObjectNode) json.readTree(Files.readString(data.resolve("contract-catalog.json")));
            stripRoute(catalog);
            runtime = seedV3(pg, catalog);
            Flyway.configure().dataSource(url, "lingye", "fixture-password").locations("classpath:db/migration").load().migrate();
            try (Connection connection = pg.connection(); var statement = connection.createStatement()) {
                try (ResultSet versions = statement.executeQuery("SELECT version FROM flyway_schema_history ORDER BY installed_rank")) {
                    StringBuilder seen = new StringBuilder();
                    while (versions.next()) seen.append(versions.getString(1)).append(',');
                    assertEquals("1,2,3,4,5,6,7,8,9,10,11,", seen.toString());
                }
                try (ResultSet row = statement.executeQuery("SELECT id::text, runtime_json::text, path_mode, success_http_status, path FROM ly_endpoint_revision")) {
                    assertTrue(row.next());
                    assertEquals(revisionId, row.getString(1));
                    assertEquals(json.readTree(runtime), json.readTree(row.getString(2)));
                    assertEquals("prefixed", row.getString(3));
                    assertEquals(200, row.getInt(4));
                    assertEquals("/item", row.getString(5));
                    assertFalse(row.next(), "V5 copies the draft and must not insert another revision row");
                }
                try (ResultSet draft = statement.executeQuery("SELECT count(*) FROM ly_endpoint_draft_state")) {
                    assertTrue(draft.next());
                    assertEquals(1, draft.getInt(1));
                }
                try (ResultSet route = statement.executeQuery("SELECT a.path_normalized, a.request_path, e.runtime_json->>'publishedStamp', a.snapshot_json->>'stamp' FROM ly_active_route a JOIN ly_endpoint e ON e.id=a.endpoint_id")) {
                    assertTrue(route.next());
                    assertEquals("/item", route.getString(1));
                    assertEquals("/api/open/legacy/item", route.getString(2));
                    assertEquals(stamp, route.getString(3));
                    assertEquals(stamp, route.getString(4));
                }
                connection.setAutoCommit(false);
                assertSqlState(connection, "UPDATE ly_endpoint_revision SET success_http_status=204", "23514");
                connection.rollback();
            }
            try (Platform loaded = Platform.openPostgres(data, url, "lingye", "fixture-password")) {
                String app = (String) loaded.listApps().get(0).get("id");
                String id = (String) loaded.listEndpoints(app).get(0).get("id");
                Map<String, Object> detail = loaded.getEndpoint(app, id);
                assertEquals(revisionId, detail.get("revisionId"));
                assertEquals(revisionNumber, ((Number) detail.get("revisionNumber")).longValue());
                assertEquals("prefixed", detail.get("pathMode"));
                assertEquals(200, ((Number) detail.get("successHttpStatus")).intValue());
                assertEquals("/api/open/legacy/item", detail.get("requestPath"));
                assertEquals("/item", json.valueToTree(detail.get("publishedContract")).path("path").asString());
                Platform.InvocationResponse response = loaded.openHttp("POST", "/api/open/legacy/item", "{}", null, Map.of(), "127.0.0.1", "v3");
                assertEquals(200, response.status());
                assertEquals(1, json.valueToTree(response.body()).path("rows").get(0).path("n").asInt());
                loaded.createApp(json.valueToTree(Map.of("name", "persist", "code", "persist")));
                try (Connection connection = pg.connection(); var statement = connection.createStatement();
                     ResultSet rows = statement.executeQuery("SELECT count(*) FROM ly_endpoint_revision")) {
                    assertTrue(rows.next());
                    assertEquals(1, rows.getInt(1), "迁移后保存目录不能重复插入已保留的旧发布快照");
                }
            }
        }
    }

    private void assertConflictsAndCodeChange(Platform platform, String source) {
        String alpha = app(platform, "alpha");
        String beta = app(platform, "beta");
        String prefixed = publish(platform, alpha, endpoint(source, "query", "POST", "/query", "prefixed", null, "SELECT 1 AS n"));
        String custom = publish(platform, alpha, endpoint(source, "stay", "POST", "/keep/custom", "custom", 201, "SELECT 3 AS n"));
        publish(platform, alpha, endpoint(source, "getter", "GET", "/shared/both", "custom", 200, "SELECT 1 AS kind"));
        publish(platform, alpha, endpoint(source, "poster", "POST", "/shared/both", "custom", 202, "SELECT 2 AS kind"));
        publish(platform, beta, endpoint(source, "hold", "POST", "/api/open/taken/query", "custom", 207, "SELECT 8 AS n"));
        String other = publishReady(platform, beta, endpoint(source, "taken", "POST", "/api/open/alpha/query", "custom", 226, "SELECT 8 AS n"));
        RuleException samePath = assertThrows(RuleException.class, () -> platform.publish(beta, other));
        assertEquals(409, samePath.status);
        assertEquals(false, platform.getEndpoint(beta, other).get("published"));
        assertEquals(1, json.valueToTree(platform.openInvoke("POST", "alpha/query", json.createObjectNode())).path("rows").get(0).path("n").asInt());
        String duplicate = publishReady(platform, beta, endpoint(source, "dup", "POST", "/keep/custom", "custom", 200, "SELECT 4 AS n"));
        RuleException customConflict = assertThrows(RuleException.class, () -> platform.publish(beta, duplicate));
        assertEquals(409, customConflict.status);
        Platform.InvocationResponse stayed = platform.openHttp("POST", "/keep/custom", "{}", null, Map.of(), "127.0.0.1", "stay");
        assertEquals(201, stayed.status());
        assertEquals(3, json.valueToTree(stayed.body()).path("rows").get(0).path("n").asInt());
        Platform.InvocationResponse got = platform.openHttp("GET", "/shared/both", null, null, Map.of(), "127.0.0.1", "get");
        Platform.InvocationResponse posted = platform.openHttp("POST", "/shared/both", "{}", null, Map.of(), "127.0.0.1", "post");
        assertEquals(1, json.valueToTree(got.body()).path("rows").get(0).path("kind").asInt());
        assertEquals(2, json.valueToTree(posted.body()).path("rows").get(0).path("kind").asInt());
        Object versionBeforeConflict = platform.getApp(alpha).get("rowVersion");
        RuleException renamed = assertThrows(RuleException.class, () -> platform.updateApp(alpha, json.valueToTree(Map.of("name", "alpha", "code", "taken", "rowVersion", platform.getApp(alpha).get("rowVersion")))));
        assertEquals(409, renamed.status);
        assertEquals("alpha", platform.getApp(alpha).get("code"));
        assertEquals(versionBeforeConflict, platform.getApp(alpha).get("rowVersion"));
        assertEquals(1, json.valueToTree(platform.openInvoke("POST", "alpha/query", json.createObjectNode())).path("rows").get(0).path("n").asInt());
        assertEquals("alpha2", platform.updateApp(alpha, json.valueToTree(Map.of("name", "alpha", "code", "alpha2", "rowVersion", platform.getApp(alpha).get("rowVersion")))).get("code"));
        assertEquals(1, json.valueToTree(platform.openHttp("POST", "/api/open/alpha2/query", "{}", null, Map.of(), "127.0.0.1", "moved").body()).path("rows").get(0).path("n").asInt());
        assertTrue(platform.openHttp("POST", "/api/open/alpha/query", "{}", null, Map.of(), "127.0.0.1", "old").status() >= 400);
        Platform.InvocationResponse customAfter = platform.openHttp("POST", "/keep/custom", "{}", null, Map.of(), "127.0.0.1", "custom");
        assertEquals(201, customAfter.status());
        assertEquals("/keep/custom", platform.getEndpoint(alpha, custom).get("requestPath"));
        assertEquals("/api/open/alpha2/query", platform.getEndpoint(alpha, prefixed).get("requestPath"));
        platform.updateApp(alpha, json.valueToTree(Map.of("name", "alpha", "code", "alpha", "rowVersion", platform.getApp(alpha).get("rowVersion"))));
    }

    private int publishCode(Platform platform, String app, String id, CountDownLatch latch) throws Exception {
        latch.await();
        try {
            return Boolean.TRUE.equals(platform.publish(app, id).get("ok")) ? 200 : 0;
        } catch (RuleException error) {
            return error.status;
        }
    }

    private String publish(Platform platform, String app, ObjectNode body) {
        String id = publishReady(platform, app, body);
        assertEquals(true, platform.publish(app, id).get("ok"), body.path("name").asString());
        return id;
    }

    private String publishReady(Platform platform, String app, ObjectNode body) {
        String id = (String) platform.createEndpoint(app, body).get("id");
        assertEquals("passed", platform.testEndpoint(app, id, json.createObjectNode()).get("outcome"), body.path("name").asString());
        return id;
    }

    private ObjectNode endpoint(String source, String name, String method, String path, String mode, Integer status, String sql) {
        ObjectNode node = json.createObjectNode();
        node.put("name", name);
        node.put("method", method);
        node.put("path", path);
        node.put("pathMode", mode);
        node.put("datasourceId", source);
        node.put("sql", sql);
        node.putArray("params");
        if (status != null) node.put("successHttpStatus", status);
        return node;
    }

    private String app(Platform platform, String code) {
        return (String) platform.createApp(json.valueToTree(Map.of("name", code, "code", code))).get("id");
    }

    private String source(Platform platform, int port) {
        Map<String, Object> source = Map.of("name", "pg" + port, "dbType", "postgresql", "host", "127.0.0.1", "port", port,
                "database", "postgres", "schema", "public", "username", "lingye", "password", "fixture-password");
        assertEquals(true, platform.testConnection(json.valueToTree(source)).get("ok"));
        return (String) platform.createSource(json.valueToTree(source)).get("id");
    }

    private void stripRoute(JsonNode node) {
        if (node instanceof ObjectNode object) {
            object.remove("pathMode");
            object.remove("successHttpStatus");
            object.remove("requestPath");
            object.properties().forEach(entry -> stripRoute(entry.getValue()));
        } else if (node != null && node.isArray()) node.forEach(this::stripRoute);
    }

    private String seedV3(IsolatedPostgres pg, ObjectNode catalog) throws Exception {
        JsonNode app = catalog.path("apps").get(0);
        JsonNode source = catalog.path("sources").get(0);
        JsonNode endpoint = catalog.path("endpoints").get(0);
        JsonNode snapshot = endpoint.path("publishedSnapshot");
        String revisionRuntime = json.writeValueAsString(snapshot);
        try (Connection connection = pg.connection()) {
            connection.setAutoCommit(false);
            UUID credential = UUID.randomUUID();
            UUID sourceRevision = UUID.randomUUID();
            UUID testRun = UUID.randomUUID();
            UUID release = UUID.randomUUID();
            UUID route = UUID.randomUUID();
            insert(connection, "INSERT INTO ly_app(id,name,code,runtime_json) VALUES (?,?,?,?::jsonb)",
                    UUID.fromString(app.path("id").asString()), app.path("name").asString(), app.path("code").asString(), json.writeValueAsString(app));
            insert(connection, "INSERT INTO ly_credential(id,kind,name,secret_ref) VALUES (?,'db_password',?,?)",
                    credential, "legacy-source", "meta-revision:legacy");
            insert(connection, "INSERT INTO ly_datasource(id,name,db_type,row_version,runtime_json) VALUES (?,?,?,?,?::jsonb)",
                    UUID.fromString(source.path("id").asString()), source.path("name").asString(), source.path("dbType").asString("postgresql"), source.path("configVersion").asLong(1), json.writeValueAsString(source));
            insert(connection, "INSERT INTO ly_datasource_revision(id,datasource_id,revision_no,host,port,database_name,schema_name,username,options,credential_id,status,runtime_json) VALUES (?,?,?,?,?,?,?,?,?,?,?,?::jsonb)",
                    sourceRevision, UUID.fromString(source.path("id").asString()), source.path("configVersion").asLong(1), source.path("host").asString(), source.path("port").asInt(),
                    source.path("database").asString(), source.path("schema").asString(), source.path("username").asString(), source.path("options").asString(""), credential,
                    source.path("status").asString(), json.writeValueAsString(source));
            insert(connection, "INSERT INTO ly_datasource_active(datasource_id,revision_id) VALUES (?,?)",
                    UUID.fromString(source.path("id").asString()), sourceRevision);
            insert(connection, "INSERT INTO ly_endpoint(id,app_id,name,row_version,runtime_json) VALUES (?,?,?,?,?::jsonb)",
                    UUID.fromString(endpoint.path("id").asString()), UUID.fromString(app.path("id").asString()), endpoint.path("name").asString(), endpoint.path("rowVersion").asLong(1), json.writeValueAsString(endpoint));
            insert(connection, """
                    INSERT INTO ly_endpoint_revision(id,endpoint_id,revision_no,method,path,content_type,sql_text,params_json,response_shape,response_template,success_code,success_message,failure_code,failure_message,datasource_id,datasource_rev_id,timeout_sec,max_return_rows,max_affected_rows,config_fingerprint,runtime_json,mode,workflow_json,response_encoding)
                    VALUES (?,?,?,?,?,?,?,?::jsonb,?,?,?,?,?,?,?,?,?,?,?,?,?::jsonb,?,?::jsonb,?)
                    """,
                    UUID.fromString(snapshot.path("revisionId").asString()), UUID.fromString(endpoint.path("id").asString()), 1, snapshot.path("method").asString(), snapshot.path("path").asString(),
                    snapshot.path("contentType").asString("application/json"), snapshot.path("sql").asString(), snapshot.path("params").toString(), snapshot.path("responseShape").asString("rows"),
                    snapshot.path("responseTemplate").asString(""), snapshot.path("successCode").asString("0000"), snapshot.path("successMessage").asString("成功"), snapshot.path("failureCode").asString("9999"),
                    snapshot.path("failureMessage").asString("失败"), UUID.fromString(source.path("id").asString()), sourceRevision, snapshot.path("timeoutSec").asInt(5), snapshot.path("maxReturnRows").asInt(1000),
                    snapshot.path("maxAffectedRows").asInt(1), "legacy-fingerprint", revisionRuntime, snapshot.path("mode").asString("script"), "{}", snapshot.path("responseEncoding").asString("legacy"));
            insert(connection, "INSERT INTO ly_endpoint_draft(endpoint_id,revision_id,row_version) VALUES (?,?,?)",
                    UUID.fromString(endpoint.path("id").asString()), UUID.fromString(snapshot.path("revisionId").asString()), endpoint.path("rowVersion").asLong(1));
            insert(connection, "INSERT INTO ly_test_run(id,revision_id,outcome,transaction_status,message) VALUES (?,?,'passed','committed','legacy')",
                    testRun, UUID.fromString(snapshot.path("revisionId").asString()));
            insert(connection, "INSERT INTO ly_release(id,endpoint_id,revision_id,test_run_id,action,result) VALUES (?,?,?,?,'publish','success')",
                    release, UUID.fromString(endpoint.path("id").asString()), UUID.fromString(snapshot.path("revisionId").asString()), testRun);
            insert(connection, "INSERT INTO ly_active_route(id,app_id,app_code,method,path_normalized,endpoint_id,release_id,revision_id,snapshot_json) VALUES (?,?,?,?,?,?,?,?,?::jsonb)",
                    route, UUID.fromString(app.path("id").asString()), app.path("code").asString(), snapshot.path("method").asString(), snapshot.path("path").asString(),
                    UUID.fromString(endpoint.path("id").asString()), release, UUID.fromString(snapshot.path("revisionId").asString()), json.writeValueAsString(snapshot));
            connection.commit();
        }
        return revisionRuntime;
    }

    private static void insert(Connection connection, String sql, Object... args) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
            statement.executeUpdate();
        }
    }

    private static void assertSqlState(Connection connection, String sql, String state) throws SQLException {
        SQLException error = assertThrows(SQLException.class, () -> connection.createStatement().executeUpdate(sql));
        assertEquals(state, error.getSQLState(), error.getMessage());
        connection.rollback();
    }
}
