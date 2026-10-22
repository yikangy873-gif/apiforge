package com.lingye.server.contract;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 目录状态与目录根节点之间的读写：加载（含旧目录兼容与版本补号）、接口节点读写、发布快照生成（冻结数据源）、
 * 保存时的根节点组装与需要保留的连接池。事务、加锁与落盘由所属 Platform 实例负责。
 */
final class CatalogStore {
    private final PlatformServices services;
    private final CatalogState state;
    private final EndpointViews views;
    /** 数据源快照取自所属实例（保持其加锁语义）。 */
    private final Function<String, Source> sourceSnapshot;

    CatalogStore(PlatformServices services, CatalogState state, EndpointViews views, Function<String, Source> sourceSnapshot) {
        this.services = services;
        this.state = state;
        this.views = views;
        this.sourceSnapshot = sourceSnapshot;
    }

    void loadRoot(ObjectNode root) {
        state.extras = root.deepCopy();
        state.clear();
        for (JsonNode node : root.path("apps")) {
            state.apps.add(CatalogCodec.readApp(node));
        }
        for (JsonNode node : root.path("sources")) {
            Source source = DatasourceRules.fromNode(node);
            state.sources.add(source);
        }
        for (JsonNode node : root.path("endpoints")) {
            Endpoint endpoint = endpointNode(node);
            if (root.path("schemaVersion").asInt(1) < 2 && endpoint.published && endpoint.publishedSnapshot != null) {
                // Legacy live codes overrode the old snapshot. Freeze that effective behavior once; history is untouched.
                endpoint.publishedSnapshot = CatalogCodec.freezeLegacyResultCodes(endpoint, endpoint.publishedSnapshot);
            }
            RevisionHistory.assignNumbers(endpoint);
            state.endpoints.add(endpoint);
        }
    }

