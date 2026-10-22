package com.lingye.server.contract;

import static com.lingye.server.contract.EndpointFields.text;
import com.lingye.server.RuleException;
import com.lingye.server.sql.ParameterPolicy;
import com.lingye.server.sql.ScriptPolicy;
import com.lingye.server.sqlasset.SqlAssetLibrary;
import com.lingye.server.workflow.WorkflowEngine;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 应用与接口管理：应用的增删改查（含编码唯一与路由唯一检查），接口草稿的新建/修改/删除
 * （名称唯一、配置变化时生成新修订并清空测试证明），以及请求体到接口草稿的解析（endpointFrom）。
 * 目录会话能力（保存、审计、缓存变更登记）与加锁由所属 Platform 实例提供；
 * 原先加锁的入口在 Platform 中仍以同步方法包装，锁语义不变。
 */
final class EndpointAdmin {
    private final Platform platform;
    private final PlatformServices services;
    private final CatalogState state;
    private final EndpointViews views;
    private final CatalogStore store;

    EndpointAdmin(Platform platform) {
        this.platform = platform;
        this.services = platform.services;
        this.state = platform.state;
        this.views = platform.views;
        this.store = platform.store;
    }

    List<Map<String, Object>> listApps() { return state.apps.stream().map(views::appView).toList(); }

    Map<String, Object> getApp(String id) { return views.appView(platform.requireApp(id)); }

    Map<String, Object> createApp(JsonNode body) {
        String name = Platform.requiredName(body, "应用名称");
        String code = requiredCode(body, null);
        App app = new App(Platform.id(), name, code, Platform.now());
        state.apps.add(app);
        platform.note("app.create", name, "created");
        platform.save();
        return views.appView(app);
    }

    Map<String, Object> updateApp(String id, JsonNode body) {
        App app = platform.requireApp(id);
        List<String> oldPublishedPaths = state.endpoints.stream().filter(endpoint -> endpoint.appId.equals(id)).map(views::publishedRoutePath).filter(Objects::nonNull).toList();
        RowVersions.requireCurrent(body, app.rowVersion);
        long updatedVersion = RowVersions.next(app.rowVersion);
        String name = Platform.requiredName(body, "应用名称");
        String code = requiredCode(body, id);
        String oldName = app.name;
        String oldCode = app.code;
        String oldUpdated = app.updatedAt;
        long oldVersion = app.rowVersion;
        app.name = name;
        app.code = code;
        app.updatedAt = Platform.now();
        app.rowVersion = updatedVersion;
        try {
            platform.publishing.ensureRoutesUnique();
            platform.save();
        } catch (RuntimeException e) {
            app.name = oldName;
            app.code = oldCode;
            app.updatedAt = oldUpdated;
            app.rowVersion = oldVersion;
            throw e;
        }
        oldPublishedPaths.forEach(platform::markCacheInvalidate);
        state.endpoints.stream().filter(endpoint -> endpoint.appId.equals(id)).map(views::publishedRoutePath).filter(Objects::nonNull).forEach(platform::markCacheRefresh);
        platform.note("app.update", app.name, "updated");
        return views.appView(app);
    }

    void deleteApp(String id) {
        App app = platform.requireApp(id);
        long endpointCount = state.endpoints.stream().filter(endpoint -> endpoint.appId.equals(id)).count();
        if (endpointCount > 0) {
            throw RuleException.conflict("应用下仍有接口，请先删除所有接口后再删除应用",
                    Map.of("deleted", false, "endpointCount", endpointCount));
        }
        int appIndex = state.apps.indexOf(app);
        List<Endpoint> previousEndpoints = new ArrayList<>(state.endpoints);
        ObjectNode previousExtras = state.extras == null ? null : state.extras.deepCopy();
        state.endpoints.removeIf(endpoint -> endpoint.appId.equals(id));
        ArrayNode assets=platform.sqlAssets(); for(int i=assets.size()-1;i>=0;i--)if(assets.get(i).path("appId").asString().equals(id))assets.remove(i);
        state.apps.remove(app);
        try { platform.save(); }
        catch (RuntimeException error) {
            state.apps.add(appIndex, app);
            state.endpoints.clear();
            state.endpoints.addAll(previousEndpoints);
            state.extras = previousExtras;
            throw error;
        }
        platform.note("app.delete", app.name, "deleted");
    }

    List<Map<String, Object>> listEndpoints(String appId) {
        platform.requireApp(appId);
        return state.endpoints.stream().filter(endpoint -> endpoint.appId.equals(appId)).map(views::endpointSummary).toList();
    }

    Map<String, Object> getEndpoint(String appId, String id) { return views.endpointView(platform.requireEndpoint(appId, id)); }

