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
    private int borrowers;
    private boolean retired;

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
        synchronized (this) {
            if (retired) throw new SQLException("连接池已退役");
            borrowers++;
        }
        try {
            Connection connection = ds.getConnection();
            java.util.concurrent.atomic.AtomicBoolean returned = new java.util.concurrent.atomic.AtomicBoolean();
            return (Connection) java.lang.reflect.Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                if (method.getName().equals("close")) {
                    if (returned.compareAndSet(false, true)) try { connection.close(); } finally { returned(); }
                    return null;
                }
                try { return method.invoke(connection, args); }
                catch (java.lang.reflect.InvocationTargetException e) { throw e.getCause(); }
            });
        } catch (SQLException | RuntimeException e) { returned(); throw e; }
    }

    @Override
    public PoolStats stats() {
        return new PoolStats(ds.getHikariPoolMXBean().getActiveConnections(),
                ds.getHikariPoolMXBean().getIdleConnections(),
                ds.getHikariPoolMXBean().getThreadsAwaitingConnection(),
                ds.getHikariPoolMXBean().getTotalConnections());
    }

    @Override
    public synchronized void close() {
        retired = true;
        if (borrowers == 0) ds.close();
    }

    private synchronized void returned() {
        borrowers--;
        if (retired && borrowers == 0) ds.close();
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

        /** Retire unreferenced pools; in-flight borrowers close the pool when the final lease returns. */
        public void retainKeys(java.util.Set<String> liveKeys) {
            for (var entry : pools.entrySet()) {
                if (!liveKeys.contains(entry.getKey()) && pools.remove(entry.getKey(), entry.getValue())) entry.getValue().close();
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
