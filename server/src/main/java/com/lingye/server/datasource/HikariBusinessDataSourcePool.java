package com.lingye.server.datasource;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/** 最小 Hikari 封装；密码仅用于建池，不写入日志。 */
public final class HikariBusinessDataSourcePool implements BusinessDataSourcePool {
    private final String key;
    private final HikariDataSource ds;
    private final int maximumPoolSize;
    private final Runnable afterClose;
    private final AtomicReference<ConnectOutcome> lastConnect = new AtomicReference<>();
    private int borrowers;
    private boolean retired;
    private boolean physicallyClosed;

    public HikariBusinessDataSourcePool(String key, PoolConfig config) {
        this(key, config, () -> {});
    }

    private HikariBusinessDataSourcePool(String key, PoolConfig config, Runnable afterClose) {
        this.key = key;
        this.maximumPoolSize = Math.max(1, config.maximumPoolSize());
        this.afterClose = afterClose;
        HikariConfig hc = new HikariConfig();
        hc.setPoolName("lingye-biz-" + key);
        var physicalConnections = new org.postgresql.ds.PGSimpleDataSource() {
            @Override public void setLoginTimeout(int seconds) {
                int configured = getLoginTimeout();
                super.setLoginTimeout(Math.min(configured > 0 ? configured : 5, seconds > 0 ? Math.min(seconds, 5) : 5));
            }
            @Override public Connection getConnection(String username, String password) throws SQLException {
                try {
                    Connection connection = super.getConnection(username, password);
                    recordConnect(null);
                    return connection;
                } catch (SQLException failure) {
                    recordConnect(failure);
                    throw failure;
                }
            }
        };
        physicalConnections.setUrl(boundedConnectUrl(config.jdbcUrl()));
        hc.setDataSource(physicalConnections);
        hc.setUsername(config.username());
        hc.setPassword(config.password());
        hc.setMaximumPoolSize(maximumPoolSize);
        hc.setMinimumIdle(Math.max(0, config.minimumIdle()));
        hc.setConnectionTimeout(Math.max(1000L, config.connectionTimeoutMs()));
        // Creating the pool must not synchronously acquire its first connection. Every
        // actual borrower has its own deadline, including the first one.
        hc.setInitializationFailTimeout(-1);
        if (config.schema() != null && !config.schema().isBlank()) {
            hc.setSchema(config.schema());
        }
        this.ds = new HikariDataSource(hc);
    }

