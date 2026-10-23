package com.lingye.server.contract;

import com.lingye.server.RuleException;
import com.lingye.server.calllog.CallLogDatabase;
import com.lingye.server.calllog.CallLogReader;
import com.lingye.server.store.DurableCallLogStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.ObjectMapper;

/**
 * 调用日志查询：按应用/接口/结果/关键字/时间筛选、分页，展示前对请求参数与响应正文脱敏。
 * 只读取调用日志存储，不涉及目录状态。两种存储二选一：文件 open-calls.jsonl（默认），
 * 或启用 LINGYE_CALL_LOG_STORE=postgres 后的日志库（列表只含摘要，报文在详情里按需读取）。
 */
final class CallLogQueries {
    private final DurableCallLogStore callLogs;
    private final CallLogDatabase database;
    private final ObjectMapper mapper;

    CallLogQueries(DurableCallLogStore callLogs, ObjectMapper mapper) {
        this.callLogs = callLogs;
        this.database = null;
        this.mapper = mapper;
    }

    CallLogQueries(CallLogDatabase database, ObjectMapper mapper) {
        this.callLogs = null;
        this.database = database;
        this.mapper = mapper;
    }

    /** 接口详情的调用记录（流式，供 HTTP 直接序列化）。 */
    Map<String, Object> callsStreamed(String appId, String endpointId, int limit, int offset) {
        int safeLimit = limit < 1 ? 50 : Math.min(limit, 200);
        if (database != null) return endpointCallsFromDatabase(appId, endpointId, safeLimit, Math.max(0, offset));
        return pageCalls(selectCalls(appId, endpointId, ""), safeLimit, Math.max(0, offset), false, true);
    }

    Map<String, Object> calls(String appId, String endpointId, int limit, int offset) {
        int safeLimit = limit < 1 ? 50 : Math.min(limit, 200);
        int safeOffset = Math.max(0, offset);
        if (database != null) return endpointCallsFromDatabase(appId, endpointId, safeLimit, safeOffset);
        return pageCalls(selectCalls(appId, endpointId, ""), safeLimit, safeOffset, false);
    }

    /** 接口的调用记录查整个保留期（走 endpoint_id + called_at 索引）。 */
    private Map<String, Object> endpointCallsFromDatabase(String appId, String endpointId, int limit, int offset) {
        CallLogReader reader = database.reader();
        var page = reader.query(new CallLogReader.Query(filterText(appId), filterText(endpointId), null, null, null, null, null, null,
                null, null, null, null, null, reader.oldestKept(), null, limit, offset, null));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("total", page.total());
        body.put("totalCapped", page.totalCapped());
        body.put("items", presentAll(page.items()));
        body.put("persistence", persistence());
        return body;
    }

    /** 单条调用的完整记录（含脱敏后的报文）。日志库模式下 at 必填；full 为 false 时大报文只返回前 64 KB。 */
    Map<String, Object> detail(String id, String at, boolean full) {
        String key = filterText(id);
        if (key.isEmpty()) throw RuleException.bad("缺少日志编号", "id");
        Map<String, Object> row;
        if (database != null) {
            Instant when = parseCallTimeBound(filterText(at), false);
            if (when == null) throw RuleException.bad("缺少或无法识别调用时间", "at");
            row = database.reader().detail(key, when, full);
        } else {
            var page = callLogs.query(candidate -> confirmableCall(candidate) && key.equals(String.valueOf(candidate.get("id"))), 1, 0);
            var found = page.items().iterator();
            row = found.hasNext() ? found.next() : null;
        }
        if (row == null) throw RuleException.coded(404, "调用记录不存在或已超过保留期");
        return presentCall(row);
    }

    Map<String, Object> logs(String appId, String endpointId, String outcome, String limitRaw, String offsetRaw) {
        return logs(appId, endpointId, outcome, null, null, null, null, null, null, null, limitRaw, offsetRaw);
    }

    Map<String, Object> logs(String appId, String endpointId, String outcome,
                                                  String appKeyword, String endpointKeyword, String payloadKeyword,
                                                  String startTime, String endTime,
                                                  String limitRaw, String offsetRaw) {
        return logs(appId, endpointId, outcome, appKeyword, endpointKeyword, payloadKeyword, null, null, startTime, endTime, limitRaw, offsetRaw);
    }

