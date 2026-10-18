package com.lingye.server.sql;

import com.lingye.server.datasource.BusinessDataSourcePool.PoolConfig;
import com.lingye.server.datasource.HikariBusinessDataSourcePool;
import com.lingye.server.datasource.PgConnections;
import com.lingye.server.support.IsolatedPostgres;
import com.lingye.server.support.ResultBudgetProperties;
import com.lingye.server.workflow.WorkflowEngine;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.postgresql.jdbc.PgConnection;
import org.postgresql.jdbc.PreferQueryMode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

/** Every connection and write belongs to a fresh synthetic cluster. */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class ResultReadBudgetPostgresTest {
    @TempDir static Path directory;
    static IsolatedPostgres pg;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ScriptExecutor.Limits LIMITS = new ScriptExecutor.Limits(15, 1000, 100);

    @BeforeAll static void start() throws Exception {
        pg = new IsolatedPostgres(directory);
        try (var connection = pg.connection(); var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE result_budget_markers(id text PRIMARY KEY)");
        }
    }

    @AfterAll static void stop() throws Exception { if (pg != null) pg.close(); }

    private static Connection connection() throws Exception {
        return PgConnections.open("127.0.0.1", pg.port, "postgres", "lingye", "fixture-password", Map.of());
    }

    private static HikariBusinessDataSourcePool pool(String options) {
        return new HikariBusinessDataSourcePool("result-budget-" + UUID.randomUUID(), new PoolConfig(
                "jdbc:postgresql://127.0.0.1:" + pg.port + "/postgres" + options,
                "lingye", "fixture-password", "public", 1, 0, 1000));
    }

    private static String marker() { return "m" + UUID.randomUUID().toString().replace("-", ""); }
    private static String insert(String marker) { return "INSERT INTO result_budget_markers(id) VALUES ('" + marker + "')"; }

    private static ExecutionReport run(Connection connection, String sql, boolean formal, String encoding) {
        var session = new JdbcSqlSession(connection, "public");
        session.setResponseEncoding(encoding);
        return ScriptExecutor.execute(ScriptPolicy.prepare(sql, "POST", null), Map.of(), LIMITS, session, formal);
    }

    private static void absent(String marker) throws Exception {
        try (var connection = pg.connection(); var statement = connection.prepareStatement(
                "SELECT count(*) FROM result_budget_markers WHERE id = ? OR id = ?")) {
            statement.setString(1, marker);
            statement.setString(2, marker + "after");
            try (var rows = statement.executeQuery()) { rows.next(); assertEquals(0, rows.getInt(1)); }
        }
    }

    private static void rejectedAndRolledBack(ExecutionReport report, String marker) throws Exception {
        assertFalse(report.ok(), report.toString());
        assertFalse(report.committed());
        assertTrue(report.rolledBack(), report.toString());
        assertNotEquals("未知", report.outcome(), report.toString());
        assertTrue(report.steps().stream().noneMatch(step -> step.index() > report.failedStep()), report.toString());
        absent(marker);
    }

    @Test void fieldLimitsRejectTextJsonJsonbAndArrayWithoutCommittingEarlierWrites() throws Exception {
        try (var settings = new ResultBudgetProperties().set("maxFieldBytes", 2048)
                .set("maxResultBytes", 32_768).set("maxRequestBytes", 65_536)) {
            for (String expression : List.of("repeat('x', 3000)",
                    "json_build_object('payload', repeat('x', 3000))",
                    "jsonb_build_object('payload', repeat('x', 3000))",
                    "ARRAY[repeat('x', 3000)]")) {
                String marker = marker();
                var report = run(connection(), insert(marker) + "; SELECT " + expression + " AS payload; "
                        + insert(marker + "after"), true, "structured");
                assertEquals(2, report.failedStep(), expression + ": " + report);
                rejectedAndRolledBack(report, marker);
            }
            assertTrue(run(connection(), "SELECT 7 AS healthy", true, "structured").ok());
        }
    }

    @Test void fieldBytesCountUtf8RatherThanJavaCharacters() throws Exception {
        try (var settings = new ResultBudgetProperties().set("maxFieldBytes", 1024)) {
            String marker = marker();
            var report = run(connection(), insert(marker) + "; SELECT repeat('界', 600) AS payload; "
                    + insert(marker + "after"), true, "legacy");
            rejectedAndRolledBack(report, marker);
        }
    }

    @Test void resultLimitStopsJdbcReadsBeforeCollectingAllRowsAndUsesFiniteFetch() throws Exception {
        try (var settings = new ResultBudgetProperties().set("maxFieldBytes", 2048)
                .set("maxResultBytes", 8192).set("maxRequestBytes", 65_536)) {
            String marker = marker();
            var observed = new ObservedJdbc(connection());
            var report = run(observed.connection, insert(marker)
                    + "; SELECT repeat('x', 1000) AS payload FROM generate_series(1, 100); "
                    + insert(marker + "after"), true, "structured");
            rejectedAndRolledBack(report, marker);
            assertTrue(observed.reads > 0 && observed.reads < 100,
                    "预算应在读取途中拒绝，实际getObject/getString次数=" + observed.reads);
            assertEquals(16, observed.fetchSize);
        }
    }

    @Test void cumulativeReadsRemainChargedWhenPreviousStatementRowsAreDiscarded() throws Exception {
        try (var settings = new ResultBudgetProperties().set("maxFieldBytes", 4096)
                .set("maxResultBytes", 4096).set("maxRequestBytes", 8192)) {
            String marker = marker();
            String sql = insert(marker) + "; SELECT repeat('a', 2000) AS a; SELECT repeat('b', 2000) AS b; "
                    + "SELECT repeat('c', 2000) AS c; SELECT repeat('d', 2000) AS d; SELECT repeat('e', 2000) AS e; "
                    + insert(marker + "after");
            var report = run(connection(), sql, true, "structured");
            rejectedAndRolledBack(report, marker);
            assertTrue(report.failedStep() >= 4 && report.failedStep() <= 6, report.toString());
        }
    }

    @Test void nullCellsConsumeNodesDespiteHavingNoStringPayload() throws Exception {
        try (var settings = new ResultBudgetProperties().set("maxResultNodes", 128).set("maxRequestNodes", 256)) {
            String marker = marker();
            var observed = new ObservedJdbc(connection());
            var report = run(observed.connection, insert(marker)
                    + "; SELECT NULL AS a, NULL AS b, NULL AS c, NULL AS d FROM generate_series(1, 100); "
                    + insert(marker + "after"), true, "structured");
            rejectedAndRolledBack(report, marker);
            assertTrue(observed.reads < 400, "不能收集完全部null单元格后才检查节点数");
        }
    }

    @Test void requestNodeBudgetAccumulatesAcrossIndividuallySmallResults() throws Exception {
        try (var settings = new ResultBudgetProperties().set("maxResultNodes", 128).set("maxRequestNodes", 200)) {
            String marker = marker();
            String sql = insert(marker) + "; "
                    + String.join("; ", java.util.Collections.nCopies(8,
                    "SELECT NULL AS empty FROM generate_series(1, 30)")) + "; " + insert(marker + "after");
            var report = run(connection(), sql, true, "structured");
            rejectedAndRolledBack(report, marker);
            assertTrue(report.failedStep() >= 3 && report.failedStep() <= 9, report.toString());
        }
    }

    @Test void eachSessionCapturesItsBudgetBeforeConcurrentSettingsChanges() throws Exception {
        try (var settings = new ResultBudgetProperties().set("maxFieldBytes", 2048)) {
            var existing = new JdbcSqlSession(connection(), "public");
            existing.setResponseEncoding("structured");
            settings.set("maxFieldBytes", 128);
            var first = ScriptExecutor.execute(ScriptPolicy.prepare("SELECT repeat('x', 512) AS payload", "POST", null),
                    Map.of(), LIMITS, existing, true);
            assertTrue(first.ok(), "进行中的会话使用已捕获配置: " + first);
            String marker = marker();
            var next = run(connection(), insert(marker) + "; SELECT repeat('x', 512) AS payload; "
                    + insert(marker + "after"), true, "structured");
            rejectedAndRolledBack(next, marker);
        }
    }

    @Test void jsonAndSqlArraysRejectExcessiveConversionNodesAndDepth() throws Exception {
        try (var settings = new ResultBudgetProperties().set("maxResultNodes", 128)
                .set("maxRequestNodes", 256).set("maxDepth", 4)) {
            for (String expression : List.of(
                    "(SELECT jsonb_agg(n) FROM generate_series(1, 200) AS n)",
                    "ARRAY(SELECT n FROM generate_series(1, 200) AS n)",
                    "(repeat('[', 8) || '0' || repeat(']', 8))::jsonb",
                    "ARRAY[[[[[[1]]]]]]")) {
                String marker = marker();
                var report = run(connection(), insert(marker) + "; SELECT " + expression + " AS payload; "
                        + insert(marker + "after"), true, "structured");
                rejectedAndRolledBack(report, marker);
                assertEquals(2, report.failedStep(), expression + ": " + report);
            }
        }
    }

    @Test void binaryArraysArePreflightedAndStillPreserveTypedNormalValues() throws Exception {
        try (var settings = new ResultBudgetProperties().set("maxResultNodes", 128).set("maxRequestNodes", 256)) {
            var options = Map.of("prepareThreshold", "-1", "binaryTransfer", "true");
            try (var connection = PgConnections.open("127.0.0.1", pg.port, "postgres", "lingye", "fixture-password", options)) {
                try (var statement = connection.prepareStatement("SELECT ARRAY(SELECT n FROM generate_series(1, 200) AS n)")) {
                    try (var rows = statement.executeQuery()) {
                        rows.next();
                        var array = rows.getArray(1);
                        try { assertTrue(((org.postgresql.jdbc.PgArray) array).isBinary(), "该用例必须实际覆盖binary数组"); }
                        finally { array.free(); }
                    }
                }
                String marker = marker();
                var report = run(connection, insert(marker)
                        + "; SELECT ARRAY(SELECT n FROM generate_series(1, 200) AS n) AS payload; "
                        + insert(marker + "after"), true, "structured");
                rejectedAndRolledBack(report, marker);
            }
            try (var connection = PgConnections.open("127.0.0.1", pg.port, "postgres", "lingye", "fixture-password", options)) {
                var healthy = run(connection, "SELECT ARRAY[[1,2],[3,NULL]]::int4[] AS payload", true, "structured");
                assertTrue(healthy.ok(), healthy.toString());
                var values = JSON.valueToTree(ResultSelector.select(healthy).rows().getFirst().get("payload"));
                assertEquals(JSON.readTree("[[1,2],[3,null]]"), values);
            }
        }
    }

    @Test void binaryByteaArrayExpansionIsReservedBeforeAllocatingItsNumberLists() throws Exception {
        byteaArrayExpansion(true);
    }

    @Test void textByteaArrayExpansionIsReservedBeforeAllocatingItsNumberLists() throws Exception {
        byteaArrayExpansion(false);
    }

    private static void byteaArrayExpansion(boolean binary) throws Exception {
        try (var settings = new ResultBudgetProperties().set("maxResultNodes", 128).set("maxRequestNodes", 256)) {
            var options = Map.of("prepareThreshold", binary ? "-1" : "0", "binaryTransfer", Boolean.toString(binary));
            try (var connection = PgConnections.open("127.0.0.1", pg.port, "postgres", "lingye", "fixture-password", options)) {
                String expression = "ARRAY[decode(repeat('41', 200000), 'hex')]";
                try (var statement = connection.prepareStatement("SELECT " + expression); var rows = statement.executeQuery()) {
                    rows.next();
                    var array = rows.getArray(1);
                    try { assertEquals(binary, ((org.postgresql.jdbc.PgArray) array).isBinary()); }
                    finally { array.free(); }
                }
                String marker = marker();
                var report = run(connection, insert(marker) + "; SELECT " + expression + " AS payload; "
                        + insert(marker + "after"), true, "structured");
                rejectedAndRolledBack(report, marker);
                assertEquals(2, report.failedStep());
            }
            try (var connection = PgConnections.open("127.0.0.1", pg.port, "postgres", "lingye", "fixture-password", options)) {
                var normal = run(connection, "SELECT ARRAY[decode('0041ff', 'hex'), NULL, decode('', 'hex')] AS payload",
                        true, "structured");
                assertTrue(normal.ok(), normal.toString());
                var values = JSON.valueToTree(ResultSelector.select(normal).rows().getFirst().get("payload"));
                assertEquals(JSON.readTree("[[0,65,-1],null,[]]"), values, "bytea[]继续返回数字数组，并保留null与空值");
            }
        }
    }

    @Test void ordinaryScriptsRetainOnlyLastActualResultAndKeepEveryStepSummary() throws Exception {
        try (var settings = new ResultBudgetProperties()) {
            var report = run(connection(), "SELECT repeat('x', 1000) AS original; SELECT 42 AS final_value; "
                    + "UPDATE result_budget_markers SET id = id WHERE id = 'missing'", true, "structured");
            assertTrue(report.ok(), report.toString());
            assertEquals(3, report.steps().size());
            assertEquals(List.of("original"), report.steps().get(0).columns());
            assertTrue(report.steps().get(0).hasResultSet());
            assertTrue(report.steps().get(0).rows().isEmpty(), "已被后续结果替代的rows不应随报告保留");
            var selected = ResultSelector.select(report);
            assertEquals(2, selected.statementIndex());
            assertEquals(42, ((Number) selected.rows().getFirst().get("final_value")).intValue());
            var empty = run(connection(), "SELECT 'old' AS old; UPDATE result_budget_markers SET id = id "
                    + "WHERE id = 'missing' RETURNING id; UPDATE result_budget_markers SET id = id WHERE id = 'missing'",
                    true, "structured");
            assertTrue(empty.ok(), empty.toString());
            assertEquals(2, ResultSelector.select(empty).statementIndex());
            assertEquals(List.of("id"), ResultSelector.select(empty).names());
            assertTrue(ResultSelector.select(empty).rows().isEmpty(), "空RETURNING仍是最后实际结果集");
        }
    }

    @Test void workflowRetainsEarlierDataForBindingsAndStepResults() throws Exception {
        try (var settings = new ResultBudgetProperties()) {
            var workflow = JSON.valueToTree(Map.of("steps", List.of(
                    Map.of("name", "lookup", "sql", "SELECT ARRAY['a,b','quote\"value',NULL]::text[] AS labels, "
                            + "jsonb_build_object('ok',true) AS document", "output", "one"),
                    Map.of("name", "copy", "sql", "SELECT :document::jsonb AS copied", "output", "one",
                            "params", List.of(Map.of("name", "document", "type", "jsonb", "required", true)),
                            "bindings", Map.of("document", Map.of("ref", "/steps/lookup/data/document"))))));
            var mapping = JSON.readTree("""
                    {"first":{"ref":"/steps/lookup/data"},"second":{"ref":"/steps/copy/data"}}
                    """);
            var plan = WorkflowEngine.prepare(workflow, mapping, "POST", "synthetic", (code, revision) -> null);
            var result = WorkflowEngine.execute(plan, new WorkflowEngine.Request(Map.of(), Map.of(), Map.of(), Map.of()),
                    LIMITS, new JdbcSqlSession(connection(), "public"), true, "structured");
            assertTrue(result.ok(), result.toString());
            var body = JSON.valueToTree(result.body());
            assertTrue(body.path("first").path("document").path("ok").asBoolean());
            assertEquals(body.path("first").path("document"), body.path("second").path("copied"));
            assertEquals("a,b", body.path("first").path("labels").get(0).asString());
            assertEquals("quote\"value", body.path("first").path("labels").get(1).asString());
            assertTrue(body.path("first").path("labels").get(2).isNull());
            assertNotNull(result.steps().getFirst().get("data"));
        }
    }

    @Test void repeatedRequestsReusePhysicalPoolConnectionWithoutAccumulatingDriverBytes() throws Exception {
        try (var settings = new ResultBudgetProperties().set("maxFieldBytes", 2048)
                .set("maxResultBytes", 8192).set("maxRequestBytes", 16_384)
                .set("driverMaxResultBufferBytes", 32_768); var pool = pool("")) {
            Integer pid = null;
            for (int index = 0; index < 16; index++) {
                var report = run(pool.borrow(), "SELECT pg_backend_pid() AS pid, repeat('x', 1000) AS payload "
                        + "FROM generate_series(1, 4)", true, "structured");
                assertTrue(report.ok(), "request " + index + ": " + report);
                int current = ((Number) ResultSelector.select(report).rows().getFirst().get("pid")).intValue();
                if (pid == null) pid = current;
                else assertEquals(pid.intValue(), current, "正常请求必须证明同一物理连接可复用");
                assertEquals(0, pool.stats().active());
            }
        }
    }

    @Test void driverHardLimitCannotBeDisabledByJdbcUrlAndDestroysOnlyFailedConnection() throws Exception {
        try (var settings = new ResultBudgetProperties(); var pool = pool(
                "?maxResultBuffer=2147483647&preferQueryMode=simple&defaultRowFetchSize=0")) {
            int oldPid;
            String marker = marker();
            try (var connection = pool.borrow()) {
                assertEquals(PreferQueryMode.EXTENDED_FOR_PREPARED,
                        connection.unwrap(PgConnection.class).getPreferQueryMode());
                oldPid = pid(connection);
                var report = run(connection, insert(marker) + "; SELECT repeat('x', 9437184) AS payload; "
                        + insert(marker + "after"), true, "structured");
                assertFalse(report.ok(), report.toString());
                assertEquals("未知", report.outcome(), "驱动08错误不得伪称已确认回滚");
                assertFalse(report.rolledBack());
            }
            awaitBackendExit(oldPid);
            absent(marker);
            var healthy = run(pool.borrow(), "SELECT pg_backend_pid() AS pid", true, "structured");
            assertTrue(healthy.ok(), healthy.toString());
            assertNotEquals(oldPid, ((Number) ResultSelector.select(healthy).rows().getFirst().get("pid")).intValue());
            assertEquals(0, pool.stats().active());
        }
    }

    @Test void legacyPgConnectionsAlsoEnforcesDriverHardLimitAndQueryMode() throws Exception {
        try (var settings = new ResultBudgetProperties()) {
            int oldPid;
            String marker = marker();
            try (var connection = PgConnections.open("127.0.0.1", pg.port, "postgres", "lingye", "fixture-password",
                    Map.of("maxResultBuffer", "2147483647", "preferQueryMode", "simple"))) {
                assertEquals(PreferQueryMode.EXTENDED_FOR_PREPARED,
                        connection.unwrap(PgConnection.class).getPreferQueryMode());
                oldPid = pid(connection);
                var report = run(connection, insert(marker) + "; SELECT repeat('x', 9437184) AS payload; "
                        + insert(marker + "after"), true, "legacy");
                assertFalse(report.ok(), report.toString());
                assertEquals("未知", report.outcome());
                assertFalse(report.rolledBack());
            }
            awaitBackendExit(oldPid);
            absent(marker);
            assertTrue(run(connection(), "SELECT 1 AS healthy", true, "legacy").ok());
        }
    }

    private static int pid(Connection connection) throws Exception {
        try (var statement = connection.createStatement(); var rows = statement.executeQuery("SELECT pg_backend_pid()")) {
            rows.next(); return rows.getInt(1);
        }
    }

    private static void awaitBackendExit(int pid) throws Exception {
        long deadline = System.nanoTime() + 3_000_000_000L;
        try (var connection = pg.connection(); var statement = connection.prepareStatement(
                "SELECT count(*) FROM pg_stat_activity WHERE pid = ?")) {
            statement.setInt(1, pid);
            while (true) {
                try (var rows = statement.executeQuery()) { rows.next(); if (rows.getInt(1) == 0) return; }
                assertTrue(System.nanoTime() < deadline, "超限物理连接未退出，pid=" + pid);
                Thread.sleep(10);
            }
        }
    }

    private static final class ObservedJdbc {
        final Connection connection;
        int reads, fetchSize;
        ObservedJdbc(Connection delegate) {
            connection = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                    new Class<?>[]{Connection.class}, (proxy, method, arguments) -> {
                        Object value = call(delegate, method, arguments);
                        if (value instanceof PreparedStatement statement) return statement(statement);
                        return value;
                    });
        }
        private PreparedStatement statement(PreparedStatement delegate) {
            return (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(),
                    new Class<?>[]{PreparedStatement.class}, (proxy, method, arguments) -> {
                        if (method.getName().equals("setFetchSize")) fetchSize = (Integer) arguments[0];
                        Object value = call(delegate, method, arguments);
                        if (value instanceof ResultSet rows) return rows(rows);
                        return value;
                    });
        }
        private ResultSet rows(ResultSet delegate) {
            return (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[]{ResultSet.class},
                    (proxy, method, arguments) -> {
                        if (List.of("getObject", "getString", "getArray", "getBytes").contains(method.getName())) reads++;
                        return call(delegate, method, arguments);
                    });
        }
        private static Object call(Object target, java.lang.reflect.Method method, Object[] arguments) throws Throwable {
            try { return method.invoke(target, arguments); }
            catch (InvocationTargetException error) { throw error.getCause(); }
        }
    }
}
