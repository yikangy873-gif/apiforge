package com.lingye.server.contract;

import com.lingye.server.RuleException;
import com.lingye.server.store.DurableCallLogStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.ObjectMapper;

/**
 * 调用日志查询：按应用/接口/结果/关键字/时间筛选、分页，展示前对请求参数与响应正文脱敏。
 * 只读取调用日志存储，不涉及目录状态。
 */
final class CallLogQueries {
    private final DurableCallLogStore callLogs;
    private final ObjectMapper mapper;
    private final java.util.function.Supplier<Map<String, Object>> databaseStatus;

    CallLogQueries(DurableCallLogStore callLogs, ObjectMapper mapper) { this(callLogs, mapper, null); }

    /** @param databaseStatus 调用日志写库状态；未启用写库时为 null。 */
    CallLogQueries(DurableCallLogStore callLogs, ObjectMapper mapper, java.util.function.Supplier<Map<String, Object>> databaseStatus) {
        this.callLogs = callLogs;
        this.mapper = mapper;
        this.databaseStatus = databaseStatus;
    }

    /** 接口详情的调用记录（流式，供 HTTP 直接序列化）。 */
    Map<String, Object> callsStreamed(String appId, String endpointId, int limit, int offset) {
        int safeLimit = limit < 1 ? 50 : Math.min(limit, 200);
        return pageCalls(selectCalls(appId, endpointId, ""), safeLimit, Math.max(0, offset), false, true);
    }

    Map<String, Object> calls(String appId, String endpointId, int limit, int offset) {
        int safeLimit = limit < 1 ? 50 : Math.min(limit, 200);
        int safeOffset = Math.max(0, offset);
        return pageCalls(selectCalls(appId, endpointId, ""), safeLimit, safeOffset, false);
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
        String outcomeFilter = filterText(outcome);
        if (!outcomeFilter.isEmpty() && !"success".equals(outcomeFilter) && !"failed".equals(outcomeFilter) && !"unknown".equals(outcomeFilter)) {
            throw RuleException.bad("结果只能是 success、failed 或 unknown", "outcome");
        }
        int limit = queryBound(limitRaw, "limit", 50, true);
        int offset = queryBound(offsetRaw, "offset", 0, false);
        return pageCalls(selectCalls(
                filterText(appId),
                filterText(endpointId),
                outcomeFilter,
                filterText(appKeyword),
                filterText(endpointKeyword),
                filterText(payloadKeyword),
                filterText(requestKeyword),
                filterText(responseKeyword),
                filterText(startTime),
                filterText(endTime)), limit, offset, true, streamed);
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
        Map<String, Object> persistence = callLogs.status();
        if (databaseStatus != null) {
            persistence = new LinkedHashMap<>(persistence);
            persistence.put("database", databaseStatus.get());
        }
        body.put("persistence", persistence);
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
        if (!sawParams) copy.put("requestParams", Map.of());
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
