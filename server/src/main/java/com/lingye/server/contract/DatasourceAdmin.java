package com.lingye.server.contract;

import com.lingye.server.RuleException;
import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.SourceAdmission;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import tools.jackson.databind.JsonNode;

/**
 * 数据源管理编排：列表/详情/引用、连接测试（含证明记录）、新建/修改（实质变更时让依赖它的已发布修订脱钩）、
 * 作废生效证明与删除。目录会话能力（保存、审计、读事务、数据源快照）与加锁由所属 Platform 实例提供；
 * 原先加锁的入口在 Platform 中仍以同步方法包装，锁语义不变。
 */
final class DatasourceAdmin {
    private final Platform platform;
    private final PlatformServices services;
    private final CatalogState state;
    private final EndpointViews views;
    private final CatalogStore store;

    DatasourceAdmin(Platform platform) {
        this.platform = platform;
        this.services = platform.services;
        this.state = platform.state;
        this.views = platform.views;
        this.store = platform.store;
    }

    List<Map<String, Object>> list() { return state.sources.stream().map(views::sourceView).toList(); }

    Map<String, Object> get(String id) { return views.sourceView(state.requireSource(id)); }

    List<Map<String, Object>> references(String id) { return views.referenceViews(state.requireSource(id)); }

    Map<String, Object> testConnection(JsonNode body) {
        String existingId = body.path("id").asString("").trim();
        Instant started = Instant.now();
        ProbeCandidate candidate = platform.catalogRead(current -> {
            Source source = existingId.isBlank() ? null : current.state.requireSource(existingId);
            return new ProbeCandidate(DatasourceRules.draft(body, source, current.services.secrets), source == null ? null : source.configVersion);
        });
        DatasourceRules.Draft draft = candidate.draft;
        String label = draft.name().isBlank() ? draft.host() : draft.name();
        ConnectionTester.Probe probe;
        String admissionId = existingId.isBlank() ? "probe:" + DatasourceRules.fingerprint(draft) : existingId;
        try (var lease = services.sourceAdmission.acquire(admissionId, SourceAdmission.Kind.TEST, System.nanoTime() + 5_000_000_000L)) {
            probe = services.connections.test(new ConnectionTester.Request(draft.host(), draft.port(), draft.database(), draft.schema(), draft.username(), draft.password(), DatasourceRules.parseOptions(draft.options())));
        }
        if (!probe.ok() || !probe.live()) {
            platform.note("datasource.test", label, "failed");
            String reason = probe.error() == null || probe.error().isBlank() ? "连接失败" : probe.error();
            return Map.of("ok", false, "reason", reason);
        }
        services.versions.recordLive(probe.major());
        if (candidate.revision != null && !platform.catalogRead(current -> current.state.sources.stream()
                .anyMatch(source -> source.id.equals(existingId) && source.configVersion == candidate.revision))) {
            return Map.of("ok", false, "reason", "连接测试期间数据源配置已变化，请重新测试");
        }
        synchronized (platform) {
            // Proofs that began before an explicit invalidation cannot reactivate that configuration.
            services.proofs.record(draft, started);
        }
        platform.note("datasource.test", label, "connected");
        return Map.of("ok", true);
    }

    Map<String, Object> create(JsonNode body) {
        DatasourceRules.Draft draft = DatasourceRules.draft(body, null, services.secrets);
        Source source = new Source(Platform.id(), draft, Platform.now());
        source.passwordCipher = services.secrets.encrypt(draft.password());
        services.proofs.apply(source, draft, Platform.TAIPEI, Platform.STAMP);
        state.sources.add(source);
        platform.note("datasource.create", source.name, source.status);
        platform.save();
        return views.sourceView(source);
    }

    Map<String, Object> update(String id, JsonNode body) {
        Source previous = state.requireSource(id);
        Source source = platform.sourceSnapshot(id);
        RowVersions.requireCurrent(body, source.rowVersion);
        long updatedVersion = RowVersions.next(source.rowVersion);
        DatasourceRules.Draft draft = DatasourceRules.draft(body, source, services.secrets);
        boolean materialChanged = DatasourceRules.changed(source, draft, services.secrets);
        if (materialChanged) source.configVersion++;
        source.rowVersion = updatedVersion;
        source.name = draft.name();
        source.dbType = draft.dbType();
        source.host = draft.host();
        source.port = draft.port();
        source.database = draft.database();
        source.schema = draft.schema();
        source.username = draft.username();
        source.options = draft.options();
        source.passwordCipher = services.secrets.encrypt(draft.password());
        source.updatedAt = Platform.now();
        if (!materialChanged) {
            ConnectionProofs.Proof proof = services.proofs.after(draft, source.invalidatedAt);
            if (proof != null) {
                source.status = "connected";
                source.connectedAt = Platform.now();
                source.forceStale = false;
            } else if (source.forceStale) source.status = "stale";
        } else {
            ConnectionProofs.Proof proof = services.proofs.after(draft, source.invalidatedAt);
            if (proof == null) {
                boolean hadSuccess = source.connectedAt != null || "connected".equals(source.status) || source.forceStale;
                source.status = hadSuccess ? "stale" : "untested";
            } else {
                source.status = "connected";
                source.connectedAt = Platform.now();
                source.forceStale = false;
            }
        }
        List<Endpoint> previousEndpoints = new ArrayList<>(state.endpoints);
        state.sources.set(state.sources.indexOf(previous), source);
        try {
            if (materialChanged) detachPublishedDrafts(id);
            platform.save();
        } catch (RuntimeException error) {
            state.sources.set(state.sources.indexOf(source), previous);
            state.endpoints.clear(); state.endpoints.addAll(previousEndpoints);
            throw error;
        }
        platform.note("datasource.update", source.name, source.status);
        return views.sourceView(source);
    }