    Map<String, Object> logs(String appId, String endpointId, String outcome,
                                                  String appKeyword, String endpointKeyword, String payloadKeyword,
                                                  String requestKeyword, String responseKeyword,
                                                  String startTime, String endTime,
                                                  String limitRaw, String offsetRaw) {
        return logs(appId, endpointId, outcome, appKeyword, endpointKeyword, payloadKeyword, requestKeyword, responseKeyword,
                startTime, endTime, limitRaw, offsetRaw, false);
    }

    Map<String, Object> logs(String appId, String endpointId, String outcome,
                                                  String appKeyword, String endpointKeyword, String payloadKeyword,
                                                  String requestKeyword, String responseKeyword, String startTime, String endTime,
                                                  String limitRaw, String offsetRaw, boolean streamed) {
        return logs(CallLogSearch.of(appId, endpointId, outcome, appKeyword, endpointKeyword, payloadKeyword, requestKeyword, responseKeyword,
                startTime, endTime, limitRaw, offsetRaw), streamed);
    }

    Map<String, Object> logs(CallLogSearch search, boolean streamed) {
        String outcomeFilter = filterText(search.outcome());
        if (!outcomeFilter.isEmpty() && !"success".equals(outcomeFilter) && !"failed".equals(outcomeFilter) && !"unknown".equals(outcomeFilter)) {
            throw RuleException.bad("结果只能是 success、failed 或 unknown", "outcome");
        }
        int limit = queryBound(search.limit(), "limit", 50, true);
        int offset = queryBound(search.offset(), "offset", 0, false);
        Integer httpStatus = httpStatus(search.httpStatus());
        String channel = filterText(search.channel()).toLowerCase(java.util.Locale.ROOT);
        if (database != null) return logsFromDatabase(search, outcomeFilter, httpStatus, channel, limit, offset);
        var keywordFilter = selectCalls(
                filterText(search.appId()),
                filterText(search.endpointId()),
                outcomeFilter,
                filterText(search.appKeyword()),
                filterText(search.endpointKeyword()),
                filterText(search.payloadKeyword()),
                filterText(search.requestKeyword()),
                filterText(search.responseKeyword()),
                filterText(search.startTime()),
                filterText(search.endTime()));
        String requestId = filterText(search.requestId());
        String errorId = filterText(search.errorId());
        String lookup = filterText(search.lookup());
        java.util.function.Predicate<Map<String, Object>> filter = row -> keywordFilter.test(row)
                && (httpStatus == null || row.get("httpStatus") instanceof Number n && n.intValue() == httpStatus)
                && (channel.isEmpty() || channel.equals(row.get("channel")))
                && (requestId.isEmpty() || requestId.equals(row.get("requestId")))
                && (errorId.isEmpty() || errorId.equals(row.get("errorId")))
                && (lookup.isEmpty() || lookup.equals(row.get("requestId")) || lookup.equals(row.get("errorId")));
        return pageCalls(filter, limit, offset, true, streamed);
    }

    private Map<String, Object> logsFromDatabase(CallLogSearch search, String outcome, Integer httpStatus, String channel, int limit, int offset) {
        Instant start = timeBound(search.startTime(), false, "startTime");
        Instant end = timeBound(search.endTime(), true, "endTime");
        var page = database.reader().query(new CallLogReader.Query(filterText(search.appId()), filterText(search.endpointId()), outcome,
                filterText(search.appKeyword()), filterText(search.endpointKeyword()), filterText(search.requestKeyword()),
                filterText(search.responseKeyword()), filterText(search.payloadKeyword()), httpStatus, channel,
                filterText(search.requestId()), filterText(search.errorId()), filterText(search.lookup()), start, end,
                limit, offset, filterText(search.before())));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", presentAll(page.items()));
        body.put("total", page.total());
        body.put("totalCapped", page.totalCapped());
        body.put("limit", limit);
        body.put("offset", offset);
        body.put("nextBefore", page.nextBefore());
        Map<String, Object> range = new LinkedHashMap<>();
        range.put("start", page.start().atZone(Platform.TAIPEI).toOffsetDateTime().toString());
        range.put("end", page.end().atZone(Platform.TAIPEI).toOffsetDateTime().toString());
        range.put("defaulted", page.defaultRange());
        body.put("range", range);
        body.put("persistence", persistence());
        return body;
    }