    Map<String, Object> createEndpoint(String appId, JsonNode body) {
        platform.requireApp(appId);
        Endpoint endpoint = endpointFrom(appId, Platform.id(), body, null);
        requireUniqueName(endpoint);
        endpoint.revisionId = Platform.id();
        endpoint.revisionNumber = null;
        endpoint.revisionSeq = 0L;
        state.endpoints.add(endpoint);
        platform.save();
        platform.note("endpoint.create", endpoint.name, endpoint.testStatus);
        return views.endpointView(endpoint);
    }

    /** 同一应用下接口名称唯一（元库有同样的唯一约束）；提前给出字段级提示，而不是落到写库冲突。 */
    void requireUniqueName(Endpoint endpoint) {
        for (Endpoint other : state.endpoints) {
            if (other.appId.equals(endpoint.appId) && !other.id.equals(endpoint.id) && other.name.equals(endpoint.name))
                throw RuleException.bad("本应用已有同名接口「" + endpoint.name + "」，请换一个名称", "name");
        }
    }

    Map<String, Object> updateEndpoint(String appId, String id, JsonNode body) {
        Endpoint current = platform.requireEndpoint(appId, id);
        RowVersions.requireCurrent(body, current.rowVersion);
        long updatedVersion = RowVersions.next(current.rowVersion);
        Endpoint next = endpointFrom(appId, id, body, current);
        requireUniqueName(next);
        boolean changed = !Objects.equals(ConfigFingerprint.of(current), ConfigFingerprint.of(next));
        next.createdAt = current.createdAt;
        // 发布快照独立保存：改草稿不影响线上（修 S04）
        RevisionHistory.copyPublished(current, next);
        next.revisionHistory = RevisionHistory.copyHistory(current.revisionHistory);
        next.revisionSeq = current.revisionSeq;
        if (changed) {
            // 保存只换当前草稿。不可变快照只在发布成功时写入。
            next.revisionId = Platform.id();
            next.revisionNumber = null;
            next.testStatus = "untested";
            next.testedStamp = null;
            next.testedAt = null;
            next.testedRevisionId = null;
            next.testedRevisionNumber = null;
            next.outputFields = List.of();
            next.lastTest = null;
        } else {
            next.revisionId = current.revisionId == null ? Platform.id() : current.revisionId;
            next.revisionNumber = current.revisionNumber;
            next.testStatus = current.testStatus;
            next.testedStamp = current.testedStamp;
            next.testedAt = current.testedAt;
            next.testedRevisionId = current.testedRevisionId;
            next.testedRevisionNumber = current.testedRevisionNumber;
            next.testedSourceVersion = current.testedSourceVersion;
            next.outputFields = current.outputFields;
            next.lastTest = current.lastTest;
        }
        next.rowVersion = updatedVersion;
        int currentIndex = state.endpoints.indexOf(current);
        state.endpoints.set(currentIndex, next);
        try { platform.save(); } catch (RuntimeException error) { state.endpoints.set(currentIndex, current); throw error; }
        platform.note("endpoint.update", next.name, next.testStatus);
        Map<String, Object> view = views.endpointView(next);
        boolean draftDiffers = next.published && next.publishedStamp != null && !EndpointViews.publishedConfigMatches(next);
        view.put("willUnpublish", false); // 兼容旧前端字段：保存草稿不再下线
        view.put("draftDiffersFromPublished", draftDiffers);
        view.put("revisionId", next.revisionId);
        return view;
    }

    void deleteEndpoint(String appId, String id) {
        Endpoint endpoint = platform.requireEndpoint(appId, id);
        String publishedPath = views.publishedRoutePath(endpoint);
        int index = state.endpoints.indexOf(endpoint);
        state.endpoints.remove(endpoint);
        try { platform.save(); }
        catch (RuntimeException error) { state.endpoints.add(index, endpoint); throw error; }
        platform.markCacheInvalidate(publishedPath);
        platform.note("endpoint.delete", endpoint.name, "deleted");
    }

