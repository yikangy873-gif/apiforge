package com.lingye.server.datasource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.lingye.server.api.ApiService;
import com.lingye.server.sql.ExecutionReport;
import com.lingye.server.sql.JdbcSqlSession;
import com.lingye.server.sql.ScriptExecutor;
import com.lingye.server.sql.ScriptPolicy;
import com.lingye.server.sql.SqlTextTest;
import com.lingye.server.store.Catalog;
import java.net.ServerSocket;
import java.nio.file.Files;
import com.lingye.server.support.TestPaths;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class PgLocalTest {
    @Test
    void livePostgres16IsNotTreatedAs12AndWithSampleRuns(@TempDir Path dir) throws Exception {
        Path bin = TestPaths.pgBin();
        assertTrue(Files.isExecutable(bin.resolve("initdb")), "本机没有 PostgreSQL 16 的 initdb");
        int port;
        try (ServerSocket socket = new ServerSocket(0)) { port = socket.getLocalPort(); }
        Path data = dir.resolve("pg");
        ProcessBuilder init = new ProcessBuilder(bin.resolve("initdb").toString(), "-D", data.toString(), "--username=lingye", "--auth-local=trust", "--auth-host=trust", "--encoding=UTF8");
        init.redirectErrorStream(true);
        Process initProc = init.start();
        String initLog = new String(initProc.getInputStream().readAllBytes());
        assertEquals(0, initProc.waitFor(), initLog);
        ProcessBuilder start = new ProcessBuilder(bin.resolve("pg_ctl").toString(), "-D", data.toString(), "-l", dir.resolve("pg.log").toString(), "-w", "-o",
                "-p " + port + " -k " + dir + " -c listen_addresses=127.0.0.1 -c unix_socket_directories=" + dir, "start");
        start.redirectErrorStream(true);
        Process startProc = start.start();
        String startLog = new String(startProc.getInputStream().readAllBytes());
        assertEquals(0, startProc.waitFor(), startLog);
        try {
            String password = "fixture-password-not-real";
            try (Connection connection = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + port + "/postgres", "lingye", password);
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
            Catalog catalog = new Catalog();
            Catalog.FileCatalog files = new Catalog.FileCatalog(dir.resolve("catalog.json"));
            VersionRegistry versions = new VersionRegistry(dir.resolve("tested-versions.json"));
            AuditLog audit = new AuditLog();
            DataSourceService sources = new DataSourceService(catalog, files, SecretBox.load(dir), new PgConnectionTester(), versions, audit);
            DataSourceService.Draft draft = new DataSourceService.Draft("local", "PostgreSQL", "127.0.0.1", port, "postgres", "public", "lingye", password, Map.of());
            Map<String, Object> tested = sources.test(null, draft, true);
            assertEquals(Boolean.TRUE, tested.get("ok"));
            int serverMajor;
            try (var connection = java.sql.DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + port + "/postgres", "lingye", password)) {
                serverMajor = connection.getMetaData().getDatabaseMajorVersion();
            }
            assertTrue(versions.compatible(serverMajor));
            assertFalse(versions.compatible(serverMajor == 12 ? 16 : 12));
            sources.create(draft);
            String stored = Files.readString(dir.resolve("catalog.json"));
            assertFalse(stored.contains(password));
            assertTrue(audit.lines().stream().noneMatch(line -> line.contains(password)));

            Catalog.Source source = sources.requireSource(String.valueOf(sources.list().get(0).get("id")));
            try (JdbcSqlSession session = new JdbcSqlSession(PgConnections.open(source.host(), source.port(), source.database(), source.username(), password, source.options()), source.schema())) {
                ScriptPolicy.Prepared prepared = ScriptPolicy.prepare(SqlTextTest.sample(), "GET", null);
                ExecutionReport report = ScriptExecutor.execute(prepared, Map.of("staffId", 7, "orderId", 9), new ScriptExecutor.Limits(10, 10, 10), session, true);
                assertTrue(report.ok(), String.valueOf(report));
                assertEquals(1, report.steps().size());
                assertEquals(java.util.List.of("manualrecovery"), report.steps().get(0).columns());
                assertEquals("1", String.valueOf(report.steps().get(0).rows().get(0).get(0)));
            }
            try (JdbcSqlSession session = new JdbcSqlSession(PgConnections.open("127.0.0.1", port, "postgres", "lingye", password, Map.of()), "public")) {
                ExecutionReport left = ScriptExecutor.execute(ScriptPolicy.prepare(
                        "SELECT s.staff_id, o.org_id FROM bfm_staff_org s LEFT JOIN bfm_org o ON s.org_id = o.org_id AND o.org_id IS NULL",
                        "GET", null), Map.of(), new ScriptExecutor.Limits(10, 10, 10), session, false);
                assertTrue(left.ok(), String.valueOf(left));
                assertNull(left.steps().get(0).rows().get(0).get(1));
            }
            try (JdbcSqlSession session = new JdbcSqlSession(PgConnections.open("127.0.0.1", port, "postgres", "lingye", password, Map.of()), "public")) {
                ExecutionReport right = ScriptExecutor.execute(ScriptPolicy.prepare(
                        "SELECT o.org_id, s.staff_id FROM bfm_org o RIGHT JOIN bfm_staff_org s ON o.org_id = s.org_id AND s.staff_id IS NULL",
                        "GET", null), Map.of(), new ScriptExecutor.Limits(10, 10, 10), session, false);
                assertTrue(right.ok(), String.valueOf(right));
                assertNull(right.steps().get(0).rows().get(0).get(0));
            }
            try (JdbcSqlSession session = new JdbcSqlSession(PgConnections.open("127.0.0.1", port, "postgres", "lingye", password, Map.of()), "public")) {
                ExecutionReport union = ScriptExecutor.execute(ScriptPolicy.prepare(
                        "SELECT staff_id, org_id FROM bfm_staff_org UNION SELECT staff_id, org_id FROM bfm_staff_org",
                        "GET", null), Map.of(), new ScriptExecutor.Limits(10, 10, 10), session, false);
                assertTrue(union.ok(), String.valueOf(union));
                assertEquals(java.util.List.of("staff_id", "org_id"), union.steps().get(0).columns());
                assertEquals(1, union.steps().get(0).rows().size());
            }
            try (JdbcSqlSession session = new JdbcSqlSession(PgConnections.open("127.0.0.1", port, "postgres", "lingye", password, Map.of()), "public")) {
                ExecutionReport unionAll = ScriptExecutor.execute(ScriptPolicy.prepare(
                        "SELECT staff_id, org_id FROM bfm_staff_org UNION ALL SELECT staff_id, org_id FROM bfm_staff_org",
                        "GET", null), Map.of(), new ScriptExecutor.Limits(10, 10, 10), session, false);
                assertTrue(unionAll.ok(), String.valueOf(unionAll));
                assertEquals(2, unionAll.steps().get(0).rows().size());
            }
            try (JdbcSqlSession session = new JdbcSqlSession(PgConnections.open("127.0.0.1", port, "postgres", "lingye", password, Map.of()), "public")) {
                ExecutionReport except = ScriptExecutor.execute(ScriptPolicy.prepare(
                        "SELECT staff_id, org_id FROM bfm_staff_org EXCEPT SELECT staff_id, org_id FROM bfm_staff_org WHERE staff_id = -1",
                        "GET", null), Map.of(), new ScriptExecutor.Limits(10, 10, 10), session, false);
                assertTrue(except.ok(), String.valueOf(except));
                assertEquals(1, except.steps().get(0).rows().size());
            }
            try (JdbcSqlSession session = new JdbcSqlSession(PgConnections.open("127.0.0.1", port, "postgres", "lingye", password, Map.of()), "public")) {
                ExecutionReport intersect = ScriptExecutor.execute(ScriptPolicy.prepare(
                        "SELECT staff_id, org_id FROM bfm_staff_org INTERSECT SELECT staff_id, org_id FROM bfm_staff_org",
                        "GET", null), Map.of(), new ScriptExecutor.Limits(10, 10, 10), session, false);
                assertTrue(intersect.ok(), String.valueOf(intersect));
                assertEquals(1, intersect.steps().get(0).rows().size());
            }
            try (JdbcSqlSession session = new JdbcSqlSession(PgConnections.open("127.0.0.1", port, "postgres", "lingye", password, Map.of()), "public")) {
                ExecutionReport failed = ScriptExecutor.execute(ScriptPolicy.prepare("INSERT INTO lingye_probe (id) VALUES (1); UPDATE lingye_probe SET id = 2 WHERE missing = 1; INSERT INTO lingye_probe (id) VALUES (3)", "POST", null), Map.of(), new ScriptExecutor.Limits(10, 10, 10), session, true);
                assertFalse(failed.ok());
                assertFalse("未知".equals(failed.outcome()));
                assertTrue(failed.error().contains("missing"), failed.error());
                assertFalse(failed.error().contains("处理失败"));
            }
            try (Connection connection = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + port + "/postgres", "lingye", password);
                 Statement statement = connection.createStatement()) {
                var rs = statement.executeQuery("SELECT count(*) FROM lingye_probe");
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1));
            }
            try (JdbcSqlSession session = new JdbcSqlSession(PgConnections.open("127.0.0.1", port, "postgres", "lingye", password, Map.of()), "public")) {
                ExecutionReport testedOnly = ScriptExecutor.execute(ScriptPolicy.prepare("INSERT INTO lingye_probe (id) VALUES (4)", "POST", null), Map.of(), new ScriptExecutor.Limits(10, 10, 10), session, false);
                assertTrue(testedOnly.ok());
                assertFalse(testedOnly.committed());
            }
            try (Connection connection = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + port + "/postgres", "lingye", password);
                 Statement statement = connection.createStatement()) {
                var rs = statement.executeQuery("SELECT count(*) FROM lingye_probe");
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1));
            }
            try (JdbcSqlSession session = new JdbcSqlSession(PgConnections.open("127.0.0.1", port, "postgres", "lingye", password, Map.of()), "public")) {
                ExecutionReport committed = ScriptExecutor.execute(ScriptPolicy.prepare("INSERT INTO lingye_probe (id) VALUES (4); UPDATE lingye_probe SET id = 5 WHERE id = 4", "POST", null), Map.of(), new ScriptExecutor.Limits(10, 10, 10), session, true);
                assertTrue(committed.ok(), String.valueOf(committed));
                assertTrue(committed.committed());
            }
            try (Connection connection = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + port + "/postgres", "lingye", password);
                 Statement statement = connection.createStatement()) {
                var rs = statement.executeQuery("SELECT id FROM lingye_probe");
                assertTrue(rs.next());
                assertEquals(5, rs.getInt(1));
                assertFalse(rs.next());
            }
        } finally {
            new ProcessBuilder(bin.resolve("pg_ctl").toString(), "-D", data.toString(), "-w", "-m", "immediate", "stop").start().waitFor();
        }
    }
}
