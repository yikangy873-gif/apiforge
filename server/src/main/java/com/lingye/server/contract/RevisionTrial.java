package com.lingye.server.contract;

import com.lingye.server.RuleException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 版本试运行：试运行开始前复制的修订快照（执行期间草稿、发布和路由可以变化，这份副本不变），
 * 以及试运行请求的解析、版本详情视图与结果标记。执行本身在 Platform。
 */
final class RevisionTrial {
    private static final ObjectMapper JSON = new ObjectMapper();

    /** 试运行请求：本次请求体、请求头、查询参数，以及是否允许外部 HTTP 调用。 */
    record Request(Map<String, Object> payload, Map<String, Object> headers, Map<String, Object> query, boolean allowExternalCalls) {}

    final String revisionId;
    final Long revisionNumber;
    final boolean published;
    final boolean currentDraft;
    final String mode;
    final String method;
    final String path;
    final String pathMode;
    final int successHttpStatus;
    final String transport;
    final String requestPath;
    final String contentType;
    final String datasourceId;
    final String datasourceName;
    final String jsonExample;
    final List<Platform.Param> params;
    final String responseEncoding;
    final String responseShape;
    final String responseTemplate;
    final String responseScript;
    final String successCode;
    final String successMessage;
    final String failureCode;
    final String failureMessage;
    final String createdAt;
    final String publishedAt;
    final String sql;
    final int timeoutSec;
    final int maxReturnRows;
    final int maxAffectedRows;
    final JsonNode plan;
    final String planProblem;
    final Platform.Source source;
    final String sourceProblem;
    final ResponseRenderer.Config response;

    RevisionTrial(String revisionId, Long revisionNumber, boolean published, boolean currentDraft, String mode, String method, String path,
                  String pathMode, int successHttpStatus, String transport, String requestPath, String contentType, String datasourceId, String datasourceName,
                  String jsonExample, List<Platform.Param> params, String responseEncoding, String responseShape, String responseTemplate, String responseScript,
                  String successCode, String successMessage, String failureCode, String failureMessage, String createdAt, String publishedAt,
                  String sql, int timeoutSec, int maxReturnRows, int maxAffectedRows, JsonNode plan, String planProblem, Platform.Source source, String sourceProblem) {
        this.revisionId = revisionId;
        this.revisionNumber = revisionNumber;
        this.published = published;
        this.currentDraft = currentDraft;
        this.mode = mode;
        this.method = method;
        this.path = path;
        this.pathMode = pathMode;
        this.successHttpStatus = successHttpStatus;
        this.transport = transport;
        this.requestPath = requestPath;
        this.contentType = contentType;
        this.datasourceId = datasourceId;
        this.datasourceName = datasourceName;
        this.jsonExample = jsonExample;
        this.params = params;
        this.responseEncoding = responseEncoding;
        this.responseShape = responseShape;
        this.responseTemplate = responseTemplate;
        this.responseScript = responseScript;
        this.successCode = successCode;
        this.successMessage = successMessage;
        this.failureCode = failureCode;
        this.failureMessage = failureMessage;
        this.createdAt = createdAt;
        this.publishedAt = publishedAt;
        this.sql = sql;
        this.timeoutSec = timeoutSec;
        this.maxReturnRows = maxReturnRows;
        this.maxAffectedRows = maxAffectedRows;
        this.plan = plan;
        this.planProblem = planProblem;
        this.source = source;
        this.sourceProblem = sourceProblem;
        String shape = responseShape == null || responseShape.isBlank() ? "rows" : responseShape;
        String encoding = responseEncoding == null || responseEncoding.isBlank() ? "legacy" : responseEncoding;
        this.response = new ResponseRenderer.Config(shape, responseTemplate == null ? "" : responseTemplate, successCode, successMessage, failureCode, failureMessage, encoding, responseScript);
    }

