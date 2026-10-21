package com.lingye.server.contract;

import com.lingye.server.http.EndpointTransport;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 目录（JSON 根节点 / PostgreSQL 目录行）中应用、数据源与发布快照的读写映射，以及已存字段的容错读取规则。
 * 未识别字段经 extensions 原样保留；读取缺失或非法值时按约定默认值处理，不抛错。
 */
final class CatalogCodec {
    private static final TypeReference<LinkedHashMap<String, Object>> OBJECT_MAP = new TypeReference<>() {};
    /** 与前端 Number.MAX_SAFE_INTEGER 一致的版本号与行版本上限。 */
    static final long MAX_SAFE_REVISION = 9007199254740991L;

    private CatalogCodec() {}

    static Platform.App readApp(JsonNode node) {
        Platform.App app = new Platform.App(node.path("id").asString(), node.path("name").asString(), node.path("code").asString(),
                node.path("createdAt").asString(), node.path("updatedAt").asString());
        app.rowVersion = Platform.storedRowVersion(node, 1);
        return app;
    }

    static void writeApp(ArrayNode target, Platform.App app) {
        target.addObject().put("id", app.id).put("name", app.name).put("code", app.code).put("createdAt", app.createdAt)
                .put("updatedAt", app.updatedAt).put("rowVersion", app.rowVersion);
    }

    static void writeSource(ArrayNode target, Platform.Source source) {
        ObjectNode node = target.addObject();
        node.put("id", source.id).put("name", source.name).put("dbType", source.dbType).put("host", source.host).put("port", source.port)
                .put("database", source.database).put("schema", source.schema).put("username", source.username).put("options", source.options)
                .put("passwordCipher", source.passwordCipher).put("status", source.status).put("forceStale", source.forceStale);
        if (source.connectedAt == null) node.putNull("connectedAt"); else node.put("connectedAt", source.connectedAt);
        if (source.invalidatedAt == null) node.putNull("invalidatedAt"); else node.put("invalidatedAt", source.invalidatedAt.toString());
        node.put("configVersion", source.configVersion);
        node.put("rowVersion", source.rowVersion);
        node.put("createdAt", source.createdAt).put("updatedAt", source.updatedAt);
    }

    static Platform.PublishedSnapshot readSnapshot(JsonNode node) {
        List<Platform.Param> params = Platform.params(node.path("params"), false);
        Platform.PublishedSnapshot snapshot = new Platform.PublishedSnapshot(
                node.path("revisionId").asString(null),
                node.path("stamp").asString(null),
                node.path("method").asString("POST"),
                node.path("path").asString("/"),
                node.path("contentType").asString("application/json"),
                node.path("datasourceId").isNull() ? null : node.path("datasourceId").asString(null),
                node.path("sql").asString(""),
                List.copyOf(params),
                node.path("timeoutSec").asInt(5),
                node.path("maxReturnRows").asInt(1000),
                node.path("maxAffectedRows").asInt(1),
                storedShape(node),
                node.path("responseTemplate").asString(""),
                storedResult(node, "successCode", "0000"),
                storedResult(node, "successMessage", "成功"),
                storedResult(node, "failureCode", "9999"),
                storedResult(node, "failureMessage", "失败"),
                node.path("jsonExample").asString(""),
                node.path("responseEncoding").asString("legacy")
        );
        snapshot.responseScript = node.path("responseScript").asString("");
        snapshot.mode = node.path("mode").asString("script"); snapshot.workflow = node.get("workflow");
        snapshot.responseMapping = node.get("responseMapping"); snapshot.frozenWorkflow = node.get("frozenWorkflow");
        snapshot.pathMode = storedMode(node);
        snapshot.successHttpStatus = storedStatus(node);
        snapshot.transport = EndpointTransport.stored(node);
        snapshot.revisionNumber = validRevisionNumber(node.get("revisionNumber"));
        snapshot.extensions = ((ObjectNode) node).deepCopy();
        if (node.path("frozenSource").isObject()) snapshot.frozenSource = ((ObjectNode) node.path("frozenSource")).deepCopy();
        return snapshot;
    }

