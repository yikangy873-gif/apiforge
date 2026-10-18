package com.lingye.server.sql;

import com.lingye.server.RuleException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 同一连接、同一事务、按顺序。只进入一次，不自动再执行。 */
public final class ScriptExecutor {
    private ScriptExecutor() {}

    public static ExecutionReport execute(ScriptPolicy.Prepared prepared, Map<String, Object> values, Limits limits, SqlSession session, boolean formal) {
        return execute(prepared, values, limits, session, formal, report -> {});
    }

    /** Validate and materialize the response while the transaction can still roll back. */
    public static ExecutionReport execute(ScriptPolicy.Prepared prepared, Map<String, Object> values, Limits limits, SqlSession session, boolean formal, java.util.function.Consumer<ExecutionReport> beforeCommit) {
        return execute(prepared, values, limits, session, formal, beforeCommit, ExecutionDeadline.afterSeconds(limits.timeoutSeconds()));
    }

    /** Caller captures the deadline before acquiring the business connection. */
    public static ExecutionReport execute(ScriptPolicy.Prepared prepared, Map<String, Object> values, Limits limits, SqlSession session, boolean formal, java.util.function.Consumer<ExecutionReport> beforeCommit, long deadlineNanos) {
        final int attempts = 1;
        boolean writeSent = false;
        boolean beginAttempted = false;
        List<ExecutionReport.Step> steps = new ArrayList<>();
        try {
            for (ScriptPolicy.Stmt stmt : prepared.statements()) {
                if (stmt.affectedCountMode() == ScriptPolicy.AffectedCountMode.UNRELIABLE) {
                    return ExecutionReport.failure("写入 CTE 等结构无法可靠统计影响行数，已在执行前拒绝", stmt.index(), false, steps, attempts);
                }
            }
            int beginBudget = ExecutionDeadline.remainingSeconds(deadlineNanos);
            session.setDeadlineNanos(deadlineNanos);
            beginAttempted = true;
            session.begin(beginBudget);
            for (ScriptPolicy.Stmt stmt : prepared.statements()) {
                try {
                    int remainingSeconds = ExecutionDeadline.remainingSeconds(deadlineNanos);
                    if (stmt.write()) writeSent = true;
                    SqlSession.QueryResult result = StatementExecutor.query(stmt, values, remainingSeconds, limits.maxRows(), session);
                    ExecutionDeadline.remainingMillis(deadlineNanos);
                    int affected = resolveAffected(stmt, result);
                    if (result.rows().size() > limits.maxRows()) {
                        boolean rolled = safeRollback(session);
                        if (!rolled && writeSent) return ExecutionReport.unknown(steps, attempts, stmt.index());
                        String reason = "返回条数超过当前上限 " + limits.maxRows() + " 行，请在执行限制中调整每句最多返回行数，或使用分页查询。";
                        steps.add(new ExecutionReport.Step(stmt.index(), false, reason, result.affected(), result.columns(), List.of()));
                        return ExecutionReport.limit("返回条数", reason, stmt.index(), rolled, steps, attempts);
                    }
                    if (stmt.write() && affected < 0) {
                        boolean rolled = safeRollback(session);
                        if (!rolled) return ExecutionReport.unknown(steps, attempts, stmt.index());
                        String reason = stmt.affectedCountMode() == ScriptPolicy.AffectedCountMode.UNRELIABLE
                                ? "写入 CTE 等结构无法可靠统计影响行数，已拒绝并回滚"
                                : "无法确认影响行数，已回滚";
                        steps.add(new ExecutionReport.Step(stmt.index(), false, reason, null, result.columns(), List.of()));
                        return ExecutionReport.failure(reason, stmt.index(), rolled, steps, attempts);
                    }
                    if (stmt.write() && affected > limits.maxAffectedRows()) {
                        boolean rolled = safeRollback(session);
                        if (!rolled) return ExecutionReport.unknown(steps, attempts, stmt.index());
                        steps.add(new ExecutionReport.Step(stmt.index(), false, "超过写入影响行数上限", affected, result.columns(), List.of()));
                        return ExecutionReport.limit("影响行数", "超过写入影响行数上限", stmt.index(), rolled, steps, attempts);
                    }
                    if (result.hasResultSet()) {
                        for (int index = 0; index < steps.size(); index++) {
                            var previous = steps.get(index);
                            if (previous.hasResultSet() && !previous.rows().isEmpty()) steps.set(index,
                                    new ExecutionReport.Step(previous.index(), previous.ok(), previous.error(), previous.affected(),
                                            previous.columns(), List.of(), previous.hasResultSet(), previous.metadata()));
                        }
                    }
                    steps.add(new ExecutionReport.Step(stmt.index(), true, null, affected, result.columns(), result.rows(), result.hasResultSet(), result.metadata()));
                } catch (SqlFault fault) {
                    return onFault(fault, writeSent, session, steps, stmt.index(), attempts);
                }
            }
            ExecutionDeadline.remainingMillis(deadlineNanos);
            try {
                beforeCommit.accept(ExecutionReport.success(false, false, steps, attempts));
            } catch (SqlFault fault) {
                return onFault(fault, writeSent, session, steps, null, attempts);
            } catch (RuntimeException error) {
                if (error instanceof RuleException rule && rule.limit != null)
                    return onFault(new SqlFault(SqlFault.Kind.RESULT_LIMIT, rule.getMessage(), rule.limit),
                            writeSent, session, steps, null, attempts);
                boolean rolled = safeRollback(session);
                if (!rolled && writeSent) return ExecutionReport.unknown(steps, attempts);
                return ExecutionReport.failure("响应处理失败：" + error.getMessage(), null, rolled, steps, attempts);
            }
            ExecutionDeadline.remainingMillis(deadlineNanos);
            if (!formal) {
                boolean rolled = safeRollback(session);
                if (!rolled) return ExecutionReport.unknown(steps, attempts, prepared.statements().get(prepared.statements().size() - 1).index());
                return ExecutionReport.success(false, true, steps, attempts);
            }
            try {
                session.commit();
                return ExecutionReport.success(true, false, steps, attempts);
            } catch (SqlFault fault) {
                return onFault(fault, writeSent, session, steps, prepared.statements().get(prepared.statements().size() - 1).index(), attempts);
            }
        } catch (SqlFault fault) {
            if (!beginAttempted) return ExecutionReport.timedOutBeforeBegin(attempts);
            return onFault(fault, writeSent, session, steps, null, attempts);
        } finally {
            try {
                session.close();
            } catch (RuntimeException ignored) {
                // 关闭失败不再执行第二次
            }
        }
    }