    Endpoint endpointNode(JsonNode node) {
        List<Param> params = Platform.params(node.path("params"), false);
        List<String> fields = new ArrayList<>();
        for (JsonNode item : node.path("outputFields")) fields.add(item.asString());
        Endpoint endpoint = new Endpoint(node.path("id").asString(), node.path("appId").asString(), node.path("name").asString(), node.path("path").asString(), node.path("method").asString(), node.path("contentType").asString(), node.path("datasourceId").isNull() ? null : node.path("datasourceId").asString(), node.path("jsonExample").asString(""), params, node.path("sql").asString(""), node.path("timeoutSec").asInt(), node.path("maxReturnRows").asInt(), node.path("maxAffectedRows").asInt(), node.path("createdAt").asString());
        endpoint.testInput = EndpointFields.testInput(node.get("testInput"));
        endpoint.selectedTables = EndpointFields.selectedTables(node.get("selectedTables"));
        endpoint.agentContext = EndpointFields.agentContext(node.get("agentContext"), endpoint.datasourceId);
        endpoint.mode=node.path("mode").asString("script"); endpoint.workflow=node.get("workflow"); endpoint.responseMapping=node.get("responseMapping"); endpoint.frozenWorkflow=node.get("frozenWorkflow");
        endpoint.extensions = node.isObject() ? ((ObjectNode)node).deepCopy() : null;
        endpoint.updatedAt = node.path("updatedAt").asString();
        endpoint.testedSourceVersion = node.path("testedSourceVersion").isNumber() ? node.path("testedSourceVersion").asLong() : null;
        endpoint.testStatus = node.path("testStatus").asString("untested");
        endpoint.testedStamp = node.path("testedStamp").isNull() || node.path("testedStamp").asString().isBlank() ? null : node.path("testedStamp").asString();
        endpoint.testedAt = node.path("testedAt").isNull() || node.path("testedAt").asString().isBlank() ? null : node.path("testedAt").asString();
        endpoint.testedRevisionId = node.path("testedRevisionId").isNull() || node.path("testedRevisionId").asString().isBlank() ? null : node.path("testedRevisionId").asString();
        endpoint.testedRevisionNumber = CatalogCodec.validRevisionNumber(node.get("testedRevisionNumber"));
        endpoint.revisionId = node.path("revisionId").isNull() || node.path("revisionId").asString().isBlank() ? Platform.id() : node.path("revisionId").asString();
        endpoint.revisionNumber = CatalogCodec.validRevisionNumber(node.get("revisionNumber"));
        endpoint.revisionSeq = node.path("revisionSeq").isIntegralNumber() ? Math.max(0L, node.path("revisionSeq").asLong()) : 0L;
        endpoint.outputFields = fields;
        endpoint.lastTest = node.path("lastTest").isNull() ? null : node.path("lastTest").asString();
        endpoint.published = node.path("published").asBoolean(false);
        JsonNode publishedAt = node.path("publishedAt");
        endpoint.publishedAt = publishedAt.isMissingNode() || publishedAt.isNull() || publishedAt.asString().isBlank() ? null : publishedAt.asString();
        JsonNode publishedStamp = node.path("publishedStamp");
        endpoint.publishedStamp = publishedStamp.isMissingNode() || publishedStamp.isNull() || publishedStamp.asString().isBlank() ? null : publishedStamp.asString();
        endpoint.publishedRevisionId = node.path("publishedRevisionId").isNull() || node.path("publishedRevisionId").asString().isBlank() ? null : node.path("publishedRevisionId").asString();
        endpoint.publishedRevisionNumber = CatalogCodec.validRevisionNumber(node.get("publishedRevisionNumber"));
        endpoint.responseScript = node.path("responseScript").asString("");
        endpoint.responseEncoding = node.path("responseEncoding").asString("legacy");
        endpoint.responseShape = CatalogCodec.storedShape(node);
        JsonNode template = node.path("responseTemplate");
        endpoint.responseTemplate = template.isString() ? template.asString() : "";
        endpoint.successCode = CatalogCodec.storedResult(node, "successCode", "0000");
        endpoint.successMessage = CatalogCodec.storedResult(node, "successMessage", "成功");
        endpoint.failureCode = CatalogCodec.storedResult(node, "failureCode", "9999");
        endpoint.failureMessage = CatalogCodec.storedResult(node, "failureMessage", "失败");
        endpoint.pathMode = CatalogCodec.storedMode(node);
        endpoint.successHttpStatus = CatalogCodec.storedStatus(node);
        endpoint.transport = com.lingye.server.http.EndpointTransport.stored(node);
        if (node.path("publishedSnapshot").isObject()) {
            endpoint.publishedSnapshot = CatalogCodec.readSnapshot(node.path("publishedSnapshot"));
        } else if (endpoint.published && endpoint.publishedStamp != null) {
            // 旧目录无 snapshot：用当前字段重建，保证演示已发布接口仍可调
            endpoint.publishedSnapshot = snapshotOf(endpoint, endpoint.publishedStamp);
        }
        endpoint.rowVersion = RowVersions.stored(node, 1);
        endpoint.revisionHistory = new ArrayList<>();
        if (node.path("revisionHistory").isArray()) {
            for (JsonNode item : node.path("revisionHistory")) {
                if (item.isObject()) endpoint.revisionHistory.add(CatalogCodec.readSnapshot(item));
            }
        } else if (endpoint.publishedSnapshot != null && endpoint.publishedSnapshot.revisionId != null) {
            // 旧目录无历史：用已发布快照作为可回退起点
            endpoint.revisionHistory.add(endpoint.publishedSnapshot);
        }
        return endpoint;
    }

    PublishedSnapshot snapshotOf(Endpoint endpoint) { return snapshotOf(endpoint, ConfigFingerprint.of(endpoint)); }

    PublishedSnapshot snapshotOf(Endpoint endpoint, String stamp) {
        PublishedSnapshot snapshot = new PublishedSnapshot(
                endpoint.revisionId,
                stamp,
                endpoint.method,
                endpoint.path,
                endpoint.contentType,
                endpoint.datasourceId,
                endpoint.sql,
                List.copyOf(endpoint.params),
                endpoint.timeoutSec,
                endpoint.maxReturnRows,
                endpoint.maxAffectedRows,
                endpoint.responseShape,
                endpoint.responseTemplate == null ? "" : endpoint.responseTemplate,
                endpoint.successCode,
                endpoint.successMessage,
                endpoint.failureCode,
                endpoint.failureMessage,
                endpoint.jsonExample == null ? "" : endpoint.jsonExample,
                endpoint.responseEncoding
        );
        snapshot.responseScript=endpoint.responseScript;
        snapshot.mode=endpoint.mode; snapshot.workflow=endpoint.workflow; snapshot.responseMapping=endpoint.responseMapping; snapshot.frozenWorkflow=endpoint.frozenWorkflow;
        snapshot.pathMode = endpoint.pathMode == null || endpoint.pathMode.isBlank() ? EndpointRoutePolicy.PREFIXED : endpoint.pathMode;
        snapshot.successHttpStatus = endpoint.successHttpStatus == 0 ? 200 : endpoint.successHttpStatus;
        snapshot.transport = com.lingye.server.http.EndpointTransport.stored(endpoint.transport);
        snapshot.revisionNumber = endpoint.revisionNumber;
        if (endpoint.datasourceId != null && !Platform.pureScript(endpoint.mode, endpoint.sql, endpoint.responseScript)) snapshot.frozenSource = services.mapper.valueToTree(sourceSnapshot.apply(endpoint.datasourceId));
        return snapshot;
    }

