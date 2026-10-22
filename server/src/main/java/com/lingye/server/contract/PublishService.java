package com.lingye.server.contract;

import com.lingye.server.RuleException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import tools.jackson.databind.JsonNode;

/**
 * 发布编排：发布（含测试门禁）、下线、回退为新草稿、直接回退发布，以及发布后路由唯一性检查。
 * 目录会话能力（保存、审计、缓存变更登记）与加锁由所属 Platform 实例提供；
 * 原先加锁的入口在 Platform 中仍以同步方法包装，锁语义不变。
 */
final class PublishService {
    private final Platform platform;
    private final PlatformServices services;
    private final CatalogState state;
    private final EndpointViews views;
    private final CatalogStore store;

    PublishService(Platform platform) {
        this.platform = platform;
        this.services = platform.services;
        this.state = platform.state;
        this.views = platform.views;
        this.store = platform.store;
    }

    Map<String, Object> publish(String appId, String id) {
        Endpoint endpoint = platform.requireEndpoint(appId, id);
        Map<String, Object> block = views.publishBlock(endpoint);
        boolean ok = block == null;
        String message = ok ? "发布成功。" : (String) block.get("message");
        List<Map<String, Object>> blockReasons = ok ? List.of() : List.of(block);
        String callUrl = null;
        if (ok) {
            PublishedMemory before = PublishedMemory.capture(endpoint);
            try {
                // Only a successful publication owns a public version number.
                // Retrying an already published revision reuses its existing number.
                if (endpoint.revisionNumber == null) endpoint.revisionNumber = RevisionHistory.allocateNext(endpoint);
                endpoint.testedRevisionNumber = endpoint.revisionNumber;
                RevisionHistory.remember(endpoint, endpoint.revisionId, () -> store.snapshotOf(endpoint)); // 发布瞬间归档当前修订
                endpoint.published = true;
                endpoint.publishedAt = Platform.now();
                endpoint.publishedStamp = ConfigFingerprint.of(endpoint);
                endpoint.publishedRevisionId = endpoint.revisionId;
                endpoint.publishedRevisionNumber = endpoint.revisionNumber;
                endpoint.publishedSnapshot = store.snapshotOf(endpoint);
                endpoint.updatedAt = endpoint.publishedAt;
                ensureRoutesUnique();
                callUrl = views.buildCallUrl(endpoint);
                platform.markCacheRefresh(views.publishedRoutePath(endpoint));
                message = "发布成功。正式调用地址：" + callUrl;
                platform.save();
            } catch (RuntimeException e) {
                before.restore(endpoint);
                throw e;
            }
        }
        platform.note("endpoint.publish", endpoint.name, ok ? "opened" : "blocked");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", ok);
        body.put("blocked", !ok);
        body.put("message", message);
        body.put("revisionId", endpoint.revisionId);
        body.put("revisionNumber", endpoint.revisionNumber);
        if (!ok) body.put("blockReasons", blockReasons);
        if (ok) {
            body.put("callUrl", callUrl);
            body.put("callUrls", views.callAddresses(endpoint));
            body.put("method", endpoint.method);
            body.put("path", endpoint.path);
            body.put("publishedRevisionId", endpoint.publishedRevisionId);
            body.put("publishedRevisionNumber", endpoint.publishedRevisionNumber);
            body.put("publishedAt", endpoint.publishedAt);
            body.put("publishedContract", views.publishedContract(endpoint));
        }
        return body;
    }

    /** 下线：移除生效路由/快照；草稿保留。在途已取快照的请求仍可跑完。 */
    Map<String, Object> offline(String appId, String id) {
        Endpoint endpoint = platform.requireEndpoint(appId, id);
        boolean was = endpoint.published;
        String publishedPath = views.publishedRoutePath(endpoint);
        PublishedMemory before = PublishedMemory.capture(endpoint);
        RevisionHistory.clearPublished(endpoint);
        endpoint.updatedAt = Platform.now();
        try {
            platform.save();
        } catch (RuntimeException e) {
            before.restore(endpoint);
            throw e;
        }
        platform.markCacheInvalidate(publishedPath);
        platform.note("endpoint.offline", endpoint.name, was ? "off" : "noop");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("wasPublished", was);
        body.put("message", was ? "已下线，新请求不可调用。" : "本来就未发布。");
        return body;
    }