    Endpoint endpointFrom(String appId, String id, JsonNode body, Endpoint current) {
        String name = Platform.requiredName(body, "接口名称");
        String path = body.path("path").asString(current == null ? "" : current.path).trim();
        String pathMode = EndpointRoutePolicy.mode(body, current == null ? EndpointRoutePolicy.PREFIXED : current.pathMode);
        int successHttpStatus = EndpointRoutePolicy.status(body, current == null ? 200 : current.successHttpStatus);
        String transport = com.lingye.server.http.EndpointTransport.fromBody(body, current == null ? com.lingye.server.http.EndpointTransport.HTTPS : current.transport);
        EndpointRoutePolicy.validatePath(pathMode, path);
        String method = EndpointFields.method(body, current == null ? null : current.method);
        String contentType = body.path("contentType").asString("application/json").trim();
        if (!contentType.equals("application/json")) throw RuleException.bad("内容类型只接受 application/json", "contentType");
        String datasourceId = EndpointFields.datasourceId(body, current == null ? null : current.datasourceId);
        String sql = EndpointFields.sql(body, current == null ? null : current.sql);
        if (!sql.isBlank()) ScriptPolicy.prepare(sql, method, null);
        List<Param> params = body.path("params").isArray() ? Platform.params(body.path("params")) : current == null ? List.of() : current.params;
        String jsonExample = body.path("jsonExample").asString(current == null ? "" : current.jsonExample);
        int timeout = EndpointFields.timeoutSec(body, current == null ? null : current.timeoutSec);
        int maxReturn = EndpointFields.maxReturnRows(body, current == null ? null : current.maxReturnRows);
        int maxAffected = EndpointFields.maxAffectedRows(body, current == null ? null : current.maxAffectedRows);
        String now = Platform.now();
        Endpoint endpoint = new Endpoint(id, appId, name, path, method, contentType, datasourceId, jsonExample, params, sql, timeout, maxReturn, maxAffected, now);
        endpoint.selectedTables = body.has("selectedTables") ? EndpointFields.selectedTables(body.get("selectedTables"))
                : current != null && Objects.equals(current.datasourceId, datasourceId) ? current.selectedTables.deepCopy() : services.mapper.createArrayNode();
        if (datasourceId == null) endpoint.selectedTables = services.mapper.createArrayNode();
        endpoint.agentContext = body.has("agentContext") ? EndpointFields.agentContext(body.get("agentContext"), datasourceId)
                : current != null && Objects.equals(current.datasourceId, datasourceId) && current.agentContext != null ? current.agentContext.deepCopy() : null;
        endpoint.testInput = body.has("testInput") ? EndpointFields.testInput(body.get("testInput"))
                : current == null || current.testInput == null ? null : current.testInput.deepCopy();
        endpoint.mode=text(body,"mode",current==null?"script":current.mode);
        if (!Set.of("script","workflow").contains(endpoint.mode)) throw RuleException.bad("mode 必须是 script 或 workflow");
        endpoint.workflow=body.has("workflow")?body.get("workflow"):current==null?null:current.workflow;
        endpoint.responseMapping=body.has("responseMapping")?body.get("responseMapping"):current==null?null:current.responseMapping;
        if ("workflow".equals(endpoint.mode)) {
            if(datasourceId==null)throw RuleException.bad("流程必须选择数据源");
            endpoint.frozenWorkflow=WorkflowEngine.prepare(endpoint.workflow,endpoint.responseMapping,method,datasourceId,(code,rev)->SqlAssetLibrary.resolve(platform.sqlAssets(),appId,code,rev));
        }
        endpoint.pathMode = pathMode;
        endpoint.successHttpStatus = successHttpStatus;
        endpoint.transport = transport;
        endpoint.responseScript = EndpointFields.responseScript(body, current);
        if (com.lingye.server.transform.BusinessGroovy.supports(endpoint.responseScript)) {
            Platform.validateBusinessMode(endpoint.mode, sql, endpoint.responseScript);
            if (com.lingye.server.transform.BusinessGroovy.usesDatabase(endpoint.responseScript) && datasourceId == null)
                throw RuleException.field("datasourceId", "Groovy JDBC 脚本需要绑定 default 数据源");
        }
        endpoint.responseEncoding = EndpointFields.responseEncoding(body, current);
        endpoint.responseShape = EndpointFields.responseShape(body, current);
        endpoint.responseTemplate = platform.responseTemplate(body, current);
        endpoint.successCode = EndpointFields.resultText(body, "successCode", current == null ? null : current.successCode, "0000", 40, "成功码");
        endpoint.successMessage = EndpointFields.resultText(body, "successMessage", current == null ? null : current.successMessage, "成功", 80, "成功说明");
        endpoint.failureCode = EndpointFields.resultText(body, "failureCode", current == null ? null : current.failureCode, "9999", 40, "失败码");
        endpoint.failureMessage = EndpointFields.resultText(body, "failureMessage", current == null ? null : current.failureMessage, "失败", 80, "失败说明");
        ParameterPolicy.validate(sql, method, params);
        endpoint.updatedAt = now;
        return endpoint;
    }

    String requiredCode(JsonNode body, String ignoreId) {
        String code = body.path("code").asString("").trim();
        if (!code.matches("[A-Za-z][A-Za-z0-9_-]*")) throw RuleException.bad("标识要用字母开头，只能含字母、数字、下划线和中划线", "code");
        if (state.apps.stream().anyMatch(app -> app.code.equals(code) && (ignoreId == null || !app.id.equals(ignoreId)))) throw RuleException.bad("标识已存在", "code");
        return code;
    }
}
