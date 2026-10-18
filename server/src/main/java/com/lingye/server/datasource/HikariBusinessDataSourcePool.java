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
    private boolean closeStarted;
    private final java.util.concurrent.CompletableFuture<Void> closeCompleted = new java.util.concurrent.CompletableFuture<>();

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
            if (retired) throw new PoolRetiredException();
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
                synchronized (this) { if (retired) throw new PoolRetiredException(poolWait); }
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
        boolean drained;
        synchronized (this) { retired = true; drained = borrowers == 0; }
        closeIfDrained();
        if (drained) closeCompleted.join();
    }

    private void retire() {
        synchronized (this) { retired = true; }
        closeIfDrained();
    }

    /** Counts pending acquisitions as borrowers, including before Hikari creates a connection. */
    private synchronized boolean retireIfIdle() {
        if (retired || borrowers != 0) return false;
        retired = true;
        return true;
    }

    private void returned() {
        synchronized (this) { borrowers--; }
        closeIfDrained();
    }

    private void closeIfDrained() {
        synchronized (this) {
            if (!retired || borrowers != 0 || closeStarted) return;
            closeStarted = true;
        }
        // A cancelled borrower must not interrupt Hikari halfway through shutdown and
        // release a reservation while its physical connections are still closing.
        Thread.ofVirtual().name("lingye-business-pool-close").start(() -> {
            try {
                ds.close();
                afterClose.run();
                closeCompleted.complete(null);
            } catch (Throwable error) { closeCompleted.completeExceptionally(error); }
        });
    }

    private void awaitClose(long deadlineNanos) throws SQLTimeoutException {
        try {
            long remaining = deadlineNanos - System.nanoTime();
            if (remaining <= 0) throw new java.util.concurrent.TimeoutException();
            closeCompleted.get(remaining, java.util.concurrent.TimeUnit.NANOSECONDS);
        } catch (java.util.concurrent.TimeoutException | InterruptedException timeout) {
            if (timeout instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new SQLTimeoutException("等待业务连接池回收超时或取消，尚未开始事务", "57014", timeout);
        } catch (java.util.concurrent.ExecutionException error) {
            throw new IllegalStateException("无法关闭业务连接池", error.getCause());
        }
    }

    public static final class SimpleRegistry implements Registry {
        private final Map<String, RegisteredPool> pools = new ConcurrentHashMap<>();
        private final Map<Object, HikariBusinessDataSourcePool> ownedPools = new java.util.HashMap<>();
        private final Map<String, Integer> reserved = new java.util.HashMap<>();
        private final Map<String, Integer> testReserved = new java.util.HashMap<>();
        private final int sourceRevisionCapacity;
        private final int testRevisionCapacity;
        private boolean closed;
        private long accessSequence;

        private static final class RegisteredPool {
            final String sourceId;
            final HikariBusinessDataSourcePool pool;
            final SourceAdmission.Kind kind;
            long lastUsed;
            RegisteredPool(String sourceId, HikariBusinessDataSourcePool pool, SourceAdmission.Kind kind, long lastUsed) {
                this.sourceId = sourceId; this.pool = pool; this.kind = kind; this.lastUsed = lastUsed;
            }
        }

        public SimpleRegistry() { this(BusinessExecutionSettings.configured()); }
        private SimpleRegistry(BusinessExecutionSettings settings) {
            this(settings.sourceRevisionCapacity(), settings.testRevisionCapacity());
        }
        public SimpleRegistry(int sourceRevisionCapacity) {
            this(sourceRevisionCapacity, 0);
        }
        public SimpleRegistry(int sourceRevisionCapacity, int testRevisionCapacity) {
            if (sourceRevisionCapacity < 1 || testRevisionCapacity < 0 || testRevisionCapacity >= sourceRevisionCapacity)
                throw new IllegalArgumentException("Invalid source revision or test pool capacity");
            this.sourceRevisionCapacity = sourceRevisionCapacity;
            this.testRevisionCapacity = testRevisionCapacity;
        }

        @Override
        public BusinessDataSourcePool getOrCreate(String key, PoolConfig config) {
            int revisionSeparator = key.lastIndexOf('@');
            return getOrCreate(revisionSeparator < 0 ? key : key.substring(0, revisionSeparator), key, config);
        }

        public BusinessDataSourcePool getOrCreate(String sourceId, String key, PoolConfig config) {
            try {
                return getOrCreate(sourceId, key, config,
                        System.nanoTime() + Math.max(1000L, config.connectionTimeoutMs()) * 1_000_000L);
            } catch (SQLTimeoutException timeout) { throw SourceAdmission.busy(); }
        }

        public BusinessDataSourcePool getOrCreate(String sourceId, String key, PoolConfig config, long deadlineNanos) throws SQLTimeoutException {
            return getOrCreate(sourceId, key, config, SourceAdmission.Kind.PUBLISHED, deadlineNanos);
        }

        public BusinessDataSourcePool getOrCreate(String sourceId, String key, PoolConfig config, SourceAdmission.Kind kind, long deadlineNanos) throws SQLTimeoutException {
            java.util.Objects.requireNonNull(kind, "Pool purpose is required");
            int capacity = Math.max(1, config.maximumPoolSize());
            if (capacity > sourceRevisionCapacity || kind == SourceAdmission.Kind.TEST && capacity > testRevisionCapacity)
                throw SourceAdmission.busy();
            while (true) {
                HikariBusinessDataSourcePool retiring = null;
                synchronized (this) {
                    if (closed) throw new IllegalStateException("连接池注册表已关闭");
                    if (Thread.currentThread().isInterrupted() || deadlineNanos - System.nanoTime() <= 0)
                        throw new SQLTimeoutException("等待业务连接池超时或取消，尚未开始事务", "57014");
                    RegisteredPool existing = pools.get(key);
                    if (existing != null) {
                        if (!existing.sourceId.equals(sourceId) || existing.kind != kind)
                            throw new IllegalArgumentException("A pool key cannot mix source identities or execution purposes");
                        existing.lastUsed = ++accessSequence; return existing.pool;
                    }
                    int used = reserved.getOrDefault(sourceId, 0);
                    int testUsed = testReserved.getOrDefault(sourceId, 0);
                    boolean testFull = kind == SourceAdmission.Kind.TEST && capacity > testRevisionCapacity - testUsed;
                    if (capacity <= sourceRevisionCapacity - used && !testFull) {
                        reserved.put(sourceId, used + capacity);
                        if (kind == SourceAdmission.Kind.TEST) testReserved.put(sourceId, testUsed + capacity);
                        Object ownership = new Object();
                        try {
                            var pool = new HikariBusinessDataSourcePool(key, config, () -> releaseCapacity(sourceId, capacity, kind, ownership));
                            ownedPools.put(ownership, pool);
                            pools.put(key, new RegisteredPool(sourceId, pool, kind, ++accessSequence));
                            return pool;
                        } catch (RuntimeException | Error error) { releaseCapacity(sourceId, capacity, kind, ownership); throw error; }
                    }
                    var candidates = pools.entrySet().stream().filter(entry -> entry.getValue().sourceId.equals(sourceId))
                            .filter(entry -> !testFull || entry.getValue().kind == SourceAdmission.Kind.TEST)
                            .sorted(java.util.Comparator.comparingLong(entry -> entry.getValue().lastUsed)).toList();
                    for (var candidate : candidates) {
                        if (candidate.getValue().pool.retireIfIdle()) {
                            pools.remove(candidate.getKey());
                            retiring = candidate.getValue().pool;
                            break;
                        }
                    }
                    if (retiring == null) throw SourceAdmission.busy();
                }
                // A live frozen revision may be recreated later. Its reservation remains
                // charged until shutdown actually completes, without holding the registry lock.
                retiring.closeIfDrained();
                retiring.awaitClose(deadlineNanos);
            }
        }

        private synchronized void releaseCapacity(String sourceId, int capacity, SourceAdmission.Kind kind, Object ownership) {
            ownedPools.remove(ownership);
            int remaining = reserved.getOrDefault(sourceId, 0) - capacity;
            if (remaining == 0) reserved.remove(sourceId); else reserved.put(sourceId, remaining);
            if (kind == SourceAdmission.Kind.TEST) {
                int testRemaining = testReserved.getOrDefault(sourceId, 0) - capacity;
                if (testRemaining == 0) testReserved.remove(sourceId); else testReserved.put(sourceId, testRemaining);
            }
        }

        public synchronized int reservedCapacity(String sourceId) {
            return reserved.getOrDefault(sourceId, 0);
        }

        public synchronized int reservedTestCapacity(String sourceId) {
            return testReserved.getOrDefault(sourceId, 0);
        }

        @Override
        public Optional<BusinessDataSourcePool> get(String key) {
            RegisteredPool entry = pools.get(key);
            return entry == null ? Optional.empty() : Optional.of(entry.pool);
        }

        @Override
        public void evict(String key) {
            RegisteredPool removed;
            synchronized (this) { removed = pools.remove(key); }
            if (removed != null) removed.pool.retire();
        }

        /** Retire unreferenced pools; in-flight borrowers close the pool when the final lease returns. */
        public void retainKeys(java.util.Set<String> liveKeys) {
            java.util.List<HikariBusinessDataSourcePool> retiring = new java.util.ArrayList<>();
            synchronized (this) {
                for (var entry : pools.entrySet()) {
                    if (!liveKeys.contains(entry.getKey()) && pools.remove(entry.getKey(), entry.getValue())) retiring.add(entry.getValue().pool);
                }
            }
            retiring.forEach(HikariBusinessDataSourcePool::retire);
        }

        @Override
        public void closeAll() {
            java.util.List<BusinessDataSourcePool> retiring;
            synchronized (this) {
                if (closed) return;
                closed = true;
                retiring = new java.util.ArrayList<>(ownedPools.values());
                pools.clear();
            }
            RuntimeException failure = null;
            for (BusinessDataSourcePool pool : retiring) {
                try { pool.close(); }
                catch (RuntimeException error) { if (failure == null) failure = error; else failure.addSuppressed(error); }
            }
            if (failure != null) throw failure;
        }
    }
}
