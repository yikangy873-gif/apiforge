package com.lingye.server.contract;

import com.lingye.server.engine.TransactionStatus;
import com.lingye.server.sql.SqlSession;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 观察试运行事务有没有真正回滚。commit 被拒绝，避免内部测试留下业务写入。 */
final class RollbackProbe implements SqlSession {
    private final SqlSession delegate;
    private boolean closed;
    boolean attempted;
    boolean ok = true;

    RollbackProbe(SqlSession delegate) { this.delegate = delegate; }

    public void setResponseEncoding(String encoding) { delegate.setResponseEncoding(encoding); }
    public void setDeadlineNanos(long deadline) { delegate.setDeadlineNanos(deadline); }
    public void begin(int timeoutSeconds) { delegate.begin(timeoutSeconds); }
    public SqlSession.QueryResult execute(String sql, List<Object> params, int timeoutSeconds, int maxRows) { return delegate.execute(sql, params, timeoutSeconds, maxRows); }
    public void commit() {
        attempted = true;
        ok = false;
        try { delegate.rollback(); } catch (RuntimeException ignored) {}
        throw new com.lingye.server.sql.SqlFault(com.lingye.server.sql.SqlFault.Kind.COMMIT_UNCONFIRMED, "版本试运行不能提交");
    }
    public boolean rollback() {
        attempted = true;
        try {
            ok = delegate.rollback();
        } catch (RuntimeException error) {
            ok = false;
            throw error;
        }
        return ok;
    }
    public void close() {
        if (closed) return;
        closed = true;
        delegate.close();
    }

    /** 需要观察回滚时包装会话，并把探针交给调用方。 */
    static SqlSession track(SqlSession session, RollbackProbe[] rollbackProbe) {
        if (rollbackProbe == null) return session;
        RollbackProbe probe = new RollbackProbe(session);
        rollbackProbe[0] = probe;
        return probe;
    }

    /** 试运行事务未能确认回滚时，把结果改为“结果未知”，不自动重试。 */
    static void honor(Map<String, Object> result, RollbackProbe probe) {
        if (probe == null || !probe.attempted || probe.ok) return;
        result.put("outcome", "unknown");
        result.put("committed", false);
        result.put("rolledBack", false);
        result.put("transactionStatus", TransactionStatus.UNKNOWN);
        result.put("message", "结果未知，没有自动重试。");
        if (!(result.get("responsePreview") instanceof Map<?, ?> preview)) return;
        Object status = preview.get("status");
        int code = status instanceof Number number ? number.intValue() : 500;
        if (code >= 400) return;
        Map<String, Object> copy = new LinkedHashMap<>();
        preview.forEach((key, value) -> copy.put(String.valueOf(key), value));
        copy.put("status", 500);
        copy.put("body", Map.of("message", "结果未知，没有自动重试。"));
        copy.put("omitted", false);
        result.put("responsePreview", copy);
    }
}