    private static ExecutionReport onFault(SqlFault fault, boolean writeSent, SqlSession session, List<ExecutionReport.Step> steps, Integer index, int attempts) {
        // A commit may have reached PostgreSQL. A later rollback acknowledgement cannot disprove it.
        boolean rolled = fault.kind != SqlFault.Kind.COMMIT_UNCONFIRMED && safeRollback(session);
        if (fault.kind == SqlFault.Kind.COMMIT_UNCONFIRMED || (writeSent && !rolled)) {
            if (index != null && steps.stream().noneMatch(step -> step.index() == index)) {
                steps.add(new ExecutionReport.Step(index, false, "结果未知", null, List.of(), List.of()));
            }
            return ExecutionReport.unknown(steps, attempts, index);
        }
        if (fault.kind == SqlFault.Kind.TIMEOUT) {
            if (index != null) steps.add(new ExecutionReport.Step(index, false, "超过执行超时", null, List.of(), List.of()));
            return ExecutionReport.limit("超时", "超过执行超时", index == null ? 0 : index, rolled, steps, attempts);
        }
        if (fault.kind == SqlFault.Kind.RESULT_LIMIT) {
            if (index != null) steps.add(new ExecutionReport.Step(index, false, fault.getMessage(), null, List.of(), List.of()));
            return ExecutionReport.limit(fault.limit, fault.getMessage(), index == null ? 0 : index, rolled, steps, attempts);
        }
        if (fault.kind == SqlFault.Kind.DISCONNECT) {
            return ExecutionReport.failure(rolled ? "连接中断，已回滚" : "连接中断，回滚未确认", index, rolled, steps, attempts);
        }
        String message = fault.getMessage() == null || fault.getMessage().isBlank() ? "语句执行失败" : fault.getMessage();
        if (index != null) steps.add(new ExecutionReport.Step(index, false, message, null, List.of(), List.of()));
        return ExecutionReport.failure(message + (rolled ? "。后续语句未执行，已回滚" : "。后续语句未执行，回滚未确认"), index, rolled, steps, attempts);
    }

    private static boolean safeRollback(SqlSession session) {
        try {
            return session.rollback();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * 写入影响行数不得用「碰巧相等的返回行数」冒充。
     * JDBC 更新计数优先；仅顶层 DML RETURNING（RESULT_ROWS）可用结果行数（与影响行 1:1）；
     * 写入 CTE 等 UNRELIABLE 返回 -1，由调用方拒绝回滚。
     */
    static int resolveAffected(ScriptPolicy.Stmt stmt, SqlSession.QueryResult result) {
        return StatementExecutor.affected(stmt, result);
    }

    public record Limits(int timeoutSeconds, int maxRows, int maxAffectedRows) {
        public Limits {
            if (timeoutSeconds < 1 || timeoutSeconds > 3600) throw RuleException.bad("执行超时必须是 1 到 3600 秒");
            if (maxRows < 1 || maxRows > 100_000) throw RuleException.bad("返回条数上限必须是 1 到 100000");
            if (maxAffectedRows < 1 || maxAffectedRows > 100_000) throw RuleException.bad("写入影响行数上限必须是 1 到 100000");
        }
    }
}
