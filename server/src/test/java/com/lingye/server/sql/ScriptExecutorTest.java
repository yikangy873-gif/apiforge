package com.lingye.server.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

public class ScriptExecutorTest {
    @Test
    void oneFailureRollsBackAndDoesNotRunTheRest() {
        FakeSession session = new FakeSession();
        session.failAt = 2;
        session.fail = new SqlFault(SqlFault.Kind.STATEMENT, "语句写错");
        ExecutionReport report = run("INSERT INTO t (id) VALUES (1); UPDATE t SET id = 2 WHERE id = 1; INSERT INTO t (id) VALUES (3)", session, false, 30, 10, 10);
        assertFalse(report.ok());
        assertEquals("失败", report.outcome());
        assertEquals(2, session.sqls.size());
        assertEquals(1, session.rollbackCount);
        assertEquals(0, session.commitCount);
        assertEquals(1, report.attempts());
        assertFalse(report.retried());
        assertTrue(report.rolledBack());
        assertTrue(report.error().contains("已回滚"));
    }

    @Test
    void testDoesNotCommitAndFormalDoes() {
        FakeSession test = new FakeSession();
        ExecutionReport tested = run("INSERT INTO t (id) VALUES (1); UPDATE t SET id = 2 WHERE id = 1", test, false, 30, 10, 10);
        assertTrue(tested.ok());
        assertFalse(tested.committed());
        assertTrue(tested.rolledBack());
        assertEquals(0, test.commitCount);
        FakeSession formal = new FakeSession();
        ExecutionReport invoked = run("INSERT INTO t (id) VALUES (1); UPDATE t SET id = 2 WHERE id = 1", formal, true, 30, 10, 10);
        assertTrue(invoked.committed());
        assertEquals(1, formal.commitCount);
        assertEquals(0, formal.rollbackCount);
    }

    @Test
    void limitsNameTheRuleAndUnknownDoesNotRetry() {
        FakeSession rows = new FakeSession();
        rows.rows = List.of(List.of(1), List.of(2), List.of(3));
        rows.resultSet = true;
        ExecutionReport tooMany = run("SELECT id FROM t", rows, false, 30, 2, 10);
        assertEquals("返回条数", tooMany.limit());
        assertTrue(tooMany.error().contains("返回条数"));

        FakeSession writes = new FakeSession();
        writes.resultSet = false;
        writes.affected = 5;
        writes.columns = List.of();
        writes.rows = List.of();
        ExecutionReport tooWide = run("UPDATE t SET id = 2 WHERE id = 1", writes, true, 30, 10, 1);
        assertEquals("影响行数", tooWide.limit());
        assertTrue(tooWide.error().contains("影响行数"));

        FakeSession timeout = new FakeSession();
        timeout.failAt = 1;
        timeout.fail = new SqlFault(SqlFault.Kind.TIMEOUT, "timeout");
        ExecutionReport timed = run("SELECT id FROM t", timeout, false, 2, 10, 10);
        assertEquals("超时", timed.limit());
        assertEquals(2, timeout.beginTimeout);
        assertEquals(1, timed.attempts());

        FakeSession unknown = new FakeSession();
        unknown.commitFails = true;
        unknown.resultSet = false;
        unknown.affected = 1;
        unknown.columns = List.of();
        unknown.rows = List.of();
        ExecutionReport lost = run("INSERT INTO t (id) VALUES (1)", unknown, true, 30, 10, 10);
        assertEquals("未知", lost.outcome());
        assertEquals("结果未知", lost.error());
        assertEquals(1, unknown.sqls.size());
        assertEquals(1, unknown.beginCount);
        assertEquals(1, lost.attempts());
        assertFalse(lost.retried());
        assertFalse(lost.ok());
    }

    @Test
    void withSampleBindsRequestValuesNotExamplesAndRunsOnce() throws Exception {
        FakeSession session = new FakeSession();
        session.columns = List.of("manualrecovery");
        session.rows = List.of(List.of("1"));
        ScriptPolicy.Prepared prepared = ScriptPolicy.prepare(SqlTextTest.sample(), "POST", null);
        ExecutionReport report = ScriptExecutor.execute(prepared, Map.of("staffId", 525252, "orderId", 535353), new ScriptExecutor.Limits(9, 20, 3), session, false);
        assertTrue(report.ok());
        assertEquals(1, session.sqls.size());
        assertEquals(1, session.beginCount);
        assertEquals(0, session.commitCount);
        String sql = session.sqls.get(0);
        assertTrue(sql.contains("?::numeric"));
        assertFalse(sql.contains(":staffId"));
        assertFalse(sql.contains("525252"));
        assertFalse(sql.contains("424242"));
        assertEquals(List.of(525252, 535353), session.params.get(0));
        assertEquals(9, session.beginTimeout);
        assertEquals(20, session.maxRowsSeen);
    }

    private static ExecutionReport run(String sql, FakeSession session, boolean formal, int timeout, int maxRows, int maxAffected) {
        return ScriptExecutor.execute(ScriptPolicy.prepare(sql, "POST", null), Map.of(), new ScriptExecutor.Limits(timeout, maxRows, maxAffected), session, formal);
    }

    public static final class FakeSession implements SqlSession {
        public final List<String> sqls = new ArrayList<>();
        public final List<List<Object>> params = new ArrayList<>();
        public int beginTimeout;
        public int beginCount;
        public int failAt = -1;
        public SqlFault fail;
        public boolean commitFails;
        public boolean rollbackFails;
        public int rollbackCount;
        public int commitCount;
        public List<String> columns = List.of("id");
        public List<List<Object>> rows = List.of();
        public int affected = 1;
        public boolean resultSet = false;
        public int maxRowsSeen;

        public void begin(int timeoutSeconds) { beginCount++; beginTimeout = timeoutSeconds; }

        public QueryResult execute(String sql, List<Object> bound, int timeoutSeconds, int maxRows) {
            sqls.add(sql);
            params.add(bound);
            maxRowsSeen = maxRows;
            if (sqls.size() == failAt) throw fail;
            return new QueryResult(columns, rows, affected, resultSet);
        }

        public void commit() {
            commitCount++;
            if (commitFails) throw new SqlFault(SqlFault.Kind.COMMIT_UNCONFIRMED, "结果未知");
        }

        public boolean rollback() {
            rollbackCount++;
            return !rollbackFails;
        }

        public void close() {}
    }
}