    static Map<String, Object> writeSnapshot(Platform.PublishedSnapshot snap, ObjectMapper mapper) {
        Map<String, Object> row = snap.extensions == null ? new LinkedHashMap<>() : mapper.convertValue(snap.extensions, OBJECT_MAP);
        if (snap.frozenSource != null) row.put("frozenSource", snap.frozenSource);
        row.put("revisionId", snap.revisionId);
        if (snap.revisionNumber != null) row.put("revisionNumber", snap.revisionNumber);
        row.put("mode", snap.mode); row.put("workflow", snap.workflow); row.put("responseMapping", snap.responseMapping); row.put("frozenWorkflow", snap.frozenWorkflow);
        row.put("stamp", snap.stamp);
        row.put("method", snap.method);
        row.put("path", snap.path);
        row.put("pathMode", snap.pathMode == null || snap.pathMode.isBlank() ? EndpointRoutePolicy.PREFIXED : snap.pathMode);
        row.put("successHttpStatus", snap.successHttpStatus == 0 ? 200 : snap.successHttpStatus);
        row.put("transport", EndpointTransport.stored(snap.transport));
        row.put("contentType", snap.contentType);
        row.put("datasourceId", snap.datasourceId);
        row.put("sql", snap.sql);
        row.put("params", snap.params);
        row.put("timeoutSec", snap.timeoutSec);
        row.put("maxReturnRows", snap.maxReturnRows);
        row.put("maxAffectedRows", snap.maxAffectedRows);
        row.put("responseScript", snap.responseScript);
        row.put("responseEncoding", snap.responseEncoding);
        row.put("responseShape", snap.responseShape);
        row.put("responseTemplate", snap.responseTemplate);
        row.put("successCode", snap.successCode);
        row.put("successMessage", snap.successMessage);
        row.put("failureCode", snap.failureCode);
        row.put("failureMessage", snap.failureMessage);
        row.put("jsonExample", snap.jsonExample);
        return row;
    }

    /** schemaVersion &lt; 2 的旧目录：当时线上结果码覆盖快照，读取时一次性冻结为当时的实际行为；历史不动。 */
    static Platform.PublishedSnapshot freezeLegacyResultCodes(Platform.Endpoint endpoint, Platform.PublishedSnapshot snap) {
        Platform.PublishedSnapshot frozen = new Platform.PublishedSnapshot(snap.revisionId, snap.stamp, snap.method, snap.path, snap.contentType,
                snap.datasourceId, snap.sql, snap.params, snap.timeoutSec, snap.maxReturnRows, snap.maxAffectedRows,
                snap.responseShape, snap.responseTemplate, endpoint.successCode, endpoint.successMessage,
                endpoint.failureCode, endpoint.failureMessage, snap.jsonExample, snap.responseEncoding);
        frozen.responseScript = snap.responseScript;
        frozen.revisionNumber = snap.revisionNumber;
        frozen.mode = snap.mode;
        frozen.workflow = snap.workflow;
        frozen.responseMapping = snap.responseMapping;
        frozen.frozenWorkflow = snap.frozenWorkflow;
        frozen.frozenSource = snap.frozenSource;
        frozen.extensions = snap.extensions;
        frozen.pathMode = snap.pathMode;
        frozen.successHttpStatus = snap.successHttpStatus;
        frozen.transport = snap.transport;
        return frozen;
    }

    static Map<String, Object> extensionsRow(ObjectNode extensions, ObjectMapper mapper) {
        return extensions == null ? new LinkedHashMap<>() : mapper.convertValue(extensions, OBJECT_MAP);
    }

    static Long validRevisionNumber(Long value) {
        if (value == null || value < 1 || value > MAX_SAFE_REVISION) return null;
        return value;
    }

    static Long validRevisionNumber(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull() || !node.isIntegralNumber()) return null;
        return validRevisionNumber(node.asLong());
    }

    static String storedShape(JsonNode node) {
        if (!node.has("responseShape") || node.path("responseShape").isNull() || !node.path("responseShape").isString()) return "rows";
        String shape = node.path("responseShape").asString("").trim();
        if (shape.equals("rows") || shape.equals("array") || shape.equals("object")) return shape;
        return "rows";
    }

    static String storedResult(JsonNode node, String field, String fallback) {
        JsonNode value = node.path(field);
        if (!value.isString() || value.asString().isBlank()) return fallback;
        return value.asString().trim();
    }

    static String storedMode(JsonNode node) {
        if (node == null || !node.has("pathMode") || node.path("pathMode").isNull()) return EndpointRoutePolicy.PREFIXED;
        return EndpointRoutePolicy.requireMode(node.get("pathMode"));
    }

    static int storedStatus(JsonNode node) {
        if (node == null || !node.has("successHttpStatus") || node.path("successHttpStatus").isNull()) return 200;
        return EndpointRoutePolicy.requireStatus(node.get("successHttpStatus"));
    }
}
