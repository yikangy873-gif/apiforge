package com.lingye.server.contract;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 接口配置指纹的唯一计算处。草稿、测试证明、发布快照与流程试跑都经由这里，任何一侧都不得手工拼接。
 * 输出格式已持久化在 testedStamp / publishedStamp 中，改动必须保持既有配置逐字不变（见 ConfigFingerprintTest 金标准）。
 */
final class ConfigFingerprint {
    private static final ObjectMapper JSON = new ObjectMapper();

    private ConfigFingerprint() {}

    /** 参与指纹的全部配置项；草稿测试按请求覆盖后的值构造，其余直接取自接口或快照。 */
    record Parts(String method, String path, String sql, int timeoutSec, int maxReturnRows, int maxAffectedRows,
                 String jsonExample, String datasourceId, List<Platform.Param> params, ResponseRenderer.Config response,
                 String mode, JsonNode workflow, JsonNode responseMapping,
                 String pathMode, int successHttpStatus, String transport) {}

    static String of(Platform.Endpoint endpoint) {
        return of(new Parts(endpoint.method, endpoint.path, endpoint.sql, endpoint.timeoutSec, endpoint.maxReturnRows,
                endpoint.maxAffectedRows, endpoint.jsonExample, endpoint.datasourceId, endpoint.params, endpoint.responseConfig(),
                endpoint.mode, endpoint.workflow, endpoint.responseMapping,
                endpoint.pathMode, endpoint.successHttpStatus, endpoint.transport));
    }

    static String of(Platform.PublishedSnapshot snap) {
        return of(new Parts(snap.method, snap.path, snap.sql, snap.timeoutSec, snap.maxReturnRows,
                snap.maxAffectedRows, snap.jsonExample, snap.datasourceId, snap.params, snap.responseConfig(),
                snap.mode, snap.workflow, snap.responseMapping,
                snap.pathMode, snap.successHttpStatus, snap.transport));
    }

    static String of(Parts parts) {
        return digest(parts) + "\n" + parts.response() + workflow(parts.mode(), parts.workflow(), parts.responseMapping())
                + EndpointRoutePolicy.routeStamp(parts.pathMode(), parts.successHttpStatus(), parts.transport());
    }

    private static String digest(Parts parts) {
        String blob = String.join("\n", parts.method(), parts.path(), parts.sql(), String.valueOf(parts.timeoutSec()),
                String.valueOf(parts.maxReturnRows()), String.valueOf(parts.maxAffectedRows()), parts.jsonExample(),
                String.valueOf(parts.datasourceId()), String.valueOf(parts.params()));
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return Base64.getEncoder().encodeToString(digest.digest(blob.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String workflow(String mode, JsonNode workflow, JsonNode mapping) {
        return "script".equals(mode) ? "" : "\n" + mode + "\n" + canonical(workflow) + "\n" + canonical(mapping);
    }

    /** PostgreSQL JSONB reorders object keys; configuration identity must not depend on that order. */
    private static JsonNode canonical(JsonNode value) {
        if (value == null) return JSON.nullNode();
        if (value.isObject()) {
            ObjectNode result = JSON.createObjectNode();
            value.properties().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> result.set(entry.getKey(), canonical(entry.getValue())));
            return result;
        }
        if (value.isArray()) {
            ArrayNode result = JSON.createArrayNode();
            for (JsonNode item : value) result.add(canonical(item));
            return result;
        }
        return value;
    }
}