    /** 版本详情视图（不含执行用的 SQL 计划、数据源对象）。 */
    Map<String, Object> view() {
        RevisionTrial trial = this;
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("revisionId", trial.revisionId);
        row.put("revisionNumber", trial.revisionNumber);
        row.put("timeoutSec", trial.timeoutSec);
        row.put("published", trial.published);
        row.put("currentDraft", trial.currentDraft);
        row.put("mode", trial.mode);
        row.put("method", trial.method);
        row.put("path", trial.path);
        row.put("pathMode", trial.pathMode);
        row.put("successHttpStatus", trial.successHttpStatus);
        row.put("transport", trial.transport);
        row.put("requestPath", trial.requestPath);
        row.put("contentType", trial.contentType);
        row.put("datasourceId", trial.datasourceId);
        row.put("datasourceName", trial.datasourceName);
        row.put("jsonExample", trial.jsonExample);
        row.put("params", trial.params);
        row.put("responseEncoding", trial.responseEncoding);
        row.put("responseShape", trial.responseShape);
        row.put("responseTemplate", trial.responseTemplate);
        row.put("responseScript", trial.responseScript);
        row.put("successCode", trial.successCode);
        row.put("successMessage", trial.successMessage);
        row.put("failureCode", trial.failureCode);
        row.put("failureMessage", trial.failureMessage);
        if (trial.createdAt != null) row.put("createdAt", trial.createdAt);
        if (trial.publishedAt != null) row.put("publishedAt", trial.publishedAt);
        return row;
    }

    /** 版本试运行只接受 payload/headers/query/allowExternalCalls，不得覆盖配置。 */
    static Request parseRequest(JsonNode body) {
        if (body == null || body.isNull() || body.isMissingNode()) body = JSON.createObjectNode();
        if (!body.isObject()) throw RuleException.bad("版本试运行请求必须是 JSON 对象");
        for (var entry : body.properties()) {
            String key = entry.getKey();
            if (!key.equals("payload") && !key.equals("headers") && !key.equals("query") && !key.equals("allowExternalCalls")) {
                throw RuleException.bad("版本试运行不能覆盖配置：" + key, key);
            }
        }
        if (body.has("allowExternalCalls") && !body.path("allowExternalCalls").isBoolean())
            throw RuleException.bad("allowExternalCalls 必须是布尔值", "allowExternalCalls");
        return new Request(objectField(body, "payload"), headerField(body), objectField(body, "query"), body.path("allowExternalCalls").asBoolean(false));
    }

    /** 请求中可选的 JSON 对象字段（payload/query），测试与试运行共用。 */
    static Map<String, Object> objectField(JsonNode body, String field) {
        if (!body.has(field)) return Map.of();
        JsonNode node = body.get(field);
        if (node == null || node.isNull() || !node.isObject()) throw RuleException.bad(field + " 必须是 JSON 对象", field);
        return Platform.payload(node);
    }

    /** 请求头只接受字符串值，测试与试运行共用。 */
    static Map<String, Object> headerField(JsonNode body) {
        if (!body.has("headers")) return Map.of();
        JsonNode node = body.get("headers");
        if (node == null || node.isNull() || !node.isObject()) throw RuleException.bad("headers 必须是 JSON 对象", "headers");
        Map<String, Object> values = new LinkedHashMap<>();
        node.properties().forEach(entry -> {
            if (!entry.getValue().isString()) throw RuleException.bad("请求头的值必须是字符串", "headers." + entry.getKey());
            values.put(entry.getKey(), entry.getValue().asString());
        });
        return values;
    }

    /** 版本试运行结果固定为草稿测试，不回写测试证明。 */
    static void stamp(Map<String, Object> result, RevisionTrial trial, String requestId) {
        result.put("draft", true);
        result.put("revisionId", trial.revisionId);
        result.put("revisionNumber", trial.revisionNumber);
        result.put("source", "revision_test");
        result.put("testedRevisionId", null);
        result.put("testedRevisionNumber", null);
        result.put("requestId", com.lingye.server.support.RequestIds.resolve(requestId));
    }

    static String storedStamp(ObjectNode extensions, String field) {
        if (extensions == null || !extensions.path(field).isString()) return null;
        String value = extensions.path(field).asString().trim();
        return value.isEmpty() ? null : value;
    }

}
