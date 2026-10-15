package com.lingye.server.sql;

/** One monotonic budget shared by acquisition, statements, response preparation and commit. */
public final class ExecutionDeadline {
    private ExecutionDeadline() {}

    public static long afterSeconds(int seconds) {
        return System.nanoTime() + seconds * 1_000_000_000L;
    }

    public static int remainingMillis(long deadlineNanos) {
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0) throw new SqlFault(SqlFault.Kind.TIMEOUT, "超过总执行超时");
        return (int) Math.min(Integer.MAX_VALUE, (remaining + 999_999L) / 1_000_000L);
    }

    public static int remainingSeconds(long deadlineNanos) {
        return (int) Math.max(1, (remainingMillis(deadlineNanos) + 999L) / 1000L);
    }
}
