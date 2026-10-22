package com.lingye.server.contract;

import com.lingye.server.cache.PublishedRouteCache;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * 返回给工作台的视图：应用、数据源与引用、接口摘要与详情、发布契约、调用地址、缓存元数据，
 * 以及“测试证明是否仍有效”的判定。只读，依赖共享依赖与所属实例的目录状态。
 */
final class EndpointViews {
    private final PlatformServices services;
    private final CatalogState state;

    EndpointViews(PlatformServices services, CatalogState state) {
        this.services = services;
        this.state = state;
    }

    void putRoute(Map<String, Object> view, Endpoint endpoint) {
        String mode = endpoint.pathMode == null || endpoint.pathMode.isBlank() ? EndpointRoutePolicy.PREFIXED : endpoint.pathMode;
        int status = endpoint.successHttpStatus == 0 ? 200 : endpoint.successHttpStatus;
        view.put("pathMode", mode);
        view.put("successHttpStatus", status);
        view.put("transport", com.lingye.server.http.EndpointTransport.stored(endpoint.transport));
        view.put("requestPath", EndpointRoutePolicy.requestPath(state.requireApp(endpoint.appId).code, mode, endpoint.path));
    }

    String buildCallUrl(Endpoint endpoint) {
        return callAddresses(endpoint).get(0);
    }

    List<String> callAddresses(Endpoint endpoint) {
        PublishedSnapshot snap = endpoint.publishedSnapshot;
        boolean live = snap != null;
        String requestPath = EndpointRoutePolicy.requestPath(state.requireApp(endpoint.appId).code, live ? snap.pathMode : endpoint.pathMode, live ? snap.path : endpoint.path);
        return services.addresses.addresses(live ? snap.method : endpoint.method, requestPath, live ? snap.transport : endpoint.transport);
    }

    String publishedRoutePath(Endpoint endpoint) {
        if (endpoint == null || !endpoint.published || endpoint.publishedSnapshot == null) return null;
        App app = state.requireApp(endpoint.appId);
        PublishedSnapshot snapshot = endpoint.publishedSnapshot;
        return EndpointRoutePolicy.requestPath(app.code, snapshot.pathMode, snapshot.path);
    }

