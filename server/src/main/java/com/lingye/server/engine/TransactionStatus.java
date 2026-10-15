package com.lingye.server.engine;

import com.lingye.server.sql.ExecutionReport;

/** 统一事务状态枚举（修 S06）。 */
public final class TransactionStatus {
    public static final String NOT_STARTED = "not_started";
    public static final String COMMITTED = "committed";
    public static final String ROLLED_BACK = "rolled_back";
    public static final String UNKNOWN = "unknown";

    private TransactionStatus() {}

    public static String from(ExecutionReport report) {
        if (report == null || !report.transactionStarted()) return NOT_STARTED;
        if (report.committed()) return COMMITTED;
        if (report.rolledBack()) return ROLLED_BACK;
        if ("未知".equals(report.outcome())) return UNKNOWN;
        return UNKNOWN;
    }

    /** 校验失败等未开事务。 */
    public static String notStarted() {
        return NOT_STARTED;
    }
}