    /**
     * 回退到历史 revisionId：把该修订的不可变快照复制为「新草稿」（新 revisionId、未测），
     * 不改写历史快照，也不立刻切换线上；需再测再发。
     * 必须传历史 revisionId（兼容 releaseId 别名）；不允许借回退入口隐式发布。
     */
    Map<String, Object> rollback(String appId, String id, JsonNode body) {
        Endpoint endpoint = platform.requireEndpoint(appId, id);
        RowVersions.requireCurrent(body, endpoint.rowVersion);
        long updatedVersion = RowVersions.next(endpoint.rowVersion);
        String targetRev = body == null ? "" : body.path("revisionId").asString("").trim();
        if (targetRev.isEmpty() && body != null && body.has("releaseId")) {
            targetRev = body.path("releaseId").asString("").trim();
        }
        if (targetRev.isEmpty()) {
            throw RuleException.bad("请选择要恢复的历史修订；发布请使用 publish 并提供 expectedRevisionId", "revisionId");
        }
        PublishedSnapshot snap = RevisionHistory.find(endpoint, targetRev);
        if (snap == null) {
            throw RuleException.notFound("找不到修订 " + targetRev);
        }
        Endpoint previous = endpoint;
        endpoint = store.endpointNode(services.mapper.valueToTree(store.endpointRecord(previous)));
        // 被覆盖的未发布草稿不归档。只有已保留的历史或已发布快照能成为回退来源。
        Long fromNumber = snap.revisionNumber;
        applySnapshotAsNewDraft(endpoint, snap);
        endpoint.revisionNumber = null;
        endpoint.testedRevisionNumber = null;
        endpoint.rowVersion = updatedVersion;
        endpoint.updatedAt = Platform.now();
        int currentIndex = state.endpoints.indexOf(previous);
        state.endpoints.set(currentIndex, endpoint);
        try { platform.save(); } catch (RuntimeException error) { state.endpoints.set(currentIndex, previous); throw error; }
        platform.note("endpoint.rollback", endpoint.name, "from:" + targetRev + "->draft:" + endpoint.revisionId);
        Map<String, Object> view = views.endpointView(endpoint);
        view.put("ok", true);
        view.put("rolledBackFromRevisionId", targetRev);
        view.put("rolledBackFromRevisionNumber", fromNumber);
        view.put("message", "已回退为新草稿（revisionId=" + endpoint.revisionId + "），请测试后再发布。线上快照未改。");
        return view;
    }

    /**
     * 将不可变历史快照直接作为新的线上修订发布。
     *
     * 这是显式的管理动作，与 rollback 保持分离：rollback 仍然只生成未测试草稿；
     * 本方法在同一个目录事务中生成新修订、切换线上快照，并在事务提交后刷新 Redis。
     */
    Map<String, Object> rollbackAndPublish(String appId, String id, JsonNode body) {
        Endpoint current = platform.requireEndpoint(appId, id);
        RowVersions.requireCurrent(body, current.rowVersion);
        long updatedVersion = RowVersions.next(current.rowVersion);
        String targetRev = body == null ? "" : body.path("revisionId").asString("").trim();
        if (targetRev.isEmpty() && body != null && body.has("releaseId")) {
            targetRev = body.path("releaseId").asString("").trim();
        }
        if (targetRev.isEmpty()) {
            throw RuleException.bad("请选择要直接回退发布的历史修订", "revisionId");
        }
        if (targetRev.equals(current.revisionId)) {
            throw RuleException.bad("当前草稿不能作为历史版本直接回退", "revisionId");
        }
        PublishedSnapshot target = RevisionHistory.find(current, targetRev);
        if (target == null) throw RuleException.notFound("找不到修订 " + targetRev);

        Endpoint previous = current;
        Endpoint next = store.endpointNode(services.mapper.valueToTree(store.endpointRecord(previous)));
        applySnapshotAsNewDraft(next, target);
        next.revisionNumber = RevisionHistory.allocateNext(next);
        next.testStatus = "passed";
        next.testedRevisionId = next.revisionId;
        next.testedRevisionNumber = next.revisionNumber;
        next.testedStamp = ConfigFingerprint.of(next);
        next.testedAt = Platform.now();
        next.testedSourceVersion = null;
        next.outputFields = List.of();
        next.published = true;
        next.publishedAt = Platform.now();
        next.publishedStamp = ConfigFingerprint.of(next);
        next.publishedRevisionId = next.revisionId;
        next.publishedRevisionNumber = next.revisionNumber;
        next.publishedSnapshot = store.snapshotOf(next);
        next.updatedAt = next.publishedAt;
        next.rowVersion = updatedVersion;
        RevisionHistory.remember(next, next.revisionId, () -> store.snapshotOf(next));
        ensureRoutesUnique();
        String callUrl = views.buildCallUrl(next);
        String requestPath = views.publishedRoutePath(next);
        int currentIndex = state.endpoints.indexOf(previous);
        state.endpoints.set(currentIndex, next);
        try {
            platform.markCacheRefresh(requestPath);
            platform.save();
        } catch (RuntimeException error) {
            state.endpoints.set(currentIndex, previous);
            throw error;
        }
        platform.note("endpoint.rollback-publish", next.name, "from:" + targetRev + "->" + next.revisionId);
        Map<String, Object> view = views.endpointView(next);
        view.put("ok", true);
        view.put("published", true);
        view.put("rolledBackFromRevisionId", targetRev);
        view.put("rolledBackFromRevisionNumber", target.revisionNumber);
        view.put("callUrl", callUrl);
        view.put("callUrls", views.callAddresses(next));
        view.put("message", "已回退并发布 v" + next.revisionNumber + "，接口缓存将在提交后刷新");
        return view;
    }

