package com.lingye.server.calllog;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.flywaydb.core.Flyway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * 调用日志写入 PostgreSQL（同库独立模式，见 docs/设计/2026-10-22-调用日志存储方案.md）。
 * 启用后它是正式调用日志唯一的存储，不再写 open-calls.jsonl。调用线程把已脱敏的日志行放进本地缓冲
 * {@link CallLogSpool} 并等到落盘（有上限）；后台线程按顺序批量写入，以 (called_at, id) 去重，进程崩溃后从上次位置重发
 * 也不会重复。日志库不可用时缓冲累积，恢复后补写。写入这一侧永不向业务调用抛异常；查询见 {@link CallLogReader}。
 */
public final class CallLogDatabase implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(CallLogDatabase.class);
    private static final TypeReference<LinkedHashMap<String, Object>> ROW = new TypeReference<>() {};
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
    private final String insertInvocation;
    private final String insertPayload;
    private final Thread shipper;
    private final Object state = new Object();
    private volatile boolean running = true;
    private boolean ready;
    private long shipped;
    private long skippedRows;
    private long failures;
    private String lastError;
    private String maintenanceError;
    private Instant lastShippedAt;
    private Instant pendingSince;
    private Instant lastEnsureAt;
    private LocalDate lastDropDay;
    private Instant nextDropAttempt;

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
        String schema = settings.schema();
        this.insertInvocation = "INSERT INTO " + schema + ".invocation (id, called_at, request_id, error_id, trace_id, app_id, app_code, app_name, "
                + "endpoint_id, endpoint_name, method, path, revision_id, revision_number, mode, datasource_id, channel, client_ip, peer_address, "
                + "user_agent, caller_id, request_bytes, response_bytes, replayed, idempotency_key_hash, outcome, http_status, result_code, "
                + "error_code, error_message, duration_ms, returned_rows, affected_rows, transaction_status, external_calls, server_instance) "
                + "VALUES (" + "?,".repeat(35) + "?) ON CONFLICT (called_at, id) DO NOTHING";
        this.insertPayload = "INSERT INTO " + schema + ".payload (id, called_at, request_params, response_body) VALUES (?,?,?,?) "
                + "ON CONFLICT (called_at, id) DO NOTHING";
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
            spool.offer(line);
        } catch (RuntimeException failure) {
            LOG.warn("call log could not be queued for the database", failure);
        }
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
            return written.get(APPEND_WAIT.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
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
            status.put("skippedRows", skippedRows);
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
        dataSource.close();
    }

    private void shipLoop() {
        Duration backoff = Duration.ofSeconds(1);
        while (running) {
            try {
                if (!isReady()) prepare();
                maintainIfDue();
                CallLogSpool.Batch batch = spool.read(BATCH_LINES, BATCH_BYTES, 1000);
                if (batch.lines().isEmpty()) {
                    synchronized (state) { pendingSince = null; }
                    continue;
                }
                synchronized (state) { if (pendingSince == null) pendingSince = clock.instant(); }
                write(batch.lines());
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

    private void prepare() throws SQLException {
        Flyway.configure().dataSource(dataSource).schemas(settings.schema()).defaultSchema(settings.schema()).createSchemas(true)
                .locations("classpath:db/calllog").table("flyway_schema_history").load().migrate();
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

    private void write(List<byte[]> lines) throws SQLException {
        List<Row> rows = new ArrayList<>(lines.size());
        LocalDate oldest = LocalDate.now(clock.withZone(settings.zone())).minusDays(settings.retentionDays());
        int skipped = 0;
        for (byte[] line : lines) {
            Row row = Row.parse(mapper, line, settings.zone());
            if (row == null || row.day().isBefore(oldest)) { skipped++; continue; }
            rows.add(row);
        }
        if (skipped > 0) synchronized (state) { skippedRows += skipped; }
        if (rows.isEmpty()) return;
        try {
            insert(rows);
        } catch (SQLException failure) {
            if (!"23514".equals(failure.getSQLState())) {
                if (dataError(failure)) { insertOneByOne(rows); return; }
                throw failure;
            }
            // 分区缺失（例如长时间停机后补写旧日期）：补建这些日期的分区后重试一次。
            TreeSet<LocalDate> days = new TreeSet<>();
            for (Row row : rows) days.add(row.day());
            partitions.ensure(days.first(), days.last());
            insert(rows);
        }
    }

    /** 个别记录数据有问题（如超长数字）时逐条写，跳过坏记录，避免整条管道卡住。 */
    private void insertOneByOne(List<Row> rows) throws SQLException {
        int bad = 0;
        for (Row row : rows) {
            try { insert(List.of(row)); }
            catch (SQLException failure) {
                if (!dataError(failure)) throw failure;
                bad++;
                LOG.warn("call log {} rejected by the database: {}", row.id(), failure.getMessage());
            }
        }
        if (bad > 0) synchronized (state) { skippedRows += bad; }
    }

    private static boolean dataError(SQLException failure) {
        String code = failure.getSQLState();
        return code != null && (code.startsWith("22") || code.startsWith("23")) && !"23514".equals(code);
    }

    private void insert(List<Row> rows) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try (PreparedStatement invocation = connection.prepareStatement(insertInvocation);
                 PreparedStatement payload = connection.prepareStatement(insertPayload)) {
                invocation.setQueryTimeout(60);
                payload.setQueryTimeout(60);
                for (Row row : rows) {
                    row.bindInvocation(invocation, settings.instance());
                    invocation.addBatch();
                    row.bindPayload(payload);
                    payload.addBatch();
                }
                invocation.executeBatch();
                payload.executeBatch();
                connection.commit();
            } catch (SQLException | RuntimeException failure) {
                connection.rollback();
                throw failure;
            }
        }
    }

    private void sleep(Duration duration) {
        synchronized (state) {
            try { if (running) state.wait(duration.toMillis()); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        }
    }

    /** 一条日志行到两张表的映射。旧记录缺少的字段保持为空，不推测补值。 */
    record Row(String id, OffsetDateTime calledAt, LocalDate day, Map<String, Object> values, String requestJson, String responseJson) {
        static Row parse(ObjectMapper mapper, byte[] line, java.time.ZoneId zone) {
            try {
                Map<String, Object> values = mapper.readValue(line, ROW);
                Object id = values.get("id");
                Object at = values.get("at");
                if (!(id instanceof String text) || text.isBlank() || !(at instanceof String stamp)) return null;
                OffsetDateTime calledAt = OffsetDateTime.parse(stamp);
                String request = values.containsKey("requestParams") ? mapper.writeValueAsString(values.get("requestParams")) : null;
                String response = values.containsKey("responseBody") ? mapper.writeValueAsString(values.get("responseBody")) : null;
                return new Row(text, calledAt, calledAt.atZoneSameInstant(zone).toLocalDate(), values, request, response);
            } catch (RuntimeException malformed) {
                return null;
            }
        }

        void bindInvocation(PreparedStatement statement, String instance) throws SQLException {
            boolean legacyRows = !values.containsKey("returnedRows") && !values.containsKey("affectedRows");
            int i = 1;
            statement.setString(i++, id);
            statement.setObject(i++, calledAt);
            text(statement, i++, "requestId");
            text(statement, i++, "errorId");
            text(statement, i++, "traceId");
            text(statement, i++, "appId");
            text(statement, i++, "appCode");
            text(statement, i++, "appName");
            text(statement, i++, "endpointId");
            text(statement, i++, "endpointName");
            text(statement, i++, "method");
            text(statement, i++, "path");
            text(statement, i++, "revisionId");
            number(statement, i++, values.get("revisionNumber"), Types.BIGINT);
            text(statement, i++, "mode");
            text(statement, i++, "datasourceId");
            text(statement, i++, "channel");
            clean(statement, i++, first("clientIp", "clientAddress"));
            clean(statement, i++, first("peerAddress", "clientAddress"));
            text(statement, i++, "userAgent");
            text(statement, i++, "callerId");
            number(statement, i++, values.get("requestBytes"), Types.INTEGER);
            number(statement, i++, responseJson == null ? null : responseJson.getBytes(StandardCharsets.UTF_8).length, Types.INTEGER);
            statement.setBoolean(i++, Boolean.TRUE.equals(values.get("replayed")));
            text(statement, i++, "idempotencyKeyHash");
            Object outcome = values.get("outcome");
            statement.setString(i++, outcome == null ? "unknown" : sanitize(String.valueOf(outcome)));
            number(statement, i++, values.get("httpStatus"), Types.SMALLINT);
            text(statement, i++, "resultCode");
            text(statement, i++, "errorCode");
            text(statement, i++, "errorMessage");
            number(statement, i++, values.get("durationMs"), Types.INTEGER);
            number(statement, i++, legacyRows ? values.get("rowCount") : values.get("returnedRows"), Types.INTEGER);
            number(statement, i++, values.get("affectedRows"), Types.BIGINT);
            text(statement, i++, "transactionStatus");
            number(statement, i++, values.get("externalCalls"), Types.INTEGER);
            clean(statement, i, instance);
        }

        void bindPayload(PreparedStatement statement) throws SQLException {
            statement.setString(1, id);
            statement.setObject(2, calledAt);
            clean(statement, 3, requestJson);
            clean(statement, 4, responseJson);
        }

        private String first(String preferred, String fallback) {
            Object value = values.get(preferred);
            if (value == null || String.valueOf(value).isBlank()) value = values.get(fallback);
            return value == null ? null : String.valueOf(value);
        }

        private void text(PreparedStatement statement, int index, String key) throws SQLException {
            Object value = values.get(key);
            clean(statement, index, value == null ? null : String.valueOf(value));
        }

        private static void clean(PreparedStatement statement, int index, String value) throws SQLException {
            if (value == null) statement.setNull(index, Types.VARCHAR);
            else statement.setString(index, sanitize(value));
        }

        /** PostgreSQL text 不能含 NUL。 */
        private static String sanitize(String value) { return value.indexOf('\0') < 0 ? value : value.replace('\0', '�'); }

        private static void number(PreparedStatement statement, int index, Object value, int type) throws SQLException {
            if (!(value instanceof Number number)) { statement.setNull(index, type); return; }
            long raw = number.longValue();
            switch (type) {
                case Types.SMALLINT -> statement.setShort(index, (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, raw)));
                case Types.INTEGER -> statement.setInt(index, (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, raw)));
                default -> statement.setLong(index, raw);
            }
        }
    }
}