    private static String boundedConnectUrl(String url) {
        int query = url.indexOf('?');
        String base = query < 0 ? url : url.substring(0, query);
        java.util.List<String> options = new java.util.ArrayList<>();
        java.util.Map<String, Integer> limits = new java.util.LinkedHashMap<>();
        limits.put("connectTimeout", 5);
        limits.put("loginTimeout", 5);
        // Bounds initial authentication reads too; JdbcSqlSession resets this for each
        // execution, so a first request cannot shorten later callers' execution budgets.
        limits.put("socketTimeout", 5);
        if (query >= 0) for (String option : url.substring(query + 1).split("&")) {
            String[] pair = option.split("=", 2);
            String name = java.net.URLDecoder.decode(pair[0], java.nio.charset.StandardCharsets.UTF_8);
            if (!limits.containsKey(name)) { if (!option.isBlank()) options.add(option); continue; }
            if (pair.length == 2) try {
                int requested = Integer.parseInt(java.net.URLDecoder.decode(pair[1], java.nio.charset.StandardCharsets.UTF_8));
                if (requested > 0) limits.put(name, Math.min(limits.get(name), requested));
            } catch (NumberFormatException ignored) {}
        }
        limits.forEach((name, seconds) -> options.add(name + "=" + seconds));
        return PgConnections.boundedResultUrl(base + "?" + String.join("&", options));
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

    @Override public Connection borrow(long deadlineNanos) throws SQLException {
        long started = System.nanoTime();
        while (true) {
            try { return BusinessDataSourcePool.super.borrow(deadlineNanos); }
            catch (java.sql.SQLTransientConnectionException poolWait) {
                // Hikari's fixed wait can expire before this caller's budget. Only an
                // empty wait expiration may continue; never retry a physical DB failure.
                if (poolWait.getCause() != null || poolWait.getNextException() != null
                        || poolWait.getSQLState() != null || Thread.currentThread().isInterrupted()) throw poolWait;
                synchronized (this) { if (retired) throw new SQLException("连接池已退役", poolWait); }
            } catch (SQLTimeoutException timeout) {
                ConnectOutcome observed = lastConnect.get();
                // Hikari waits its pool-wide timeout even after a physical connection was
                // explicitly refused. Preserve that evidence for this request, while a busy
                // pool, an unanswered connection or stale failures remain deadline failures.
                if (!Thread.currentThread().isInterrupted() && observed != null
                        && observed.completedNanos >= started && observed.completedNanos <= deadlineNanos
                        && definitiveFailure(observed.failure)
                        && ds.getHikariPoolMXBean().getTotalConnections() == 0) throw observed.failure;
                throw timeout;
            }
        }
    }

    private void recordConnect(SQLException failure) {
        var outcome = new ConnectOutcome(System.nanoTime(), failure);
        lastConnect.updateAndGet(previous -> previous == null || previous.completedNanos < outcome.completedNanos ? outcome : previous);
    }

    private static boolean definitiveFailure(SQLException failure) {
        if (failure == null) return false;
        boolean refused = false;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof java.io.InterruptedIOException || cause instanceof SQLTimeoutException
                    || cause instanceof InterruptedException) return false;
            if (cause instanceof java.net.UnknownHostException || cause instanceof java.net.NoRouteToHostException) refused = true;
            if (cause instanceof java.net.ConnectException && cause.getMessage() != null
                    && cause.getMessage().toLowerCase(java.util.Locale.ROOT).contains("refused")) refused = true;
        }
        String state = failure.getSQLState();
        return refused || state != null && (state.startsWith("28") || state.equals("3D000")
                || state.equals("57P03") || state.startsWith("08")
                && failure instanceof org.postgresql.util.PSQLException pg && pg.getServerErrorMessage() != null);
    }

    private record ConnectOutcome(long completedNanos, SQLException failure) {}

    @Override
    public PoolStats stats() {
        return new PoolStats(ds.getHikariPoolMXBean().getActiveConnections(),
                ds.getHikariPoolMXBean().getIdleConnections(),
                ds.getHikariPoolMXBean().getThreadsAwaitingConnection(),
                maximumPoolSize, ds.getHikariPoolMXBean().getTotalConnections());
    }

    @Override
    public void close() {
        synchronized (this) { retired = true; }
        closeIfDrained();
    }

    private void returned() {
        synchronized (this) { borrowers--; }
        closeIfDrained();
    }

    private void closeIfDrained() {
        synchronized (this) {
            if (!retired || borrowers != 0 || physicallyClosed) return;
            physicallyClosed = true;
        }
        // Pool shutdown and reservation callbacks never run under the pool monitor.
        try { ds.close(); } finally { afterClose.run(); }
    }

    public static final class SimpleRegistry implements Registry {
        private final Map<String, BusinessDataSourcePool> pools = new ConcurrentHashMap<>();
        private final Map<String, Integer> reserved = new java.util.HashMap<>();
        private final int sourceRevisionCapacity;
        private boolean closed;

        public SimpleRegistry() { this(BusinessExecutionSettings.configured().sourceRevisionCapacity()); }
        public SimpleRegistry(int sourceRevisionCapacity) {
            if (sourceRevisionCapacity < 1) throw new IllegalArgumentException("Source revision pool capacity must be positive");
            this.sourceRevisionCapacity = sourceRevisionCapacity;
        }

        @Override
        public synchronized BusinessDataSourcePool getOrCreate(String key, PoolConfig config) {
            int revisionSeparator = key.lastIndexOf('@');
            return getOrCreate(revisionSeparator < 0 ? key : key.substring(0, revisionSeparator), key, config);
        }

        public synchronized BusinessDataSourcePool getOrCreate(String sourceId, String key, PoolConfig config) {
            if (closed) throw new IllegalStateException("连接池注册表已关闭");
            BusinessDataSourcePool existing = pools.get(key);
            if (existing != null) return existing;
            int capacity = Math.max(1, config.maximumPoolSize());
            int used = reserved.getOrDefault(sourceId, 0);
            if (capacity > sourceRevisionCapacity - used) throw SourceAdmission.busy();
            reserved.put(sourceId, used + capacity);
            try {
                var pool = new HikariBusinessDataSourcePool(key, config, () -> releaseCapacity(sourceId, capacity));
                pools.put(key, pool);
                return pool;
            } catch (RuntimeException | Error error) { releaseCapacity(sourceId, capacity); throw error; }
        }

        private synchronized void releaseCapacity(String sourceId, int capacity) {
            int remaining = reserved.getOrDefault(sourceId, 0) - capacity;
            if (remaining == 0) reserved.remove(sourceId); else reserved.put(sourceId, remaining);
        }

        public synchronized int reservedCapacity(String sourceId) {
            return reserved.getOrDefault(sourceId, 0);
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
            java.util.List<BusinessDataSourcePool> retiring;
            synchronized (this) {
                if (closed) return;
                closed = true;
                retiring = java.util.List.copyOf(pools.values());
                pools.clear();
            }
            retiring.forEach(BusinessDataSourcePool::close);
        }
    }
}
