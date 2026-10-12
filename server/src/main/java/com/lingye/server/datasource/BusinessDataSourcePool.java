package com.lingye.server.datasource;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Optional;

/**
 * 按业务数据源管理连接池的骨架。阶段2：接口 + 最小 Hikari 封装；
 * 正式切换与旧池淘汰在阶段3。
 */
public interface BusinessDataSourcePool extends AutoCloseable {

    /** 池键，通常为 datasourceId 或 datasourceId@revisionId。 */
    String key();

    Connection borrow() throws SQLException;

    /** 当前池状态摘要（供监控/就绪扩展）。 */
    PoolStats stats();

    @Override
    void close();

    record PoolStats(int active, int idle, int waiting, int max) {}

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
