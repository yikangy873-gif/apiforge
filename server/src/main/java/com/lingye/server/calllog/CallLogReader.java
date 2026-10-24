package com.lingye.server.calllog;

import com.lingye.server.RuleException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.sql.DataSource;
import tools.jackson.databind.ObjectMapper;

/**
 * 从 call_log 模式查询调用日志（方案第 7 节）。列表只读摘要表；报文关键词检索才连报文表，且只匹配前 64 KB。
 * 返回的每条记录与文件日志的字段名一致（at、appId、clientAddress、rowCount……），页面不用区分来源。
 */
public final class CallLogReader {
    /** 精确计数到这里为止，超过时页面显示“1 万+”；按页码跳转（offset）也只到这里。 */
    public static final int COUNT_CAP = 10_000;
    /** 详情默认只返回报文前这么多字符，更大的报文按需加载完整内容。 */
    public static final int PREVIEW_CHARS = 64 * 1024;
    /** 大报文统计的门槛：请求或响应超过 64 KB（与部分索引 invocation_large_payload 的条件一致）。 */
    public static final int LARGE_BYTES = 65536;
    private static final Duration DEFAULT_RANGE = Duration.ofHours(24);
    private static final Duration PAYLOAD_RANGE = Duration.ofHours(24);
    private static final Duration PAYLOAD_RANGE_ANY_ENDPOINT = Duration.ofHours(1);
    private static final String STATEMENT_TIMEOUT = "10s";
    private static final String COLUMNS = "i.id, i.called_at, i.request_id, i.error_id, i.trace_id, i.app_id, i.app_code, i.app_name, "
            + "i.endpoint_id, i.endpoint_name, i.method, i.path, i.revision_id, i.revision_number, i.mode, i.datasource_id, i.channel, "
            + "i.client_ip, i.peer_address, i.user_agent, i.caller_id, i.request_bytes, i.response_bytes, i.replayed, i.idempotency_key_hash, i.outcome, "
            + "i.http_status, i.result_code, i.error_code, i.error_message, i.duration_ms, i.returned_rows, i.affected_rows, "
            + "i.transaction_status, i.external_calls, i.server_instance";

    /** 查询条件；空串与 null 都表示不筛选。时间为闭区间。 */
    public record Query(String appId, String endpointId, String outcome, String appKeyword, String endpointKeyword,
                        String requestKeyword, String responseKeyword, String payloadKeyword, Integer httpStatus, String channel,
                        String requestId, String errorId, String lookup, Instant start, Instant end,
                        int limit, int offset, String before) {}

    /** total 到 COUNT_CAP 为止，totalCapped 表示实际更多；nextBefore 是下一页游标（本页不满时为 null）。 */
    public record Page(List<Map<String, Object>> items, int total, boolean totalCapped, String nextBefore,
                       Instant start, Instant end, boolean defaultRange) {}

    private final DataSource dataSource;
    private final String schema;
    private final int retentionDays;
    private final java.time.ZoneId zone;
    private final Clock clock;
    private final ObjectMapper mapper;
    /** 查询与写库共用连接池：同时进行的查询最多占到池大小减 2，后台写库与分区维护总有连接可用。 */
    private final java.util.concurrent.Semaphore readers;

    CallLogReader(DataSource dataSource, CallLogDatabaseSettings settings, Clock clock, ObjectMapper mapper) {
        this.dataSource = dataSource;
        this.readers = new java.util.concurrent.Semaphore(Math.max(1, settings.poolSize() - 2), true);
        this.schema = settings.schema();
        this.retentionDays = settings.retentionDays();
        this.zone = settings.zone();
        this.clock = clock;
        this.mapper = mapper;
    }

