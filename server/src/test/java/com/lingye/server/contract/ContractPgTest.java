package com.lingye.server.contract;

import com.lingye.server.support.TestServer;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.lingye.server.sql.SqlTextTest;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import com.lingye.server.support.TestPaths;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

public class ContractPgTest {
    private static final String PASSWORD = "fixture-password-not-real";

    @Test
    void httpTestRunsSectionEightWithAndDoesNotCommit(@TempDir Path dir) throws Exception {
        Path bin = TestPaths.pgBin();
        assertTrue(Files.isExecutable(bin.resolve("initdb")));
        int pgPort;
        try (ServerSocket socket = new ServerSocket(0)) { pgPort = socket.getLocalPort(); }
        Path data = dir.resolve("pg");
        ProcessBuilder init = new ProcessBuilder(bin.resolve("initdb").toString(), "-D", data.toString(), "--username=lingye", "--auth-local=trust", "--auth-host=trust", "--encoding=UTF8");
        init.redirectErrorStream(true);
        Process initProc = init.start();
        String initLog = new String(initProc.getInputStream().readAllBytes());
        assertEquals(0, initProc.waitFor(), initLog);
        ProcessBuilder start = new ProcessBuilder(bin.resolve("pg_ctl").toString(), "-D", data.toString(), "-l", dir.resolve("pg.log").toString(), "-w", "-o",
                "-p " + pgPort + " -k " + dir + " -c listen_addresses=127.0.0.1 -c unix_socket_directories=" + dir, "start");
        start.redirectErrorStream(true);
        Process startProc = start.start();
        String startLog = new String(startProc.getInputStream().readAllBytes());
        assertEquals(0, startProc.waitFor(), startLog);
        ObjectMapper mapper = new ObjectMapper();
        HttpClient http = HttpClient.newHttpClient();
        TestServer server = new TestServer(Platform.open(dir.resolve("app")));
        int port = server.start(0);
        try {
            try (Connection connection = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + pgPort + "/postgres", "lingye", PASSWORD);
                 Statement statement = connection.createStatement()) {
                statement.execute("CREATE TABLE bfm_area(area_id int, parent_id int, grade text)");
                statement.execute("CREATE TABLE bfm_org(org_id int, area_id int)");
                statement.execute("CREATE TABLE bfm_staff_org(staff_id numeric, org_id int, state text)");
                statement.execute("CREATE TABLE ids_order(order_id int, create_org_id int, create_staff_id int)");
                statement.execute("INSERT INTO bfm_area VALUES (10, null, 'C3')");
                statement.execute("INSERT INTO bfm_org VALUES (1, 10)");
                statement.execute("INSERT INTO bfm_staff_org VALUES (7, 1, 'A')");
                statement.execute("INSERT INTO ids_order VALUES (9, 1, 2)");
                statement.execute("CREATE TABLE lingye_probe(id int primary key)");
            }
            JsonNode app = call(http, mapper, port, "POST", "/api/apps", Map.of("name", "withapp", "code", "withapp"));
            Map<String, Object> source = new LinkedHashMap<>();
            source.put("name", "local");
            source.put("dbType", "postgresql");
            source.put("host", "127.0.0.1");
            source.put("port", pgPort);
            source.put("database", "postgres");
            source.put("schema", "public");
            source.put("username", "lingye");
            source.put("password", PASSWORD);
            source.put("options", "");
            JsonNode tested = call(http, mapper, port, "POST", "/api/datasources/test-connection", source);
            assertTrue(tested.path("ok").asBoolean(), tested.toString());
            JsonNode saved = call(http, mapper, port, "POST", "/api/datasources", source);
            assertEquals("connected", saved.path("status").asString());
            assertFalse(saved.has("password"));
            String sql = SqlTextTest.sample();
            Map<String, Object> endpoint = new LinkedHashMap<>();
            endpoint.put("name", "with");
            endpoint.put("path", "/manual");
            endpoint.put("method", "POST");
            endpoint.put("datasourceId", saved.path("id").asString());
            endpoint.put("jsonExample", "{\"staffId\":999,\"orderId\":999}");
            endpoint.put("params", List.of(
                    Map.of("sourceKey", "staffId", "name", "staffId", "type", "integer", "required", true),
                    Map.of("sourceKey", "orderId", "name", "orderId", "type", "integer", "required", true)));
            endpoint.put("sql", sql);
            endpoint.put("timeoutSec", 10);
            endpoint.put("maxReturnRows", 10);
            endpoint.put("maxAffectedRows", 1);
            JsonNode created = call(http, mapper, port, "POST", "/api/apps/" + app.path("id").asString() + "/endpoints", endpoint);
            assertTrue(created.path("sql").asString().contains(":staffId::numeric"));
            Map<String, Object> run = new LinkedHashMap<>(endpoint);
            run.put("payload", Map.of("staffId", 7, "orderId", 9));
            JsonNode result = call(http, mapper, port, "POST", "/api/apps/" + app.path("id").asString() + "/endpoints/" + created.path("id").asString() + "/test", run);
            assertEquals(false, result.path("committed").asBoolean());
            // S06：测试成功也必须如实 rolled_back
            assertEquals("passed", result.path("outcome").asString());
            assertEquals(true, result.path("rolledBack").asBoolean());
            assertEquals("rolled_back", result.path("transactionStatus").asString());
            assertTrue(result.path("limitExceeded").isNull());
            assertEquals("manualrecovery", result.path("outputFields").get(0).asString());
            assertEquals(1, result.path("result").path("statementIndex").asInt());
            assertEquals("manualrecovery", result.path("result").path("columns").get(0).path("name").asString());
            assertEquals(1, result.path("result").path("rows").size());
            assertEquals(200, result.path("responsePreview").path("status").asInt());
            assertEquals(result.path("result").path("rows"), result.path("responsePreview").path("body").path("rows"));
            assertEquals(1, result.path("statements").size());
            assertEquals("success", result.path("statements").get(0).path("status").asString());
            JsonNode stored = call(http, mapper, port, "GET", "/api/apps/" + app.path("id").asString() + "/endpoints/" + created.path("id").asString(), null);
            assertEquals("passed", stored.path("testStatus").asString());
            assertTrue(stored.path("sql").asString().contains(":staffId::numeric"));
            assertFalse(stored.toString().contains(PASSWORD));
            assertFalse(stored.path("lastTest").has("result"));
            assertFalse(stored.path("lastTest").has("responsePreview"));
            Map<String, Object> write = new LinkedHashMap<>();
            write.put("method", "POST");
            write.put("datasourceId", saved.path("id").asString());
            write.put("sql", "INSERT INTO lingye_probe(id) VALUES (5)");
            write.put("params", List.of());
            write.put("payload", Map.of());
            write.put("timeoutSec", 5);
            write.put("maxReturnRows", 10);
            write.put("maxAffectedRows", 10);
            JsonNode inserted = call(http, mapper, port, "POST", "/api/apps/" + app.path("id").asString() + "/endpoints/" + created.path("id").asString() + "/test", write);
            assertEquals(false, inserted.path("committed").asBoolean());
            assertEquals("passed", inserted.path("outcome").asString());
            try (Connection connection = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + pgPort + "/postgres", "lingye", PASSWORD);
                 Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery("SELECT count(*) FROM lingye_probe")) {
                assertTrue(rows.next());
                assertEquals(0, rows.getInt(1));
            }
            String testPath = "/api/apps/" + app.path("id").asString() + "/endpoints/" + created.path("id").asString() + "/test";
            write.put("sql", "SELECT 2 * 3 AS product");
            JsonNode product = call(http, mapper, port, "POST", testPath, write);
            assertEquals(6, product.path("result").path("rows").get(0).path("product").asInt());
            assertEquals("number", product.path("result").path("columns").get(0).path("jsonType").asString());
            assertEquals("int4", product.path("result").path("columns").get(0).path("dbType").asString());
            for (String prefix : List.of("", "SELECT 99 AS earlier; ")) {
                write.put("sql", prefix + "INSERT INTO lingye_probe(id) VALUES (5) RETURNING id");
                JsonNode returning = call(http, mapper, port, "POST", testPath, write);
                assertEquals("passed", returning.path("outcome").asString(), returning.toString());
                assertEquals(prefix.isEmpty() ? 1 : 2, returning.path("result").path("statementIndex").asInt());
                assertEquals(5, returning.path("result").path("rows").get(0).path("id").asInt());
                assertEquals("id", returning.path("outputFields").get(0).asString());
            }
            write.put("sql", "SELECT id FROM lingye_probe WHERE id = 999");
            JsonNode empty = call(http, mapper, port, "POST", testPath, write);
            assertEquals(1, empty.path("result").path("statementIndex").asInt());
            assertEquals(0, empty.path("result").path("rows").size());
            assertEquals("id", empty.path("result").path("columns").get(0).path("name").asString());
            write.put("sql", "SELECT NULL::text AS empty_value");
            JsonNode nil = call(http, mapper, port, "POST", testPath, write);
            assertTrue(nil.path("result").path("rows").get(0).path("empty_value").isNull());
            write.put("sql", "SELECT i AS id FROM generate_series(1, 101) i");
            write.put("maxReturnRows", 200);
            JsonNode capped = call(http, mapper, port, "POST", testPath, write);
            assertEquals("passed", capped.path("outcome").asString(), capped.toString());
            assertEquals(100, capped.path("result").path("rows").size());
            assertEquals(101, capped.path("result").path("rowCount").asInt());
            assertTrue(capped.path("result").path("previewTruncated").asBoolean());
            assertEquals(101, capped.path("responsePreview").path("body").path("rows").size());
            write.put("maxReturnRows", 100);
            JsonNode executionLimit = call(http, mapper, port, "POST", testPath, write);
            assertEquals("failed", executionLimit.path("outcome").asString());
            assertEquals("maxReturnRows", executionLimit.path("limitExceeded").asString());
            write.put("sql", "SELECT repeat('x', 270000) AS large_value");
            JsonNode oversized = call(http, mapper, port, "POST", testPath, write);
            assertTrue(oversized.path("responsePreview").path("omitted").asBoolean());
            assertTrue(oversized.path("responsePreview").path("body").isNull());
            write.put("sql", "INSERT INTO lingye_probe(id) VALUES (5); SELECT missing FROM nonexistent; SELECT 1 AS skipped");
            JsonNode failure = call(http, mapper, port, "POST", testPath, write);
            assertTrue(failure.path("rolledBack").asBoolean());
            assertEquals("skipped", failure.path("statements").get(2).path("status").asString());
            assertEquals(0, failure.path("result").path("rows").size());
            assertTrue(failure.path("result").path("statementIndex").isNull());
            write.put("sql", "SELECT 1, 2");
            JsonNode duplicateLabels = call(http, mapper, port, "POST", testPath, write);
            assertEquals("failed", duplicateLabels.path("outcome").asString());
            assertTrue(duplicateLabels.path("message").asString().contains("重复"));
            String catalog = Files.readString(dir.resolve("app/contract-catalog.json"));
            String audit = Files.readString(dir.resolve("app/audit.log"));
            assertFalse(catalog.contains(PASSWORD));
            assertFalse(audit.contains(PASSWORD));
        } finally {
            server.stop();
            new ProcessBuilder(bin.resolve("pg_ctl").toString(), "-D", data.toString(), "-m", "immediate", "stop").start().waitFor();
        }
    }

    private static JsonNode call(HttpClient http, ObjectMapper mapper, int port, String method, String path, Object body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if (body == null) builder.method(method, HttpRequest.BodyPublishers.noBody());
        else builder.method(method, HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))).header("Content-Type", "application/json");
        HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        assertTrue(response.statusCode() >= 200 && response.statusCode() < 300, response.statusCode() + " " + response.body());
        return mapper.readTree(response.body());
    }
}
