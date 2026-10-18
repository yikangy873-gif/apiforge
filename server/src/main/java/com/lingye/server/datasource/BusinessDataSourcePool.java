package com.lingye.server.datasource;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 按业务数据源管理连接池的骨架。阶段2：接口 + 最小 Hikari 封装；
 * 正式切换与旧池淘汰在阶段3。
 */
public interface BusinessDataSourcePool extends AutoCloseable {

    /** 池键，通常为 datasourceId 或 datasourceId@revisionId。 */
    String key();

    Connection borrow() throws SQLException;

    /** A per-call deadline without mutating shared pool settings or leaking a late lease. */
    default Connection borrow(long deadlineNanos) throws SQLException {
        if (deadlineNanos - System.nanoTime() <= 0) throw new SQLTimeoutException("等待业务连接超时，尚未开始事务", "57014");
        CompletableFuture<Connection> acquired = new CompletableFuture<>();
        Thread waiter = Thread.ofVirtual().name("lingye-business-borrow").start(() -> {
            try { acquired.complete(borrow()); }
            catch (Throwable error) { acquired.completeExceptionally(error); }
        });
        try {
            long remaining = deadlineNanos - System.nanoTime();
            if (remaining <= 0) throw new TimeoutException();
            return acquired.get(remaining, TimeUnit.NANOSECONDS);
        } catch (TimeoutException | InterruptedException error) {
            // The lease can arrive just as get() times out, or after interruption. In both
            // cases ownership stays here; completion closes it exactly once.
            acquired.whenComplete((connection, failure) -> {
                if (connection != null) try { connection.close(); } catch (SQLException ignored) {}
            });
            waiter.interrupt();
            if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new SQLTimeoutException("等待业务连接超时或取消，尚未开始事务", "57014", error);
        } catch (ExecutionException error) {
            if (error.getCause() instanceof SQLException sql) throw sql;
            if (error.getCause() instanceof RuntimeException runtime) throw runtime;
            if (error.getCause() instanceof Error fatal) throw fatal;
            throw new SQLException("获取业务连接失败", error.getCause());
        }
    }

    /** 当前池状态摘要（供监控/就绪扩展）。 */
    PoolStats stats();

    @Override
    void close();

    record PoolStats(int active, int idle, int waiting, int max, int total) {
        public PoolStats(int active, int idle, int waiting, int max) { this(active, idle, waiting, max, active + idle); }
    }

    /** 注册表：按数据源键获取或创建池。 */
    interface Registry {
        BusinessDataSourcePool getOrCreate(String key, PoolConfig config);

        Optional<BusinessDataSourcePool> get(String key);

        void evict(String key);

        void closeAll();
    }

    record PoolConfig(
            String jdbcUrl,
            String username,
            String password,
            String schema,
            int maximumPoolSize,
            int minimumIdle,
            long connectionTimeoutMs) {}
}
