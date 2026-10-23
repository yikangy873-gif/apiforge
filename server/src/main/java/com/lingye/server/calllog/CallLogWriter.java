package com.lingye.server.calllog;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * 把日志行（与文件日志相同的 JSON）写入摘要表与报文表：同一事务，ON CONFLICT (called_at, id) DO NOTHING 去重。
 * 后台写库（{@link CallLogDatabase}）与旧日志导入（{@link CallLogImport}）共用。
 */
final class CallLogWriter {
    private static final Logger LOG = LoggerFactory.getLogger(CallLogWriter.class);
    private static final TypeReference<LinkedHashMap<String, Object>> ROW = new TypeReference<>() {};

    private final CallLogDatabaseSettings settings;
    private final DataSource dataSource;
    private final CallLogPartitions partitions;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final String insertInvocation;
    private final String insertPayload;
    /** 无法解析、超过保留期或被数据库拒绝而跳过的行数。 */
    final AtomicLong skippedRows = new AtomicLong();

    CallLogWriter(CallLogDatabaseSettings settings, DataSource dataSource, CallLogPartitions partitions, ObjectMapper mapper, Clock clock) {
        this.settings = settings;
        this.dataSource = dataSource;
        this.partitions = partitions;
        this.mapper = mapper;
        this.clock = clock;
        String schema = settings.schema();
        this.insertInvocation = "INSERT INTO " + schema + ".invocation (id, called_at, request_id, error_id, trace_id, app_id, app_code, app_name, "
                + "endpoint_id, endpoint_name, method, path, revision_id, revision_number, mode, datasource_id, channel, client_ip, peer_address, "
                + "user_agent, caller_id, request_bytes, response_bytes, replayed, idempotency_key_hash, outcome, http_status, result_code, "
                + "error_code, error_message, duration_ms, returned_rows, affected_rows, transaction_status, external_calls, server_instance) "
                + "VALUES (" + "?,".repeat(35) + "?) ON CONFLICT (called_at, id) DO NOTHING";
        this.insertPayload = "INSERT INTO " + schema + ".payload (id, called_at, request_params, response_body) VALUES (?,?,?,?) "
                + "ON CONFLICT (called_at, id) DO NOTHING";
    }

    /**
     * 写一批日志行。无法解析的行与超过保留期的旧记录跳过；分区缺失时补建后重试；个别记录被数据库拒绝时逐条写。
     * 返回实际新插入的摘要行数（已存在的按主键跳过）；连接开启了批量改写时驱动不报告行数，返回 -1。
     */
    long write(List<byte[]> lines) throws SQLException {
        List<Row> rows = new ArrayList<>(lines.size());
        LocalDate oldest = LocalDate.now(clock.withZone(settings.zone())).minusDays(settings.retentionDays());
        int skipped = 0;
        for (byte[] line : lines) {
            Row row = Row.parse(mapper, line, settings.zone());
            if (row == null || row.day().isBefore(oldest)) { skipped++; continue; }
            rows.add(row);
        }
        if (skipped > 0) skippedRows.addAndGet(skipped);
        if (rows.isEmpty()) return 0;
        try {
            return insert(rows);
        } catch (SQLException failure) {
            if (!"23514".equals(failure.getSQLState())) {
                if (dataError(failure)) return insertOneByOne(rows);
                throw failure;
            }
            // 分区缺失（例如长时间停机后补写旧日期）：补建这些日期的分区后重试一次。
            TreeSet<LocalDate> days = new TreeSet<>();
            for (Row row : rows) days.add(row.day());
            partitions.ensure(days.first(), days.last());
            return insert(rows);
        }
    }

    /** 个别记录数据有问题（如超长数字）时逐条写，跳过坏记录，避免整条管道卡住。 */
    private long insertOneByOne(List<Row> rows) throws SQLException {
        int bad = 0;
        long inserted = 0;
        for (Row row : rows) {
            try {
                long one = insert(List.of(row));
                inserted = inserted < 0 || one < 0 ? -1 : inserted + one;
            }
            catch (SQLException failure) {
                if (!dataError(failure)) throw failure;
                bad++;
                LOG.warn("call log {} rejected by the database: {}", row.id(), failure.getMessage());
            }
        }
        if (bad > 0) skippedRows.addAndGet(bad);
        return inserted;
    }

    private static boolean dataError(SQLException failure) {
        String code = failure.getSQLState();
        return code != null && (code.startsWith("22") || code.startsWith("23")) && !"23514".equals(code);
    }

    private long insert(List<Row> rows) throws SQLException {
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
                int[] counts = invocation.executeBatch();
                payload.executeBatch();
                connection.commit();
                long inserted = 0;
                for (int count : counts) {
                    if (count < 0) return -1;
                    inserted += count;
                }
                return inserted;
            } catch (SQLException | RuntimeException failure) {
                connection.rollback();
                throw failure;
            }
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
