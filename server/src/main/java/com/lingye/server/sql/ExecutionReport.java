package com.lingye.server.sql;

import java.util.List;

public record ExecutionReport(
        boolean ok,
        boolean committed,
        boolean rolledBack,
        String outcome,
        String error,
        String limit,
        Integer failedStep,
        int attempts,
        boolean retried,
        List<Step> steps, boolean transactionStarted) {

    public ExecutionReport(boolean ok, boolean committed, boolean rolledBack, String outcome, String error,
                           String limit, Integer failedStep, int attempts, boolean retried, List<Step> steps) {
        this(ok, committed, rolledBack, outcome, error, limit, failedStep, attempts, retried, steps, true);
    }

    public static ExecutionReport timedOutBeforeBegin(int attempts) {
        return new ExecutionReport(false, false, false, "失败", "超过总执行超时，尚未开始事务", "超时", 0, attempts, false, List.of(), false);
    }

    public record Step(int index, boolean ok, String error, Integer affected, List<String> columns, List<List<Object>> rows,
                       boolean hasResultSet, List<SqlSession.ColumnMetadata> metadata) {
        public Step(int index, boolean ok, String error, Integer affected, List<String> columns, List<List<Object>> rows) {
            this(index, ok, error, affected, columns, rows, columns != null && !columns.isEmpty(),
                    columns == null ? List.of() : columns.stream().map(name -> new SqlSession.ColumnMetadata(name, "unknown", "unknown", null)).toList());
        }
    }

    public static ExecutionReport success(boolean committed, boolean rolledBack, List<Step> steps, int attempts) {
        return new ExecutionReport(true, committed, rolledBack, "成功", null, null, null, attempts, false, List.copyOf(steps));
    }

    public static ExecutionReport failure(String error, Integer failedStep, boolean rolledBack, List<Step> steps, int attempts) {
        return new ExecutionReport(false, false, rolledBack, "失败", error, null, failedStep, attempts, false, List.copyOf(steps));
    }

    public static ExecutionReport limit(String limit, String error, int failedStep, boolean rolledBack, List<Step> steps, int attempts) {
        return new ExecutionReport(false, false, rolledBack, "失败", error, limit, failedStep, attempts, false, List.copyOf(steps));
    }

    public static ExecutionReport unknown(List<Step> steps, int attempts) {
        return unknown(steps, attempts, null);
    }

    public static ExecutionReport unknown(List<Step> steps, int attempts, Integer failedStep) {
        return new ExecutionReport(false, false, false, "未知", "结果未知", null, failedStep, attempts, false, List.copyOf(steps));
    }
}
