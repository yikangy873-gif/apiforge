package com.lingye.server.calllog;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;

/**
 * 调用日志写入 PostgreSQL（同库独立模式，见 docs/设计/2026-10-22-调用日志存储方案.md）。
 * 启用后它是正式调用日志唯一的存储，不再写 open-calls.jsonl。调用线程把已脱敏的日志行放进本地缓冲
 * {@link CallLogSpool} 并等到落盘（有上限）；后台线程按顺序批量写入，以 (called_at, id) 去重，进程崩溃后从上次位置重发
 * 也不会重复。日志库不可用时缓冲累积，恢复后补写。写入这一侧永不向业务调用抛异常；查询见 {@link CallLogReader}。
 */
public final class CallLogDatabase implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(CallLogDatabase.class);
    private static final int BATCH_LINES = 1000;
    private static final long BATCH_BYTES = 8L * 1024 * 1024;
    private static final Duration MAX_BACKOFF = Duration.ofSeconds(30);
    private static final Duration ENSURE_INTERVAL = Duration.ofHours(1);
    private static final Duration MAINTENANCE_RETRY = Duration.ofMinutes(5);
    /** 业务响应最多等日志落到本地磁盘这么久；超时后日志仍在队列里，照常写盘。 */
    private static final Duration APPEND_WAIT = Duration.ofSeconds(2);

    private final CallLogDatabaseSettings settings;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final CallLogSpool spool;
    private final HikariDataSource dataSource;
    private final CallLogPartitions partitions;
    private final CallLogReader reader;
    private final CallLogWriter writer;
    private final CallLogRejections rejections = new CallLogRejections();
    private final Thread shipper;
    private final Object state = new Object();
    private volatile boolean running = true;
    private boolean ready;
    private long shipped;
    private long failures;
    private String lastError;
    private String maintenanceError;
    private Instant lastShippedAt;
    private Instant pendingSince;
    private Instant lastEnsureAt;
    private LocalDate lastDropDay;
    private Instant nextDropAttempt;
    private Instant lastRejectionFlush;
    private String rejectionError;

    private CallLogDatabase(CallLogDatabaseSettings settings, Path spoolDirectory, ObjectMapper mapper, Clock clock, long segmentBytes) throws IOException {
        this.settings = settings;
        this.mapper = mapper;
        this.clock = clock;
        this.spool = new CallLogSpool(spoolDirectory, settings.spoolMaxBytes(), segmentBytes, clock);
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(settings.url());
        config.setUsername(settings.user());
        config.setPassword(settings.password());
        config.setPoolName("lingye-call-log");
        config.setMaximumPoolSize(settings.poolSize());
        config.setMinimumIdle(0);
        config.setConnectionTimeout(5_000);
        config.setInitializationFailTimeout(-1);
        config.addDataSourceProperty("reWriteBatchedInserts", "true");
        config.addDataSourceProperty("ApplicationName", "lingye-call-log");
        this.dataSource = new HikariDataSource(config);
        this.partitions = new CallLogPartitions(settings, dataSource);
        this.reader = new CallLogReader(dataSource, settings, clock, mapper);
        this.writer = new CallLogWriter(settings, dataSource, partitions, mapper, clock);
        this.shipper = Thread.ofPlatform().daemon().name("lingye-call-log-shipper").unstarted(this::shipLoop);
    }

    /** 未启用（LINGYE_CALL_LOG_STORE 不是 postgres）时返回 null。 */
    public static CallLogDatabase startIfConfigured(Path dataDirectory, ObjectMapper mapper) {
        CallLogDatabaseSettings settings = CallLogDatabaseSettings.configured();
        if (settings == null) return null;
        return start(settings, dataDirectory.resolve("call-log-spool"), mapper, Clock.systemDefaultZone(), 64L * 1024 * 1024);
    }

    static CallLogDatabase start(CallLogDatabaseSettings settings, Path spoolDirectory, ObjectMapper mapper, Clock clock, long segmentBytes) {
        try {
            CallLogDatabase database = new CallLogDatabase(settings, spoolDirectory, mapper, clock, segmentBytes);
            database.shipper.start();
            return database;
        } catch (IOException failure) {
            throw new IllegalStateException("无法打开调用日志本地缓冲", failure);
        }
    }

    /** 放入本地缓冲，不等落盘；缓冲已满时丢弃并计数。不会抛异常。 */
    public void offer(Map<String, Object> row) {
        try {
            byte[] line = mapper.writeValueAsBytes(row);
            if (!spool.offer(line)) droppedLog(row);
        } catch (RuntimeException failure) {
            LOG.warn("call log could not be queued for the database", failure);
        }
    }

    /**
     * 记一次不逐条记录的拒绝（404 / 405 / 协议不符 / 429 繁忙等），按分钟累计后写入 rejection_minute。
     * channel 为 local / public_https / public_http（未知为空），endpointId 不能确定时为 null。不会抛异常。
     */
    public void reject(String channel, String reason, String endpointId) {
        try { rejections.record(clock.instant(), channel, reason, endpointId); }
        catch (RuntimeException failure) { LOG.warn("call-log rejection could not be counted", failure); }
    }

    private void droppedLog(Map<String, Object> row) {
        Object channel = row.get("channel");
        Object endpoint = row.get("endpointId");
        reject(channel == null ? "" : String.valueOf(channel), "LOG_DROPPED", endpoint == null ? null : String.valueOf(endpoint));
    }

    /**
     * 正式调用写日志：放入本地缓冲并最多等 2 秒到它落盘，业务响应在日志落到本地磁盘后才返回。
     * 返回是否已落盘；被丢弃（缓冲满）或等待超时返回 false。不会抛异常。
     */
    public boolean append(Map<String, Object> row) {
        java.util.concurrent.CompletableFuture<Boolean> written;
        try {
            written = spool.enqueue(mapper.writeValueAsBytes(row));
        } catch (RuntimeException failure) {
            LOG.warn("call log could not be queued for the database", failure);
            return false;
        }
        try {
            boolean durable = written.get(APPEND_WAIT.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
            if (!durable) droppedLog(row);
            return durable;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException slow) {
            return false;
        }
    }

    public CallLogReader reader() { return reader; }

    /** reject 模式下缓冲已满：调用方应返回 429 CALL_LOG_BUSY。drop 模式恒为 false。 */
    public boolean rejecting() { return settings.rejectWhenFull() && spool.full(); }

    public Map<String, Object> status() {
        Map<String, Object> status = new LinkedHashMap<>();
        Map<String, Object> buffer = spool.status();
        synchronized (state) {
            status.put("store", "postgres");
            status.put("schema", settings.schema());
            status.put("ready", ready);
            status.put("shippedCount", shipped);
            status.put("skippedRows", writer.skippedRows.get());
            status.put("rejectionsFlushed", rejections.flushed());
            status.put("rejectionsPending", rejections.pendingKeys());
            status.put("rejectionOverflow", rejections.overflow());
            status.put("rejectionError", rejectionError);
            status.put("failureCount", failures);
            status.put("lastError", lastError);
            status.put("maintenanceError", maintenanceError);
            status.put("lastShippedAt", lastShippedAt == null ? null : lastShippedAt.toString());
            long lag = pendingSince == null ? 0 : Math.max(0, Duration.between(pendingSince, clock.instant()).toMillis());
            status.put("lagMillis", lag);
        }
        status.put("onBufferFull", settings.rejectWhenFull() ? "reject" : "drop");
        status.putAll(buffer);
        return status;
    }

    /** 测试与运维用：等到本地缓冲全部写入数据库。 */
    public boolean awaitShipped(Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (spool.idle()) return true;
            Thread.sleep(20);
        }
        return spool.idle();
    }

    /** 立即做一次分区维护（建未来分区；drop 为 true 时同时删除过期分区）。 */
    public void maintain(LocalDate today, boolean drop) throws SQLException {
        partitions.ensure(today.minusDays(1), today.plusDays(settings.futureDays()));
        if (drop) partitions.dropExpired(today);
    }

    @Override public void close() {
        running = false;
        spool.close();
        synchronized (state) { state.notifyAll(); }
        try { shipper.join(Duration.ofSeconds(10)); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        // 退出前把还在内存里的拒绝计数（含当前分钟）写掉；日志库不可用时这部分计数丢失。
        if (isReady()) flushRejections(Instant.MAX);
        dataSource.close();
    }

    /** 测试与运维用：立即写入内存里的全部拒绝计数（含当前分钟）。 */
    public void flushRejectionsNow() { flushRejections(Instant.MAX); }

    private void shipLoop() {
        Duration backoff = Duration.ofSeconds(1);
        while (running) {
            try {
                if (!isReady()) prepare();
                maintainIfDue();
                flushRejectionsIfDue();
                CallLogSpool.Batch batch = spool.read(BATCH_LINES, BATCH_BYTES, 1000);
                if (batch.lines().isEmpty()) {
                    synchronized (state) { pendingSince = null; }
                    continue;
                }
                synchronized (state) { if (pendingSince == null) pendingSince = clock.instant(); }
                writer.write(batch.lines());
                spool.commit(batch.end());
                synchronized (state) {
                    shipped += batch.lines().size();
                    lastShippedAt = clock.instant();
                    lastError = null;
                    pendingSince = spool.idle() ? null : clock.instant();
                }
                backoff = Duration.ofSeconds(1);
            } catch (InterruptedException interrupted) {
                if (!running) return;
            } catch (Exception failure) {
                synchronized (state) {
                    failures++;
                    lastError = failure.getClass().getSimpleName() + ": " + String.valueOf(failure.getMessage()).lines().findFirst().orElse("");
                    if (pendingSince == null) pendingSince = clock.instant();
                }
                LOG.warn("call-log database write failed; retrying in {} s", backoff.toSeconds(), failure);
                sleep(backoff);
                backoff = backoff.multipliedBy(2).compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : backoff.multipliedBy(2);
            }
        }
    }

    private boolean isReady() { synchronized (state) { return ready; } }

    /** 每 30 秒写一次已经过去一分钟以上的拒绝计数；失败放回内存，不影响写日志。 */
    private void flushRejectionsIfDue() {
        Instant now = clock.instant();
        synchronized (state) {
            if (lastRejectionFlush != null && now.isBefore(lastRejectionFlush.plusSeconds(30))) return;
            lastRejectionFlush = now;
        }
        flushRejections(now.minusSeconds(60).truncatedTo(java.time.temporal.ChronoUnit.MINUTES));
    }

    private void flushRejections(Instant before) {
        Map<CallLogRejections.Key, Long> taken = rejections.drain(before);
        if (taken.isEmpty()) return;
        try {
            rejections.write(taken, dataSource, partitions, settings,
                    LocalDate.now(clock.withZone(settings.zone())).minusDays(settings.retentionDays()));
            synchronized (state) { rejectionError = null; }
        } catch (SQLException | RuntimeException failure) {
            rejections.restore(taken);
            synchronized (state) {
                rejectionError = failure.getClass().getSimpleName() + ": " + String.valueOf(failure.getMessage()).lines().findFirst().orElse("");
            }
            LOG.warn("call-log rejection counts could not be written; keeping them in memory", failure);
        }
    }

    /** 建模式与表（独立的 Flyway，迁移历史表在日志模式内）。后台写库与旧日志导入共用。 */
    static void migrate(javax.sql.DataSource dataSource, CallLogDatabaseSettings settings) {
        Flyway.configure().dataSource(dataSource).schemas(settings.schema()).defaultSchema(settings.schema()).createSchemas(true)
                .locations("classpath:db/calllog").table("flyway_schema_history").load().migrate();
    }

    private void prepare() throws SQLException {
        migrate(dataSource, settings);
        synchronized (state) { ready = true; }
        // 启动时建分区同样不阻塞写库：失败时由 maintainIfDue 按间隔重试，缺分区的记录写入时当场补建。
        maintainIfDue();
    }

    /**
     * 分区维护失败（例如有慢查询占着表，lock_timeout 到期）不影响写库：未来几天的分区早已建好，
     * 只记下原因，5 分钟后再试。
     */
    private void maintainIfDue() {
        Instant now = clock.instant();
        LocalDate today = LocalDate.ofInstant(now, settings.zone());
        boolean ensure, drop;
        synchronized (state) {
            ensure = lastEnsureAt == null || !now.isBefore(lastEnsureAt.plus(ENSURE_INTERVAL));
            drop = now.atZone(settings.zone()).getHour() == settings.maintenanceHour() && !today.equals(lastDropDay)
                    && (nextDropAttempt == null || !now.isBefore(nextDropAttempt));
        }
        if (!ensure && !drop) return;
        try {
            if (ensure) {
                partitions.ensure(today.minusDays(1), today.plusDays(settings.futureDays()));
                synchronized (state) { lastEnsureAt = now; }
            }
            if (drop) {
                List<String> dropped = partitions.dropExpired(today);
                if (!dropped.isEmpty()) LOG.info("dropped expired call-log partitions {}", dropped);
                synchronized (state) { lastDropDay = today; }
            }
            synchronized (state) { maintenanceError = null; }
        } catch (SQLException | RuntimeException failure) {
            synchronized (state) {
                maintenanceError = failure.getClass().getSimpleName() + ": " + String.valueOf(failure.getMessage()).lines().findFirst().orElse("");
                if (ensure) lastEnsureAt = now.minus(ENSURE_INTERVAL).plus(MAINTENANCE_RETRY);
                if (drop) nextDropAttempt = now.plus(MAINTENANCE_RETRY);
            }
            LOG.warn("call-log partition maintenance failed; retrying in {} minutes", MAINTENANCE_RETRY.toMinutes(), failure);
        }
    }

    private void sleep(Duration duration) {
        synchronized (state) {
            try { if (running) state.wait(duration.toMillis()); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        }
    }

}