    /** 日志库模式的保存状态：沿用文件模式的 durable / failureCount / droppedCount，细节在 database 里。 */
    private Map<String, Object> persistence() {
        Map<String, Object> status = database.status();
        Map<String, Object> persistence = new LinkedHashMap<>();
        persistence.put("store", "postgres");
        persistence.put("durable", Boolean.TRUE.equals(status.get("ready")) && status.get("lastError") == null);
        persistence.put("failureCount", status.get("failureCount"));
        persistence.put("droppedCount", status.get("droppedCount"));
        persistence.put("database", status);
        return persistence;
    }

    private List<Map<String, Object>> presentAll(List<Map<String, Object>> rows) {
        List<Map<String, Object>> presented = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) presented.add(presentCall(row));
        return presented;
    }

    private static Integer httpStatus(String raw) {
        String text = filterText(raw);
        if (text.isEmpty()) return null;
        if (!text.matches("[1-5][0-9]{2}")) throw RuleException.bad("状态码必须是 100–599 的整数", "httpStatus");
        return Integer.parseInt(text);
    }

    private static Instant timeBound(String raw, boolean isEnd, String field) {
        String text = filterText(raw);
        if (text.isEmpty()) return null;
        Instant parsed = parseCallTimeBound(text, isEnd);
        if (parsed == null) throw RuleException.bad("时间格式无法识别，请使用 yyyy-MM-dd HH:mm[:ss]", field);
        return parsed;
    }

    java.util.function.Predicate<Map<String, Object>> selectCalls(String appId, String endpointId, String outcome) {
        return selectCalls(appId, endpointId, outcome, "", "", "", "", "", "", "");
    }

    java.util.function.Predicate<Map<String, Object>> selectCalls(String appId, String endpointId, String outcome,
                                                  String appKeyword, String endpointKeyword, String payloadKeyword,
                                                  String requestKeyword, String responseKeyword,
                                                  String startTime, String endTime) {
        String appFilter = filterText(appId);
        String endpointFilter = filterText(endpointId);
        String outcomeFilter = filterText(outcome);
        String appKw = filterText(appKeyword).toLowerCase(java.util.Locale.ROOT);
        String epKw = filterText(endpointKeyword).toLowerCase(java.util.Locale.ROOT);
        String payloadKw = filterText(payloadKeyword).toLowerCase(java.util.Locale.ROOT);
        String reqKw = filterText(requestKeyword).toLowerCase(java.util.Locale.ROOT);
        String respKw = filterText(responseKeyword).toLowerCase(java.util.Locale.ROOT);
        String startRaw = filterText(startTime);
        String endRaw = filterText(endTime);
        Instant startInstant = parseCallTimeBound(startRaw, false);
        Instant endInstant = parseCallTimeBound(endRaw, true);

        return row -> {
            if (!confirmableCall(row)) return false;
            if (!appFilter.isEmpty() && !appFilter.equals(String.valueOf(row.get("appId")))) return false;
            if (!endpointFilter.isEmpty() && !endpointFilter.equals(String.valueOf(row.get("endpointId")))) return false;
            if (!outcomeFilter.isEmpty() && !outcomeFilter.equals(String.valueOf(row.get("outcome")))) return false;
            if ((!startRaw.isEmpty() || !endRaw.isEmpty()) && !matchesCallTime(row.get("at"), startRaw, startInstant, endRaw, endInstant)) return false;
            if (!appKw.isEmpty() && !matchesAnyField(appKw, row.get("appName"), row.get("appCode"), row.get("appId"))) return false;
            if (!epKw.isEmpty() && !matchesAnyField(epKw, row.get("endpointName"), row.get("path"), row.get("method"), row.get("endpointId"))) return false;
            if (!payloadKw.isEmpty() && !matchesPayload(row, payloadKw)) return false;
            if (!reqKw.isEmpty() && !matchesRequestPayload(row, reqKw)) return false;
            if (!respKw.isEmpty() && !matchesResponsePayload(row, respKw)) return false;
            return true;
        };
    }

    private static boolean matchesAnyField(String keywordLower, Object... values) {
        for (Object val : values) {
            if (val == null) continue;
            if (String.valueOf(val).toLowerCase(java.util.Locale.ROOT).contains(keywordLower)) return true;
        }
        return false;
    }

    private boolean matchesRequestPayload(Map<String, Object> row, String keywordLower) {
        Object maskedParams = Platform.maskValue(row.get("requestParams") == null ? Map.of() : row.get("requestParams"));
        return containsInPayloadValue(maskedParams, keywordLower);
    }

    private boolean matchesResponsePayload(Map<String, Object> row, String keywordLower) {
        if (row.containsKey("responseBody")) {
            Object maskedResponse = Platform.maskValue(row.get("responseBody"));
            if (containsInPayloadValue(maskedResponse, keywordLower)) return true;
        }
        return matchesAnyField(keywordLower, row.get("errorMessage"), row.get("resultCode"), row.get("requestId"), row.get("errorId"));
    }

    private boolean matchesPayload(Map<String, Object> row, String keywordLower) {
        return matchesRequestPayload(row, keywordLower) || matchesResponsePayload(row, keywordLower);
    }

    private boolean containsInPayloadValue(Object maskedValue, String keywordLower) {
        if (maskedValue == null) {
            return "null".contains(keywordLower);
        }
        if (maskedValue instanceof String s && s.toLowerCase(java.util.Locale.ROOT).contains(keywordLower)) {
            return true;
        }
        try {
            String serialized = mapper.writeValueAsString(maskedValue);
            if (serialized != null && serialized.toLowerCase(java.util.Locale.ROOT).contains(keywordLower)) {
                return true;
            }
        } catch (Exception ignored) {
        }
        return String.valueOf(maskedValue).toLowerCase(java.util.Locale.ROOT).contains(keywordLower);
    }

    private static Instant parseCallTimeBound(String raw, boolean isEnd) {
        if (raw == null || raw.isBlank()) return null;
        String text = raw.trim();
        try {
            return java.time.OffsetDateTime.parse(text).toInstant();
        } catch (Exception ignored) {
        }
        try {
            return Instant.parse(text);
        } catch (Exception ignored) {
        }
        String normalized = text.replace(' ', 'T');
        try {
            if (normalized.matches("\\d{4}-\\d{2}-\\d{2}")) {
                java.time.LocalDate date = java.time.LocalDate.parse(normalized);
                java.time.LocalDateTime ldt = isEnd ? date.atTime(23, 59, 59, 999_999_999) : date.atStartOfDay();
                return ldt.atZone(Platform.TAIPEI).toInstant();
            }
            if (normalized.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}")) {
                java.time.LocalDateTime ldt = java.time.LocalDateTime.parse(normalized);
                if (isEnd) ldt = ldt.withSecond(59).withNano(999_999_999);
                return ldt.atZone(Platform.TAIPEI).toInstant();
            }
            if (normalized.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}")) {
                java.time.LocalDateTime ldt = java.time.LocalDateTime.parse(normalized);
                if (isEnd) ldt = ldt.withNano(999_999_999);
                return ldt.atZone(Platform.TAIPEI).toInstant();
            }
            java.time.LocalDateTime ldt = java.time.LocalDateTime.parse(normalized);
            return ldt.atZone(Platform.TAIPEI).toInstant();
        } catch (Exception ignored) {
        }
        return null;
    }

    private static boolean matchesCallTime(Object rowAtObj, String startRaw, Instant startInstant, String endRaw, Instant endInstant) {
        if (rowAtObj == null) return false;
        String rowAtText = String.valueOf(rowAtObj).trim();
        if (rowAtText.isEmpty()) return false;
        Instant rowInstant = parseCallTimeBound(rowAtText, false);
        if (rowInstant != null) {
            if (!startRaw.isEmpty()) {
                if (startInstant != null) {
                    if (rowInstant.isBefore(startInstant)) return false;
                } else if (!normalizeTimeDisplay(rowAtText).contains(startRaw.toLowerCase(java.util.Locale.ROOT))) {
                    return false;
                }
            }
            if (!endRaw.isEmpty()) {
                if (endInstant != null) {
                    if (rowInstant.isAfter(endInstant)) return false;
                } else if (!normalizeTimeDisplay(rowAtText).contains(endRaw.toLowerCase(java.util.Locale.ROOT))) {
                    return false;
                }
            }
            return true;
        }
        String normRow = normalizeTimeDisplay(rowAtText);
        if (!startRaw.isEmpty() && normRow.compareTo(normalizeTimeDisplay(startRaw)) < 0 && !normRow.contains(startRaw.toLowerCase(java.util.Locale.ROOT))) {
            return false;
        }
        if (!endRaw.isEmpty() && normRow.compareTo(normalizeTimeDisplay(endRaw)) > 0 && !normRow.contains(endRaw.toLowerCase(java.util.Locale.ROOT))) {
            return false;
        }
        return true;
    }

    private static String normalizeTimeDisplay(String raw) {
        return raw.trim().replace('T', ' ').toLowerCase(java.util.Locale.ROOT);
    }

    Map<String, Object> pageCalls(java.util.function.Predicate<Map<String, Object>> filter, int limit, int offset, boolean admin) {
        return pageCalls(filter, limit, offset, admin, false);
    }

    Map<String, Object> pageCalls(java.util.function.Predicate<Map<String, Object>> filter, int limit, int offset, boolean admin, boolean streamed) {
        var page = callLogs.query(filter, limit, offset);
        Iterable<Map<String, Object>> presented = () -> new java.util.Iterator<>() {
            private final java.util.Iterator<Map<String, Object>> entries = page.items().iterator();
            public boolean hasNext() { return entries.hasNext(); }
            public Map<String, Object> next() { return presentCall(entries.next()); }
        };
        Object items;
        if (streamed) items = presented;
        else {
            List<Map<String, Object>> eager = new ArrayList<>();
            presented.forEach(eager::add);
            items = eager;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        if (admin) {
            body.put("items", items);
            body.put("total", page.total());
            body.put("limit", limit);
            body.put("offset", offset);
        } else {
            body.put("total", page.total());
            body.put("items", items);
        }
        body.put("persistence", callLogs.status());
        return body;
    }

    private Map<String, Object> presentCall(Map<String, Object> row) {
        Map<String, Object> copy = new LinkedHashMap<>();
        boolean sawParams = false;
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            if ("requestParams".equals(entry.getKey())) {
                sawParams = true;
                copy.put("requestParams", Platform.maskValue(entry.getValue() == null ? Map.of() : entry.getValue()));
            } else if ("responseBody".equals(entry.getKey())) {
                copy.put("responseBody", Platform.maskValue(entry.getValue()));
            } else {
                copy.put(entry.getKey(), entry.getValue());
            }
        }
        // 日志库列表只有摘要，报文在详情里读；报文过大只给前 64 KB 预览时也不补空参数。
        if (!sawParams && !copy.containsKey("payloadDeferred") && !copy.containsKey("requestPreview")) copy.put("requestParams", Map.of());
        return copy;
    }

    private static boolean confirmableCall(Map<String, Object> row) {
        if (row == null || truthy(row.get("test"))) return false;
        if (blankText(row.get("appId")) || blankText(row.get("endpointId")) || blankText(row.get("revisionId"))) return false;
        Object source = row.get("source");
        if (source == null || String.valueOf(source).isBlank()) return true;
        if (!"published".equals(String.valueOf(source))) return false;
        return !blankText(row.get("appCode")) && !blankText(row.get("appName")) && !blankText(row.get("endpointName"))
                && !blankText(row.get("method")) && !blankText(row.get("path")) && !blankText(row.get("outcome"));
    }

    private static boolean truthy(Object value) {
        if (value instanceof Boolean flag) return flag;
        if (value instanceof String text) return "true".equalsIgnoreCase(text.trim());
        if (value instanceof Number number) return number.intValue() != 0;
        return false;
    }

    private static boolean blankText(Object value) {
        return value == null || String.valueOf(value).isBlank();
    }

    private static String filterText(String value) {
        return value == null ? "" : value.trim();
    }

    private static int queryBound(String raw, String field, int fallback, boolean limit) {
        if (raw == null || raw.isBlank()) return fallback;
        String text = raw.trim();
        if (!text.matches("-?[0-9]+")) throw RuleException.bad("必须是整数", field);
        int value;
        try {
            value = Integer.parseInt(text);
        } catch (NumberFormatException error) {
            throw RuleException.bad("必须是整数", field);
        }
        if (limit) return value < 1 ? fallback : Math.min(value, 200);
        return Math.max(0, value);
    }
}
