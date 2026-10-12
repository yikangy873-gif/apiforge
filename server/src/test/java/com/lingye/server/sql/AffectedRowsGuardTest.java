package com.lingye.server.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** S01：写入影响行数不得用返回行数冒充；写入 CTE 不可靠时拒绝且 formal 不 commit。 */
public class AffectedRowsGuardTest {

    @Test
    void plainDmlUsesJdbcCountAndBlocksOverLimit() {
        ScriptExecutorTest.FakeSession session = new ScriptExecutorTest.FakeSession();
        session.resultSet = false;
        session.affected = 3;
        session.columns = List.of();
        session.rows = List.of();
        ExecutionReport report = run("UPDATE t SET a = 1 WHERE id IN (1,2,3)", session, true, 1);
        assertFalse(report.ok());
        assertEquals("影响行数", report.limit());
        assertEquals(0, session.commitCount);
        assertTrue(session.rollbackCount >= 1);
    }

    @Test
    void returningUsesResultRowsWhenJdbcCountMissing() {
        ScriptPolicy.Prepared prepared = ScriptPolicy.prepare("UPDATE t SET a = 1 WHERE id = 1 RETURNING id", "POST", null);
        assertEquals(ScriptPolicy.AffectedCountMode.RESULT_ROWS, prepared.statements().get(0).affectedCountMode());
        ScriptExecutorTest.FakeSession session = new ScriptExecutorTest.FakeSession();
        session.resultSet = true;
        session.affected = -1;
        session.columns = List.of("id");
        session.rows = List.of(List.of(1), List.of(2), List.of(3));
        ExecutionReport report = ScriptExecutor.execute(prepared, Map.of(), new ScriptExecutor.Limits(30, 100, 1), session, true);
        assertFalse(report.ok());
        assertEquals("影响行数", report.limit());
        assertEquals(0, session.commitCount);
    }

    @Test
    void writeCteIsUnreliableAndFormalMustNotCommit() {
        String sql = """
                WITH u AS (
                  UPDATE t SET a = 1 WHERE id IN (1,2,3) RETURNING id
                )
                SELECT count(*)::int AS n FROM u
                """;
        ScriptPolicy.Prepared prepared = ScriptPolicy.prepare(sql, "POST", null);
        assertTrue(prepared.statements().get(0).write());
        assertEquals(ScriptPolicy.AffectedCountMode.UNRELIABLE, prepared.statements().get(0).affectedCountMode());

        ScriptExecutorTest.FakeSession session = new ScriptExecutorTest.FakeSession();
        session.resultSet = true;
        session.affected = -1; // JDBC 常见：有结果集时 updateCount=-1
        session.columns = List.of("n");
        session.rows = List.of(List.of(1)); // 外层只返回 1 行，旧逻辑会误判 affected=1 并 commit
        ExecutionReport report = ScriptExecutor.execute(prepared, Map.of(), new ScriptExecutor.Limits(30, 100, 1), session, true);
        assertFalse(report.ok());
        assertTrue(report.error().contains("无法可靠统计") || report.error().contains("已回滚"));
        assertEquals(0, session.commitCount);
        assertEquals(0, session.rollbackCount);
        assertEquals(0, session.sqls.size());
        assertFalse(report.committed());
    }

    @Test
    void neverInferAffectedFromRowsSizeForUnreliable() {
        ScriptExecutorTest.FakeSession session = new ScriptExecutorTest.FakeSession();
        session.resultSet = true;
        session.affected = -1;
        session.columns = List.of("n");
        session.rows = List.of(List.of(1));
        String sql = "WITH u AS (UPDATE t SET a = 1 WHERE id = 1 RETURNING id) SELECT n FROM (SELECT 1 AS n) s";
        // 简化：直接测 resolveAffected
        ScriptPolicy.Prepared prepared = ScriptPolicy.prepare(
                "WITH u AS (UPDATE t SET a = 1 WHERE id IN (1,2,3) RETURNING id) SELECT count(*)::int AS n FROM u",
                "POST", null);
        int resolved = ScriptExecutor.resolveAffected(prepared.statements().get(0),
                new SqlSession.QueryResult(List.of("n"), List.of(List.of(1)), -1, true));
        assertEquals(-1, resolved);
    }

    private static ExecutionReport run(String sql, ScriptExecutorTest.FakeSession session, boolean formal, int maxAffected) {
        return ScriptExecutor.execute(ScriptPolicy.prepare(sql, "POST", null), Map.of(),
                new ScriptExecutor.Limits(30, 100, maxAffected), session, formal);
    }
}
