package com.lingye.server.datasource;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** 最小 Hikari 封装；密码仅用于建池，不写入日志。 */
public final class HikariBusinessDataSourcePool implements BusinessDataSourcePool {
    private final String key;
    private final HikariDataSource ds;

    public HikariBusinessDataSourcePool(String key, PoolConfig config) {
        this.key = key;
        HikariConfig hc = new HikariConfig();
        hc.setPoolName("lingye-biz-" + key);
        hc.setJdbcUrl(config.jdbcUrl());
        hc.setUsername(config.username());
        hc.setPassword(config.password());
        hc.setMaximumPoolSize(Math.max(1, config.maximumPoolSize()));
        hc.setMinimumIdle(Math.max(0, config.minimumIdle()));
        hc.setConnectionTimeout(Math.max(1000L, config.connectionTimeoutMs()));
        if (config.schema() != null && !config.schema().isBlank()) {
            hc.setSchema(config.schema());
        }
        this.ds = new HikariDataSource(hc);
    }

    @Override
    public String key() {
        return key;
    }

    @Override
    public Connection borrow() throws SQLException {
        return ds.getConnection();
    }

    @Override
    public PoolStats stats() {
        return new PoolStats(ds.getHikariPoolMXBean().getActiveConnections(),
                ds.getHikariPoolMXBean().getIdleConnections(),
                ds.getHikariPoolMXBean().getThreadsAwaitingConnection(),
                ds.getHikariPoolMXBean().getTotalConnections());
    }

    @Override
    public void close() {
        ds.close();
    }

    public static final class SimpleRegistry implements Registry {
        private final Map<String, BusinessDataSourcePool> pools = new ConcurrentHashMap<>();

        @Override
        public BusinessDataSourcePool getOrCreate(String key, PoolConfig config) {
            return pools.computeIfAbsent(key, k -> new HikariBusinessDataSourcePool(k, config));
        }

        @Override
        public Optional<BusinessDataSourcePool> get(String key) {
            return Optional.ofNullable(pools.get(key));
        }

        @Override
        public void evict(String key) {
            BusinessDataSourcePool removed = pools.remove(key);
            if (removed != null) {
                removed.close();
            }
        }

        @Override
        public void closeAll() {
            for (String k : pools.keySet()) {
                evict(k);
            }
        }
    }
}