    Map<String, Object> endpointRecord(Endpoint endpoint) {
        Map<String, Object> row = CatalogCodec.extensionsRow(endpoint.extensions, services.mapper);
        row.putAll(views.endpointView(endpoint));
        row.remove("testCurrent");
        row.remove("publishBlock");
        row.remove("publishedContract");
        row.put("lastTest", endpoint.lastTest);
        row.put("publishedStamp", endpoint.publishedStamp);
        row.put("publishedRevisionId", endpoint.publishedRevisionId);
        row.put("revisionId", endpoint.revisionId);
        row.put("revisionNumber", endpoint.revisionNumber);
        row.put("revisionSeq", endpoint.revisionSeq);
        row.put("testedAt", endpoint.testedAt);
        row.put("testedRevisionId", endpoint.testedRevisionId);
        row.put("testedRevisionNumber", endpoint.testedRevisionNumber);
        row.put("publishedRevisionNumber", endpoint.publishedRevisionNumber);
        row.put("frozenWorkflow",endpoint.frozenWorkflow);
        row.put("testedSourceVersion", endpoint.testedSourceVersion);
        row.put("rowVersion", endpoint.rowVersion);
        if (endpoint.publishedSnapshot != null) row.put("publishedSnapshot", CatalogCodec.writeSnapshot(endpoint.publishedSnapshot, services.mapper));
        else row.remove("publishedSnapshot");
        row.remove("revisionHistory");
        if (endpoint.revisionHistory != null && !endpoint.revisionHistory.isEmpty()) {
            List<Map<String, Object>> hist = new ArrayList<>();
            for (PublishedSnapshot snap : endpoint.revisionHistory) hist.add(CatalogCodec.writeSnapshot(snap, services.mapper));
            row.put("revisionHistory", hist);
        }
        return row;
    }

    /** 需要保留的连接池：现有数据源配置版本与已发布快照冻结的配置版本（含测试池）。 */
    Set<String> livePoolKeys() {
        Set<String> keys = new java.util.HashSet<>();
        for (Source source : state.sources) keys.add(source.id + "@" + source.configVersion);
        for (Endpoint endpoint : state.endpoints) if (endpoint.published && endpoint.publishedSnapshot != null && endpoint.publishedSnapshot.frozenSource != null) {
            JsonNode frozen = endpoint.publishedSnapshot.frozenSource;
            keys.add(frozen.path("id").asString() + "@" + frozen.path("configVersion").asLong(1));
        }
        for (String key : List.copyOf(keys)) keys.add(key + "#test");
        return keys;
    }

    /** 目录根节点：保留未单独建模的附加内容，写入应用、数据源与接口（schemaVersion 2）。 */
    ObjectNode composeRoot() {
        ObjectNode root = state.extras == null ? services.mapper.createObjectNode() : state.extras.deepCopy();
        root.put("schemaVersion", 2);
        ArrayNode appNodes = root.putArray("apps");
        for (App app : state.apps) CatalogCodec.writeApp(appNodes, app);
        ArrayNode sourceNodes = root.putArray("sources");
        for (Source source : state.sources) CatalogCodec.writeSource(sourceNodes, source);
        ArrayNode endpointNodes = root.putArray("endpoints");
        for (Endpoint endpoint : state.endpoints) endpointNodes.add(services.mapper.valueToTree(endpointRecord(endpoint)));
        return root;
    }
}