    Map<String, Object> appView(App app) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("rowVersion", app.rowVersion);
        view.put("id", app.id); view.put("name", app.name); view.put("code", app.code); view.put("endpointCount", state.endpoints.stream().filter(endpoint -> endpoint.appId.equals(app.id)).count()); view.put("createdAt", app.createdAt); view.put("updatedAt", app.updatedAt);
        return view;
    }

    Map<String, Object> sourceView(Source source) { return DatasourceRules.view(source, referenceViews(source)); }

    List<Map<String, Object>> referenceViews(Source source) {
        List<Map<String, Object>> refs = new ArrayList<>();
        for (Endpoint endpoint : state.endpoints) {
            App app = state.requireApp(endpoint.appId);
            if(source.id.equals(endpoint.datasourceId))refs.add(Map.of("appId",app.id,"appName",app.name,"endpointId",endpoint.id,"endpointName",endpoint.name,"path",endpoint.path,"mode",endpoint.mode,"kind","draft"));
            List<PublishedSnapshot> snapshots=new ArrayList<>(endpoint.revisionHistory);
            if(endpoint.publishedSnapshot!=null)snapshots.add(endpoint.publishedSnapshot);
            for(PublishedSnapshot revision:snapshots)if("workflow".equals(revision.mode)&&source.id.equals(revision.datasourceId))
                refs.add(Map.of("appId",app.id,"appName",app.name,"endpointId",endpoint.id,"endpointName",endpoint.name,"path",revision.path,"mode","workflow","kind","revision","revisionId",revision.revisionId));
        }
        for(JsonNode asset:state.sqlAssets())for(JsonNode revision:asset.path("revisions"))if(source.id.equals(revision.path("datasourceId").asString())) {
            String appId=asset.path("appId").asString();App app=state.requireApp(appId);
            refs.add(Map.of("appId",appId,"appName",app.name,"sqlAssetId",asset.path("id").asString(),"sqlAssetCode",asset.path("code").asString(),"sqlRevision",revision.path("revision").asInt(),"endpointName",asset.path("name").asString(),"path","","kind","sqlAsset"));
        }
        return refs;
    }

    boolean hasCurrentTest(Endpoint endpoint) {
        return "passed".equals(endpoint.testStatus) && endpoint.testedRevisionId != null
                && endpoint.testedRevisionId.equals(endpoint.revisionId) && endpoint.testedSourceVersion != null
                && (Platform.pureScript(endpoint.mode, endpoint.sql, endpoint.responseScript) || state.sources.stream().anyMatch(source -> source.id.equals(endpoint.datasourceId)
                    && "connected".equals(source.status) && source.configVersion == endpoint.testedSourceVersion))
                && (!Platform.usesHttp(endpoint.responseConfig()) || currentHttpProof(endpoint));
    }

    /**
     * 发布前置条件的唯一判定：null 表示已保存修订可以发布，否则给出被拦原因（code + message）。
     * 发布接口与工作台视图共用；前端只展示这里的结论，不自行推算。
     */
    Map<String, Object> publishBlock(Endpoint endpoint) {
        if (!"passed".equals(endpoint.testStatus)) return switch (String.valueOf(endpoint.testStatus)) {
            case "failed" -> block("TEST_FAILED", "整份脚本没有测试通过，不能发布。");
            case "unknown" -> block("TEST_UNKNOWN", "上次测试结果未知，不能发布。");
            default -> block("TEST_REQUIRED", "整份脚本还没测过，不能发布。");
        };
        if (endpoint.testedRevisionId == null || !endpoint.testedRevisionId.equals(endpoint.revisionId))
            return block("TEST_REVISION_MISMATCH", "测试结果不属于当前修订，不能发布。");
        if (!hasCurrentTest(endpoint)) return block("TEST_DATASOURCE_CHANGED", "数据源配置已变化，请重新测试后发布。");
        return null;
    }

    private static Map<String, Object> block(String code, String message) {
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("code", code);
        block.put("message", message);
        return block;
    }

    boolean currentHttpProof(Endpoint endpoint) {
        if (endpoint.lastTest == null) return false;
        try { return services.groovyRuntimeId.equals(services.mapper.readTree(endpoint.lastTest).path("httpRuntimeId").asString()); }
        catch (RuntimeException error) { return false; }
    }

    Map<String, Object> endpointSummary(Endpoint endpoint) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", endpoint.id); view.put("appId", endpoint.appId); view.put("name", endpoint.name);
        view.put("path", endpoint.path); view.put("method", endpoint.method); view.put("datasourceId", endpoint.datasourceId);
        putRoute(view, endpoint);
        String datasourceName = "";
        if (endpoint.datasourceId != null) {
            datasourceName = state.sources.stream().filter(source -> source.id.equals(endpoint.datasourceId)).map(source -> source.name).findFirst().orElse("");
        }
        view.put("datasourceName", datasourceName);
        view.put("testStatus", endpoint.testStatus);
        view.put("testCurrent", hasCurrentTest(endpoint));
        view.put("publishBlock", publishBlock(endpoint));
        view.put("published", endpoint.published);
        view.put("publishedAt", endpoint.publishedAt);
        PublishedRouteCache.CacheMetadata cacheMetadata = cacheMetadata(endpoint);
        view.put("cacheRefreshedAt", cacheMetadata == null ? null : cacheMetadata.loadedAt());
        view.put("cacheRevisionNumber", cacheMetadata == null ? null : cacheMetadata.revisionNumber());
        view.put("responseScript", endpoint.responseScript);
        view.put("responseEncoding", endpoint.responseEncoding);
        view.put("responseShape", endpoint.responseShape == null || endpoint.responseShape.isBlank() ? "rows" : endpoint.responseShape);
        view.put("hasTemplate", endpoint.responseTemplate != null && !endpoint.responseTemplate.isBlank());
        view.put("rowVersion", endpoint.rowVersion);
        view.put("revisionId", endpoint.revisionId);
        view.put("revisionNumber", endpoint.revisionNumber);
        view.put("testedRevisionId", endpoint.testedRevisionId);
        view.put("testedRevisionNumber", endpoint.testedRevisionNumber);
        view.put("publishedRevisionId", endpoint.publishedRevisionId);
        view.put("publishedRevisionNumber", endpoint.publishedRevisionNumber);
        return view;
    }

    Map<String, Object> endpointView(Endpoint endpoint) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", endpoint.id); view.put("appId", endpoint.appId); view.put("name", endpoint.name);
        view.put("path", endpoint.path); view.put("method", endpoint.method); view.put("contentType", endpoint.contentType);
        putRoute(view, endpoint);
        view.put("datasourceId", endpoint.datasourceId); view.put("jsonExample", endpoint.jsonExample);
        view.put("testInput", endpoint.testInput == null ? null : endpoint.testInput.deepCopy());
        view.put("selectedTables", endpoint.selectedTables.deepCopy());
        view.put("agentContext", endpoint.agentContext == null ? null : endpoint.agentContext.deepCopy());
        view.put("mode",endpoint.mode); view.put("workflow",endpoint.workflow); view.put("responseMapping",endpoint.responseMapping);
        view.put("params", endpoint.params);
        view.put("sql", endpoint.sql); view.put("timeoutSec", endpoint.timeoutSec); view.put("maxReturnRows", endpoint.maxReturnRows); view.put("maxAffectedRows", endpoint.maxAffectedRows);
        view.put("responseScript", endpoint.responseScript);
        view.put("responseEncoding", endpoint.responseEncoding);
        view.put("responseShape", endpoint.responseShape == null || endpoint.responseShape.isBlank() ? "rows" : endpoint.responseShape);
        view.put("responseTemplate", endpoint.responseTemplate == null ? "" : endpoint.responseTemplate);
        view.put("successCode", Platform.shown(endpoint.successCode, "0000"));
        view.put("successMessage", Platform.shown(endpoint.successMessage, "成功"));
        view.put("failureCode", Platform.shown(endpoint.failureCode, "9999"));
        view.put("failureMessage", Platform.shown(endpoint.failureMessage, "失败"));
        view.put("testStatus", endpoint.testStatus);
        view.put("testCurrent", hasCurrentTest(endpoint));
        view.put("publishBlock", publishBlock(endpoint));
        view.put("testedStamp", endpoint.testedStamp);
        view.put("testedAt", endpoint.testedAt);
        view.put("testedRevisionId", endpoint.testedRevisionId);
        view.put("testedRevisionNumber", endpoint.testedRevisionNumber);
        view.put("revisionId", endpoint.revisionId);
        view.put("revisionNumber", endpoint.revisionNumber);
        view.put("outputFields", endpoint.outputFields);
        view.put("published", endpoint.published);
        view.put("publishedAt", endpoint.publishedAt);
        PublishedRouteCache.CacheMetadata cacheMetadata = cacheMetadata(endpoint);
        view.put("cacheRefreshedAt", cacheMetadata == null ? null : cacheMetadata.loadedAt());
        view.put("cacheRevisionNumber", cacheMetadata == null ? null : cacheMetadata.revisionNumber());
        view.put("publishedRevisionId", endpoint.publishedRevisionId);
        view.put("publishedRevisionNumber", endpoint.publishedRevisionNumber);
        view.put("publishedContract", publishedContract(endpoint));
        view.put("draftDiffersFromPublished", endpoint.published && endpoint.publishedStamp != null && !publishedConfigMatches(endpoint));
        view.put("callUrl", endpoint.published ? buildCallUrl(endpoint) : null);
        view.put("callUrls", endpoint.published ? callAddresses(endpoint) : null);
        view.put("rowVersion", endpoint.rowVersion);
        view.put("lastTest", endpoint.lastTest == null ? null : services.mapper.readTree(endpoint.lastTest));
        view.put("createdAt", endpoint.createdAt); view.put("updatedAt", endpoint.updatedAt);
        return view;
    }

    PublishedRouteCache.CacheMetadata cacheMetadata(Endpoint endpoint) {
        if (!endpoint.published || !services.routeCache.enabled()) return null;
        return services.routeCache.metadata(publishedRoutePath(endpoint), endpoint.id).orElse(null);
    }

    /** Public request/response configuration of the active immutable revision, without execution details. */
    Map<String, Object> publishedContract(Endpoint endpoint) {
        PublishedSnapshot snapshot = endpoint.publishedSnapshot;
        if (!endpoint.published || snapshot == null) return null;
        Map<String, Object> contract = new LinkedHashMap<>();
        contract.put("revisionId", snapshot.revisionId);
        contract.put("revisionNumber", snapshot.revisionNumber);
        if("workflow".equals(snapshot.mode)) {contract.put("mode",snapshot.mode); contract.put("workflow",snapshot.workflow); contract.put("responseMapping",snapshot.responseMapping);}
        contract.put("method", snapshot.method);
        contract.put("path", snapshot.path);
        contract.put("pathMode", snapshot.pathMode == null || snapshot.pathMode.isBlank() ? EndpointRoutePolicy.PREFIXED : snapshot.pathMode);
        contract.put("successHttpStatus", snapshot.successHttpStatus == 0 ? 200 : snapshot.successHttpStatus);
        contract.put("transport", com.lingye.server.http.EndpointTransport.stored(snapshot.transport));
        contract.put("requestPath", EndpointRoutePolicy.requestPath(state.requireApp(endpoint.appId).code, snapshot.pathMode, snapshot.path));
        contract.put("contentType", snapshot.contentType);
        contract.put("jsonExample", snapshot.jsonExample);
        contract.put("params", services.mapper.valueToTree(snapshot.params));
        contract.put("responseScript", snapshot.responseScript);
        contract.put("responseEncoding", snapshot.responseEncoding);
        contract.put("responseShape", snapshot.responseShape);
        contract.put("responseTemplate", snapshot.responseTemplate);
        contract.put("successCode", snapshot.successCode);
        contract.put("successMessage", snapshot.successMessage);
        contract.put("failureCode", snapshot.failureCode);
        contract.put("failureMessage", snapshot.failureMessage);
        return contract;
    }

    static boolean publishedConfigMatches(Endpoint endpoint) {
        PublishedSnapshot snap = endpoint.publishedSnapshot;
        return snap != null && ConfigFingerprint.of(endpoint).equals(ConfigFingerprint.of(snap));
    }
}