    /** A changed source must not give an already archived logical revision a different frozen configuration. */
    void detachPublishedDrafts(String sourceId) {
        for (int index = 0; index < state.endpoints.size(); index++) {
            Endpoint previous = state.endpoints.get(index);
            if (!Objects.equals(sourceId, previous.datasourceId)
                    || RevisionHistory.find(previous, previous.revisionId) == null) continue;
            Endpoint endpoint = store.endpointNode(services.mapper.valueToTree(store.endpointRecord(previous)));
            endpoint.rowVersion = RowVersions.next(previous.rowVersion);
            endpoint.revisionId = Platform.id();
            endpoint.revisionNumber = null;
            endpoint.updatedAt = Platform.now();
            endpoint.testStatus = "untested";
            endpoint.testedStamp = null;
            endpoint.testedAt = null;
            endpoint.testedRevisionId = null;
            endpoint.testedRevisionNumber = null;
            endpoint.testedSourceVersion = null;
            endpoint.outputFields = List.of();
            endpoint.lastTest = null;
            state.endpoints.set(index, endpoint);
        }
    }

    /**
     * 兼容旧前端「输入即 invalidate」。S02：不再改生效连接状态；线上继续用已保存配置。
     * 显式作废生效证明请调 {@link #invalidateActive(String)}。
     */
    Map<String, Object> invalidate(String id) {
        Source source = state.requireSource(id);
        long previousVersion = source.rowVersion;
        source.rowVersion = RowVersions.next(source.rowVersion);
        try { platform.save(); } catch (RuntimeException error) { source.rowVersion = previousVersion; throw error; }
        platform.note("datasource.invalidate", source.name, "ignored-active-preserved");
        Map<String, Object> view = views.sourceView(source);
        view.put("invalidateApplied", false);
        view.put("message", "编辑草稿不应失效线上配置；生效状态未改动");
        return view;
    }

    /** 显式作废生效连接证明（保存新配置或运维操作）。 */
    Map<String, Object> invalidateActive(String id) {
        Source previous = state.requireSource(id);
        Source source = platform.sourceSnapshot(id);
        source.rowVersion = RowVersions.next(source.rowVersion);
        source.configVersion++;
        source.forceStale = true;
        source.status = "stale";
        source.invalidatedAt = Instant.now();
        source.updatedAt = Platform.now();
        List<Endpoint> previousEndpoints = new ArrayList<>(state.endpoints);
        state.sources.set(state.sources.indexOf(previous), source);
        try {
            detachPublishedDrafts(id);
            platform.save();
        } catch (RuntimeException error) {
            state.sources.set(state.sources.indexOf(source), previous);
            state.endpoints.clear(); state.endpoints.addAll(previousEndpoints);
            throw error;
        }
        platform.note("datasource.invalidateActive", source.name, "stale");
        return views.sourceView(source);
    }

    Map<String, Object> delete(String id, boolean force) {
        Source source = state.requireSource(id);
        List<Map<String, Object>> refs = views.referenceViews(source);
        if(refs.stream().anyMatch(ref->"sqlAsset".equals(ref.get("kind"))||"workflow".equals(ref.get("mode"))))
            throw RuleException.conflict("SQL 资产或流程修订仍引用此数据源",Map.of("deleted",false,"references",refs));
        if (!refs.isEmpty() && !force) throw RuleException.conflict("还有接口在用这个数据源", Map.of("deleted", false, "references", refs));
        if (force) {
            for (Endpoint endpoint : state.endpoints) {
                if (id.equals(endpoint.datasourceId)) {
                    endpoint.datasourceId = null;
                    endpoint.agentContext = null;
                    endpoint.testStatus = "untested";
                    endpoint.testedStamp = null;
                    endpoint.outputFields = List.of();
                    endpoint.lastTest = null;
                    RevisionHistory.clearPublished(endpoint);
                }
            }
        }
        state.sources.remove(source);
        platform.note("datasource.delete", source.name, force ? "forced" : "deleted");
        platform.save();
        return Map.of("deleted", true, "references", refs);
    }

    private record ProbeCandidate(DatasourceRules.Draft draft, Long revision) {}
}