    void ensureRoutesUnique() {
        Map<String, String> seen = new LinkedHashMap<>();
        for (Endpoint endpoint : state.endpoints) {
            if (!endpoint.published || endpoint.publishedSnapshot == null) continue;
            PublishedSnapshot snap = endpoint.publishedSnapshot;
            String key = snap.method.toUpperCase(java.util.Locale.ROOT) + " " + EndpointRoutePolicy.requestPath(platform.requireApp(endpoint.appId).code, snap.pathMode, snap.path);
            String previous = seen.put(key, endpoint.id);
            if (previous != null) throw RuleException.conflict("已有接口占用 " + key);
        }
    }

    /** 历史快照 → 新草稿；不改 published*；测试状态重置。 */
    void applySnapshotAsNewDraft(Endpoint endpoint, PublishedSnapshot snap) {
        if (!Objects.equals(endpoint.datasourceId, snap.datasourceId)) {
            endpoint.selectedTables = services.mapper.createArrayNode();
            endpoint.agentContext = null;
        }
        endpoint.name = endpoint.name; // 名称保留
        endpoint.mode=snap.mode; endpoint.workflow=snap.workflow; endpoint.responseMapping=snap.responseMapping; endpoint.frozenWorkflow=snap.frozenWorkflow;
        endpoint.path = snap.path;
        endpoint.pathMode = snap.pathMode == null || snap.pathMode.isBlank() ? EndpointRoutePolicy.PREFIXED : snap.pathMode;
        endpoint.successHttpStatus = snap.successHttpStatus == 0 ? 200 : snap.successHttpStatus;
        endpoint.transport = com.lingye.server.http.EndpointTransport.stored(snap.transport);
        endpoint.method = snap.method;
        endpoint.contentType = snap.contentType;
        endpoint.datasourceId = snap.datasourceId;
        endpoint.sql = snap.sql;
        endpoint.params = List.copyOf(snap.params);
        endpoint.timeoutSec = snap.timeoutSec;
        endpoint.maxReturnRows = snap.maxReturnRows;
        endpoint.maxAffectedRows = snap.maxAffectedRows;
        endpoint.responseScript = snap.responseScript;
        endpoint.responseEncoding = snap.responseEncoding;
        endpoint.responseShape = snap.responseShape;
        endpoint.responseTemplate = snap.responseTemplate == null ? "" : snap.responseTemplate;
        endpoint.successCode = snap.successCode;
        endpoint.successMessage = snap.successMessage;
        endpoint.failureCode = snap.failureCode;
        endpoint.failureMessage = snap.failureMessage;
        endpoint.jsonExample = snap.jsonExample == null ? "" : snap.jsonExample;
        endpoint.revisionId = Platform.id();
        endpoint.testStatus = "untested";
        endpoint.testedStamp = null;
        endpoint.testedAt = null;
        endpoint.testedRevisionId = null;
        endpoint.outputFields = List.of();
        endpoint.lastTest = null;
    }

    static final class PublishedMemory {
        final boolean published;
        final String publishedAt, publishedStamp, publishedRevisionId, updatedAt;
        final Long publishedRevisionNumber, revisionNumber, testedRevisionNumber;
        final long revisionSeq;
        final PublishedSnapshot publishedSnapshot;
        final List<PublishedSnapshot> revisionHistory;
        private PublishedMemory(Endpoint endpoint) {
            published = endpoint.published;
            publishedAt = endpoint.publishedAt;
            publishedStamp = endpoint.publishedStamp;
            publishedRevisionId = endpoint.publishedRevisionId;
            publishedRevisionNumber = endpoint.publishedRevisionNumber;
            revisionNumber = endpoint.revisionNumber;
            testedRevisionNumber = endpoint.testedRevisionNumber;
            revisionSeq = endpoint.revisionSeq;
            publishedSnapshot = endpoint.publishedSnapshot;
            updatedAt = endpoint.updatedAt;
            revisionHistory = RevisionHistory.copyHistory(endpoint.revisionHistory);
        }
        static PublishedMemory capture(Endpoint endpoint) { return new PublishedMemory(endpoint); }
        void restore(Endpoint endpoint) {
            endpoint.published = published;
            endpoint.publishedAt = publishedAt;
            endpoint.publishedStamp = publishedStamp;
            endpoint.publishedRevisionId = publishedRevisionId;
            endpoint.publishedRevisionNumber = publishedRevisionNumber;
            endpoint.revisionNumber = revisionNumber;
            endpoint.testedRevisionNumber = testedRevisionNumber;
            endpoint.revisionSeq = revisionSeq;
            endpoint.publishedSnapshot = publishedSnapshot;
            endpoint.updatedAt = updatedAt;
            endpoint.revisionHistory = RevisionHistory.copyHistory(revisionHistory);
        }
    }
}