    public Page query(Query q) {
        boolean located = present(q.requestId()) || present(q.errorId()) || present(q.lookup());
        boolean payloadSearch = present(q.requestKeyword()) || present(q.responseKeyword()) || present(q.payloadKeyword());
        Instant end = q.end() != null ? q.end() : clock.instant();
        Instant start;
        if (q.start() != null) start = q.start();
        else if (located) start = oldestKept();
        else if (payloadSearch) start = end.minus(present(q.endpointId()) ? PAYLOAD_RANGE : PAYLOAD_RANGE_ANY_ENDPOINT);
        else start = end.minus(DEFAULT_RANGE);
        if (start.isAfter(end)) throw RuleException.bad("开始时间不能晚于结束时间", "startTime");
        if (Duration.between(start, end).compareTo(Duration.ofDays(retentionDays + 1L)) > 0)
            throw RuleException.bad("时间范围最长 " + retentionDays + " 天", "startTime");
        if (payloadSearch && !located) {
            Duration span = Duration.between(start, end);
            if (span.compareTo(PAYLOAD_RANGE) > 0)
                throw RuleException.bad("按报文内容检索时，时间范围最长 24 小时；请缩小时间范围，或改用 requestId / errorId 查询", "startTime");
            if (!present(q.endpointId()) && span.compareTo(PAYLOAD_RANGE_ANY_ENDPOINT) > 0)
                throw RuleException.bad("未选择接口时，按报文内容检索的时间范围最长 1 小时；请先选择接口，或缩小时间范围", "startTime");
        }
        if ((long) q.offset() + q.limit() > COUNT_CAP)
            throw RuleException.bad("按页码最多查看前 " + COUNT_CAP + " 条；请用“下一页”继续，或缩小筛选范围", "offset");

        List<Object> args = new ArrayList<>();
        // 报文表的连接条件也带上时间范围（参数在 WHERE 之前）：PostgreSQL 不会把摘要表的范围传给报文表做分区裁剪，
        // 只按入参关键词筛选时会改走哈希连接、扫遍全部报文分区（第 4 批压测：1 小时检索 21 秒 → 0.2 秒）。
        if (payloadSearch) {
            args.add(OffsetDateTime.ofInstant(start, ZoneOffset.UTC));
            args.add(OffsetDateTime.ofInstant(end, ZoneOffset.UTC));
        }
        StringBuilder where = new StringBuilder(" WHERE i.called_at >= ? AND i.called_at <= ?");
        args.add(OffsetDateTime.ofInstant(start, ZoneOffset.UTC));
        args.add(OffsetDateTime.ofInstant(end, ZoneOffset.UTC));
        equal(where, args, "i.app_id", q.appId());
        equal(where, args, "i.endpoint_id", q.endpointId());
        equal(where, args, "i.outcome", q.outcome());
        equal(where, args, "i.channel", q.channel());
        equal(where, args, "i.request_id", q.requestId());
        equal(where, args, "i.error_id", q.errorId());
        if (q.httpStatus() != null) { where.append(" AND i.http_status = ?"); args.add(q.httpStatus()); }
        if (present(q.lookup())) {
            where.append(" AND (i.request_id = ? OR i.error_id = ?)");
            args.add(q.lookup().trim());
            args.add(q.lookup().trim());
        }
        contains(where, args, q.appKeyword(), "i.app_name", "i.app_code", "i.app_id");
        contains(where, args, q.endpointKeyword(), "i.endpoint_name", "i.path", "i.method", "i.endpoint_id");
        String request = "substr(p.request_params, 1, " + PREVIEW_CHARS + ")";
        String response = "substr(p.response_body, 1, " + PREVIEW_CHARS + ")";
        contains(where, args, q.requestKeyword(), request);
        contains(where, args, q.responseKeyword(), response, "i.error_message", "i.result_code", "i.request_id", "i.error_id");
        contains(where, args, q.payloadKeyword(), request, response, "i.error_message", "i.result_code", "i.request_id", "i.error_id");
        String from = " FROM " + schema + ".invocation i"
                + (payloadSearch ? " LEFT JOIN " + schema + ".payload p ON p.called_at = i.called_at AND p.id = i.id"
                        + " AND p.called_at >= ? AND p.called_at <= ?" : "");

        List<Object> pageArgs = new ArrayList<>(args);
        StringBuilder pageWhere = new StringBuilder(where);
        if (present(q.before())) {
            Cursor cursor = Cursor.parse(q.before());
            pageWhere.append(" AND (i.called_at, i.id) < (?, ?)");
            pageArgs.add(cursor.at());
            pageArgs.add(cursor.id());
        }
        String pageSql = "SELECT " + COLUMNS + from + pageWhere + " ORDER BY i.called_at DESC, i.id DESC LIMIT ? OFFSET ?";
        pageArgs.add(q.limit());
        pageArgs.add(q.offset());
        String countSql = "SELECT count(*) FROM (SELECT 1" + from + where + " LIMIT " + (COUNT_CAP + 1) + ") c";

        return read(connection -> {
            List<Map<String, Object>> items = new ArrayList<>();
            OffsetDateTime lastAt = null;
            String lastId = null;
            try (PreparedStatement statement = prepare(connection, pageSql, pageArgs); ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    lastAt = rows.getObject("called_at", OffsetDateTime.class);
                    lastId = rows.getString("id");
                    Map<String, Object> row = summary(rows);
                    row.put("payloadDeferred", true);
                    items.add(row);
                }
            }
            int total;
            try (PreparedStatement statement = prepare(connection, countSql, args); ResultSet rows = statement.executeQuery()) {
                rows.next();
                total = rows.getInt(1);
            }
            String next = items.size() == q.limit() && lastAt != null ? new Cursor(lastAt, lastId).format() : null;
            return new Page(items, Math.min(total, COUNT_CAP), total > COUNT_CAP, next, start, end, q.start() == null);
        });
    }

    /**
     * 一条调用的完整记录（含报文）。at 是列表返回的调用时间，用来只查当天的分区；
     * full 为 false 时超过 64 KB 的报文只返回前 64 KB 文本（requestPreview / responsePreview）。
     */
    public Map<String, Object> detail(String id, Instant at, boolean full) {
        if (!present(id) || at == null) throw RuleException.bad("缺少日志编号或调用时间", "id");
        String request = full ? "p.request_params" : "substr(p.request_params, 1, " + (PREVIEW_CHARS + 1) + ")";
        String response = full ? "p.response_body" : "substr(p.response_body, 1, " + (PREVIEW_CHARS + 1) + ")";
        String sql = "SELECT " + COLUMNS + ", " + request + " AS request_text, " + response + " AS response_text, "
                + "p.id IS NOT NULL AS has_payload, octet_length(p.request_params) AS request_octets FROM " + schema + ".invocation i "
                + "LEFT JOIN " + schema + ".payload p ON p.called_at = i.called_at AND p.id = i.id "
                + "WHERE i.id = ? AND i.called_at BETWEEN ? AND ?";
        // 列表里的时间可能比库里多出纳秒位，按 ±1 毫秒查，主键里的 id 保证唯一。
        List<Object> args = List.of(id.trim(), OffsetDateTime.ofInstant(at.minusMillis(1), ZoneOffset.UTC),
                OffsetDateTime.ofInstant(at.plusMillis(1), ZoneOffset.UTC));
        return read(connection -> {
            try (PreparedStatement statement = prepare(connection, sql, args); ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) return null;
                Map<String, Object> row = summary(rows);
                if (rows.getBoolean("has_payload")) {
                    payload(row, "requestParams", "requestPreview", "requestTruncated", rows.getString("request_text"), full);
                    payload(row, "responseBody", "responsePreview", "responseTruncated", rows.getString("response_text"), full);
                    Object octets = rows.getObject("request_octets");
                    if (octets instanceof Number n && !row.containsKey("requestBytes")) row.put("requestBytes", n.longValue());
                }
                return row;
            }
        });
    }

    /**
     * 调用统计（方案第 8 节）：时间范围内的拒绝计数（按原因、入口汇总，并列出次数最多的接口），
     * 以及请求或响应超过 64 KB 的“大报文”按接口汇总（走部分索引 invocation_large_payload）。
     * 未传开始时间时默认最近 24 小时，最长为保留天数。
     */
    public Map<String, Object> stats(Instant startOrNull, Instant endOrNull) {
        Instant end = endOrNull != null ? endOrNull : clock.instant();
        Instant start = startOrNull != null ? startOrNull : end.minus(DEFAULT_RANGE);
        if (start.isAfter(end)) throw RuleException.bad("开始时间不能晚于结束时间", "startTime");
        if (Duration.between(start, end).compareTo(Duration.ofDays(retentionDays + 1L)) > 0)
            throw RuleException.bad("时间范围最长 " + retentionDays + " 天", "startTime");
        OffsetDateTime from = OffsetDateTime.ofInstant(start, ZoneOffset.UTC);
        OffsetDateTime to = OffsetDateTime.ofInstant(end, ZoneOffset.UTC);
        // 分钟计数：开始时间所在的那一分钟也算进来。
        OffsetDateTime fromMinute = OffsetDateTime.ofInstant(start.truncatedTo(java.time.temporal.ChronoUnit.MINUTES), ZoneOffset.UTC);
        String rejectionsSql = "SELECT reason, channel, endpoint_id, sum(count) AS total FROM " + schema + ".rejection_minute "
                + "WHERE minute >= ? AND minute <= ? GROUP BY reason, channel, endpoint_id ORDER BY total DESC, reason, channel, endpoint_id LIMIT 500";
        String largeSql = "SELECT endpoint_id, max(app_name) AS app_name, max(endpoint_name) AS endpoint_name, max(method) AS method, "
                + "max(path) AS path, count(*) AS calls, count(*) FILTER (WHERE request_bytes > " + LARGE_BYTES + ") AS large_requests, "
                + "count(*) FILTER (WHERE response_bytes > " + LARGE_BYTES + ") AS large_responses, max(request_bytes) AS max_request, "
                + "max(response_bytes) AS max_response, avg(response_bytes)::bigint AS avg_response, max(called_at) AS last_at "
                + "FROM " + schema + ".invocation WHERE called_at >= ? AND called_at <= ? "
                + "AND (response_bytes > " + LARGE_BYTES + " OR request_bytes > " + LARGE_BYTES + ") "
                + "GROUP BY endpoint_id ORDER BY greatest(max(response_bytes), max(request_bytes)) DESC NULLS LAST LIMIT 20";
        return read(connection -> {
            Map<String, Long> byReason = new LinkedHashMap<>();
            Map<String, Long> byChannel = new LinkedHashMap<>();
            Map<String, Long> byEndpoint = new LinkedHashMap<>();
            List<Map<String, Object>> rows = new ArrayList<>();
            long total = 0;
            try (PreparedStatement statement = prepare(connection, rejectionsSql, List.of(fromMinute, to)); ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    String reason = result.getString("reason");
                    String channel = result.getString("channel");
                    String endpoint = result.getString("endpoint_id");
                    long count = result.getLong("total");
                    total += count;
                    byReason.merge(reason, count, Long::sum);
                    byChannel.merge(channel, count, Long::sum);
                    if (!endpoint.isEmpty()) byEndpoint.merge(endpoint, count, Long::sum);
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("reason", reason);
                    row.put("channel", channel);
                    row.put("endpointId", endpoint.isEmpty() ? null : endpoint);
                    row.put("count", count);
                    rows.add(row);
                }
            }
            List<Map<String, Object>> large = new ArrayList<>();
            try (PreparedStatement statement = prepare(connection, largeSql, List.of(from, to)); ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    put(row, "endpointId", result.getString("endpoint_id"));
                    put(row, "appName", result.getString("app_name"));
                    put(row, "endpointName", result.getString("endpoint_name"));
                    put(row, "method", result.getString("method"));
                    put(row, "path", result.getString("path"));
                    row.put("calls", result.getLong("calls"));
                    row.put("largeRequests", result.getLong("large_requests"));
                    row.put("largeResponses", result.getLong("large_responses"));
                    put(row, "maxRequestBytes", result.getObject("max_request"));
                    put(row, "maxResponseBytes", result.getObject("max_response"));
                    put(row, "avgResponseBytes", result.getObject("avg_response"));
                    row.put("lastAt", result.getObject("last_at", OffsetDateTime.class).atZoneSameInstant(zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
                    large.add(row);
                }
            }
            Map<String, Object> rejections = new LinkedHashMap<>();
            rejections.put("total", total);
            rejections.put("byReason", byReason);
            rejections.put("byChannel", byChannel);
            rejections.put("byEndpoint", byEndpoint);
            rejections.put("rows", rows);
            Map<String, Object> body = new LinkedHashMap<>();
            Map<String, Object> range = new LinkedHashMap<>();
            range.put("start", start.atZone(zone).toOffsetDateTime().toString());
            range.put("end", end.atZone(zone).toOffsetDateTime().toString());
            range.put("defaulted", startOrNull == null);
            body.put("range", range);
            body.put("rejections", rejections);
            body.put("largePayloadThresholdBytes", LARGE_BYTES);
            body.put("largePayloads", large);
            return body;
        });
    }

    private void payload(Map<String, Object> row, String key, String previewKey, String truncatedKey, String text, boolean full) {
        if (text == null) return;
        if (!full && text.length() > PREVIEW_CHARS) {
            row.put(previewKey, text.substring(0, PREVIEW_CHARS));
            row.put(truncatedKey, true);
            return;
        }
        try { row.put(key, mapper.readValue(text, Object.class)); }
        catch (RuntimeException unreadable) { row.put(previewKey, text); }
    }

    /** 保留期内最早一天的零点：更早的分区已删除。 */
    public Instant oldestKept() {
        return LocalDate.now(clock.withZone(zone)).minusDays(retentionDays).atStartOfDay(zone).toInstant();
    }

    private Map<String, Object> summary(ResultSet rows) throws SQLException {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", rows.getString("id"));
        row.put("at", rows.getObject("called_at", OffsetDateTime.class).atZoneSameInstant(zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        put(row, "requestId", rows.getString("request_id"));
        put(row, "errorId", rows.getString("error_id"));
        put(row, "traceId", rows.getString("trace_id"));
        put(row, "appId", rows.getString("app_id"));
        put(row, "appCode", rows.getString("app_code"));
        put(row, "appName", rows.getString("app_name"));
        put(row, "endpointId", rows.getString("endpoint_id"));
        put(row, "endpointName", rows.getString("endpoint_name"));
        put(row, "method", rows.getString("method"));
        put(row, "path", rows.getString("path"));
        put(row, "revisionId", rows.getString("revision_id"));
        put(row, "revisionNumber", rows.getObject("revision_number"));
        put(row, "mode", rows.getString("mode"));
        put(row, "datasourceId", rows.getString("datasource_id"));
        put(row, "channel", rows.getString("channel"));
        String clientIp = rows.getString("client_ip");
        row.put("clientAddress", clientIp == null ? "" : clientIp);
        put(row, "clientIp", clientIp);
        put(row, "peerAddress", rows.getString("peer_address"));
        put(row, "userAgent", rows.getString("user_agent"));
        put(row, "callerId", rows.getString("caller_id"));
        put(row, "requestBytes", rows.getObject("request_bytes"));
        put(row, "responseBytes", rows.getObject("response_bytes"));
        row.put("replayed", rows.getBoolean("replayed"));
        put(row, "idempotencyKeyHash", rows.getString("idempotency_key_hash"));
        row.put("outcome", rows.getString("outcome"));
        put(row, "resultCode", rows.getString("result_code"));
        put(row, "httpStatus", rows.getObject("http_status") instanceof Number n ? n.intValue() : null);
        put(row, "errorCode", rows.getString("error_code"));
        put(row, "errorMessage", rows.getString("error_message"));
        put(row, "durationMs", rows.getObject("duration_ms"));
        Object returned = rows.getObject("returned_rows");
        Object affected = rows.getObject("affected_rows");
        put(row, "returnedRows", returned);
        put(row, "affectedRows", affected);
        // 旧字段 rowCount：有返回行时是返回行数，否则是影响行数（与文件日志一致）。
        Object rowCount = returned instanceof Number n && n.longValue() > 0 ? returned : affected != null ? affected : returned;
        put(row, "rowCount", rowCount);
        put(row, "transactionStatus", rows.getString("transaction_status"));
        put(row, "externalCalls", rows.getObject("external_calls"));
        put(row, "serverInstance", rows.getString("server_instance"));
        row.put("test", false);
        row.put("source", "published");
        row.put("durable", true);
        return row;
    }

    private static void put(Map<String, Object> row, String key, Object value) { if (value != null) row.put(key, value); }

    private interface Work<T> { T run(Connection connection) throws SQLException; }

    /** 只读事务，语句超时 10 秒；超时与日志库不可用都转成页面能看懂的提示。 */
    private <T> T read(Work<T> work) {
        try {
            if (!readers.tryAcquire(5, java.util.concurrent.TimeUnit.SECONDS))
                throw new RuleException(429, "日志查询繁忙，请稍后再试", null, null, null, null, "BUSY");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new RuleException(429, "日志查询繁忙，请稍后再试", null, null, null, null, "BUSY");
        }
        try {
            return readLocked(work);
        } finally {
            readers.release();
        }
    }

    private <T> T readLocked(Work<T> work) {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            connection.setReadOnly(true);
            try {
                try (Statement statement = connection.createStatement()) {
                    statement.execute("SET LOCAL statement_timeout = '" + STATEMENT_TIMEOUT + "'");
                }
                T result = work.run(connection);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException failure) {
                try { connection.rollback(); } catch (SQLException ignored) { /* 连接随后归还 */ }
                throw failure;
            }
        } catch (SQLException failure) {
            if ("57014".equals(failure.getSQLState()))
                throw new RuleException(400, "查询超过 10 秒未完成，请缩小时间范围或先选择接口", "startTime", null, null, null, "QUERY_TIMEOUT");
            if ("42P01".equals(failure.getSQLState()) || "3F000".equals(failure.getSQLState()))
                throw RuleException.coded(503, "日志库尚未就绪，请稍后刷新");
            throw RuleException.coded(503, "日志库暂不可用：" + String.valueOf(failure.getMessage()).lines().findFirst().orElse(""));
        }
    }

    private static PreparedStatement prepare(Connection connection, String sql, List<Object> args) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        for (int i = 0; i < args.size(); i++) statement.setObject(i + 1, args.get(i));
        return statement;
    }

    private static void equal(StringBuilder where, List<Object> args, String column, String value) {
        if (!present(value)) return;
        where.append(" AND ").append(column).append(" = ?");
        args.add(value.trim());
    }

    /** 不区分大小写的包含匹配，任一列命中即可；用 strpos 而不是 LIKE，关键词里的 % 和 _ 不用转义。 */
    private static void contains(StringBuilder where, List<Object> args, String keyword, String... columns) {
        if (!present(keyword)) return;
        String needle = keyword.trim().toLowerCase(Locale.ROOT);
        where.append(" AND (");
        for (int i = 0; i < columns.length; i++) {
            if (i > 0) where.append(" OR ");
            where.append("strpos(lower(").append(columns[i]).append("), ?) > 0");
            args.add(needle);
        }
        where.append(")");
    }

    private static boolean present(String value) { return value != null && !value.isBlank(); }

    /** 游标：上一页最后一条的 (called_at 微秒, id)。 */
    record Cursor(OffsetDateTime at, String id) {
        static Cursor parse(String raw) {
            int split = raw.indexOf('_');
            try {
                if (split < 1 || split == raw.length() - 1) throw new IllegalArgumentException();
                long micros = Long.parseLong(raw.substring(0, split));
                Instant at = Instant.ofEpochSecond(Math.floorDiv(micros, 1_000_000L), Math.floorMod(micros, 1_000_000L) * 1_000L);
                return new Cursor(OffsetDateTime.ofInstant(at, ZoneOffset.UTC), raw.substring(split + 1));
            } catch (RuntimeException malformed) {
                throw RuleException.bad("翻页游标无效，请从第一页重新查询", "before");
            }
        }

        String format() {
            Instant instant = at.toInstant();
            return (instant.getEpochSecond() * 1_000_000L + instant.getNano() / 1_000L) + "_" + id;
        }
    }
}
