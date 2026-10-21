package com.lingye.server.contract;

import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.ObjectMapper;

/** 一次正式调用命中的接口身份（解析路由时填入），以及据此生成的调用日志记录。 */
final class CallHit {
    boolean recordable;
    String appId;
    String appCode;
    String appName;
    String endpointId;
    String endpointName;
    String method;
    String path;
    String revisionId;
    Long revisionNumber;
    Platform.App app; Platform.Endpoint endpoint; Platform.PublishedSnapshot snap; String requestPath;

    /** 调用日志记录：请求参数与响应正文落盘前递归脱敏；JSON null 与缺少 responseBody 的旧记录不同。 */
    Map<String, Object> logRow(String clientAddress, Map<String, Object> requestParams, String outcome, String resultCode, int httpStatus,
                               long durationMs, Integer rowCount, String errorMessage, String errorId, String requestId, Object responseBody,
                               ObjectMapper mapper) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", Platform.id());
        row.put("at", Platform.now());
        row.put("appId", appId);
        row.put("appCode", appCode);
        row.put("appName", appName);
        row.put("endpointId", endpointId);
        row.put("endpointName", endpointName);
        row.put("method", method);
        row.put("path", path);
        row.put("revisionId", revisionId);
        row.put("revisionNumber", revisionNumber);
        row.put("clientAddress", clientAddress == null ? "" : clientAddress);
        row.put("requestParams", Platform.maskParams(requestParams));
        row.put("outcome", outcome);
        row.put("resultCode", resultCode);
        row.put("httpStatus", httpStatus);
        row.put("durationMs", durationMs);
        row.put("rowCount", rowCount);
        row.put("errorMessage", errorMessage);
        row.put("errorId", errorId);
        row.put("requestId", com.lingye.server.support.RequestIds.resolve(requestId));
        row.put("test", false);
        row.put("source", "published");
        // JSON nodes and ordinary maps must pass through the same recursive masking before disk.
        // A captured JSON null is distinct from an older record without a responseBody field.
        row.put("responseBody", Platform.maskValue(mapper.convertValue(responseBody, Object.class)));
        return row;
    }
}
