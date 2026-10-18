package com.lingye.server.sql;

import com.lingye.server.RuleException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ResponseLimitTransactionTest {
    @Test void responseLimitKeepsItsReasonAndRollsBackExactlyOnce() {
        var session = new Session(true);
        var report = run(session);
        assertFalse(report.ok());
        assertFalse(report.committed());
        assertTrue(report.rolledBack());
        assertEquals("maxResponseBytes", report.limit());
        assertEquals("响应超过字节预算", report.error());
        assertEquals(1, session.rollbacks);
        assertEquals(0, session.commits);
        assertEquals(1, session.closes);
    }

    @Test void responseLimitAfterWriteRemainsUnknownWhenRollbackCannotBeConfirmed() {
        var session = new Session(false);
        var report = run(session);
        assertFalse(report.ok());
        assertFalse(report.committed());
        assertFalse(report.rolledBack());
        assertEquals("未知", report.outcome());
        assertEquals(1, session.rollbacks);
        assertEquals(0, session.commits);
        assertEquals(1, session.closes);
    }

    private static ExecutionReport run(Session session) {
        return ScriptExecutor.execute(ScriptPolicy.prepare("UPDATE marker SET id = 2 WHERE id = 1", "POST", null),
                Map.of(), new ScriptExecutor.Limits(5, 10, 10), session, true,
                report -> { throw RuleException.limit("maxResponseBytes", "响应超过字节预算"); });
    }

    private static final class Session implements SqlSession {
        final boolean rollbackConfirmed;
        int rollbacks, commits, closes;
        Session(boolean rollbackConfirmed) { this.rollbackConfirmed = rollbackConfirmed; }
        public void begin(int timeout) {}
        public QueryResult execute(String sql, List<Object> values, int timeout, int maxRows) {
            return new QueryResult(List.of(), List.of(), 1, false);
        }
        public void commit() { commits++; }
        public boolean rollback() { rollbacks++; return rollbackConfirmed; }
        public void close() { closes++; }
    }
}
