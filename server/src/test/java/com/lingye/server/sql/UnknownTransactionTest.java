package com.lingye.server.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.lingye.server.engine.TransactionStatus;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 可注入故障夹具：稳定打出 transactionStatus=unknown，不碰真 PG。
 *
 * <p>复现路径（单测即文档）：
 * <ul>
 *   <li>测试模式：写入已发出后 {@link SqlSession#rollback()} 返回 false → unknown</li>
 *   <li>正式模式：{@link SqlSession#commit()} 抛 {@link SqlFault.Kind#COMMIT_UNCONFIRMED} → unknown</li>
 * </ul>
 */
public class UnknownTransactionTest {

    @Test
    void testModeRollbackFailsYieldsUnknown() {
        FaultySession session = new FaultySession();
        session.rollbackFails = true;
        session.affected = 1;
        session.resultSet = false;
        ExecutionReport report = ScriptExecutor.execute(
                ScriptPolicy.prepare("UPDATE t SET a = 1 WHERE id = 1", "POST", null),
                Map.of(),
                new ScriptExecutor.Limits(30, 100, 10),
                session,
                false);
        assertEquals("未知", report.outcome());
        assertEquals("结果未知", report.error());
        assertFalse(report.committed());
        assertFalse(report.rolledBack());
        assertEquals(TransactionStatus.UNKNOWN, TransactionStatus.from(report));
        assertTrue(session.rollbackCount >= 1);
        assertEquals(0, session.commitCount);
    }

    @Test
    void formalCommitUnconfirmedYieldsUnknown() {
        FaultySession session = new FaultySession();
        session.commitFails = true;
        session.affected = 1;
        session.resultSet = false;
        ExecutionReport report = ScriptExecutor.execute(
                ScriptPolicy.prepare("INSERT INTO t (id) VALUES (1)", "POST", null),
                Map.of(),
                new ScriptExecutor.Limits(30, 100, 10),
                session,
                true);
        assertEquals("未知", report.outcome());
        assertFalse(report.committed());
        assertFalse(report.rolledBack());
        assertEquals(TransactionStatus.UNKNOWN, TransactionStatus.from(report));
        assertEquals(1, session.commitCount);
    }

    /**
     * 受控故障 SqlSession：测试替身，勿用于演示库。
     * 设 {@code rollbackFails=true} 或 {@code commitFails=true} 即可注入 unknown。
     */
    public static final class FaultySession implements SqlSession {
        public final List<String> sqls = new ArrayList<>();
        public boolean commitFails;
        public boolean rollbackFails;
        public int rollbackCount;
        public int commitCount;
        public int affected = 1;
        public boolean resultSet = false;
        public List<String> columns = List.of();
        public List<List<Object>> rows = List.of();

        @Override public void begin(int timeoutSeconds) {}

        @Override public QueryResult execute(String sql, List<Object> bound, int timeoutSeconds, int maxRows) {
            sqls.add(sql);
            return new QueryResult(columns, rows, affected, resultSet);
        }

        @Override public void commit() {
            commitCount++;
            if (commitFails) throw new SqlFault(SqlFault.Kind.COMMIT_UNCONFIRMED, "结果未知");
        }

        @Override public boolean rollback() {
            rollbackCount++;
            return !rollbackFails;
        }

        @Override public void close() {}
    }
}
