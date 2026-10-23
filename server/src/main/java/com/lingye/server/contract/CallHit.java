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
    App app; Endpoint endpoint; PublishedSnapshot snap; String requestPath;
    /** 请求来源与执行结果的补充信息（docs/设计/2026-10-22-调用日志存储方案.md 第 5 节），按调用过程逐步填入。 */
    String channel;
    String clientIp;
    String peerAddress;
    String userAgent;
    String traceId;
    Integer requestBytes;
    String mode;
    String datasourceId;
    Integer returnedRows;
    Long affectedRows;
    String transactionStatus;
    Integer externalCalls;
    String errorCode;
    /** 幂等重放：带同一幂等键的重复请求直接返回第一次的结果，不再执行（第 3 批起补记）。 */
    boolean replayed;
    /** 幂等键的 SHA-256（不存原值），原始调用与重放可按它对上。 */
    String idempotencyKeyHash;
    /** 入口协议与接口发布的协议不符（解析路由时置位），用于拒绝计数。 */
    boolean transportDenied;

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
        // clientAddress 保持页面原有含义“客户端”，经受信代理转发时为真实客户端 IP。
        row.put("clientAddress", clientIp != null ? clientIp : clientAddress == null ? "" : clientAddress);
        row.put("clientIp", clientIp != null ? clientIp : clientAddress);
        row.put("peerAddress", peerAddress != null ? peerAddress : clientAddress);
        row.put("channel", channel);
        row.put("userAgent", userAgent);
        row.put("traceId", traceId);
        row.put("requestBytes", requestBytes);
        row.put("mode", mode);
        row.put("datasourceId", datasourceId);
        row.put("requestParams", Platform.maskParams(requestParams));
        row.put("outcome", outcome);
        row.put("resultCode", resultCode);
        row.put("httpStatus", httpStatus);
        row.put("durationMs", durationMs);
        row.put("rowCount", rowCount);
        row.put("returnedRows", returnedRows);
        row.put("affectedRows", affectedRows);
        row.put("transactionStatus", transactionStatus);
        row.put("externalCalls", externalCalls);
        row.put("errorMessage", errorMessage);
        row.put("errorId", errorId);
        row.put("errorCode", "success".equals(outcome) ? null : errorCode);
        row.put("requestId", com.lingye.server.support.RequestIds.resolve(requestId));
        if (replayed) row.put("replayed", true);
        if (idempotencyKeyHash != null) row.put("idempotencyKeyHash", idempotencyKeyHash);
        row.put("test", false);
        row.put("source", "published");
        // JSON nodes and ordinary maps must pass through the same recursive masking before disk.
        // A captured JSON null is distinct from an older record without a responseBody field.
        row.put("responseBody", Platform.maskValue(mapper.convertValue(responseBody, Object.class)));
        return row;
    }
}
