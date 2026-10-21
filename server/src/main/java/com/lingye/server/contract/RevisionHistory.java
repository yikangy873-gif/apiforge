package com.lingye.server.contract;

import com.lingye.server.RuleException;
import com.lingye.server.http.EndpointTransport;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 发布版本历史与版本号：归档（仅发布成功时）、查找、版本摘要、发布状态清除与复制、
 * 读取时补号与发布时分配新号。只操作传入的接口对象，不持有状态。
 */
final class RevisionHistory {
    private static final ObjectMapper JSON = new ObjectMapper();

    private RevisionHistory() {}

    static void clearPublished(Platform.Endpoint endpoint) {
        endpoint.published = false;
        endpoint.publishedAt = null;
        endpoint.publishedStamp = null;
        endpoint.publishedRevisionId = null;
        endpoint.publishedRevisionNumber = null;
        endpoint.publishedSnapshot = null;
    }

    static void copyPublished(Platform.Endpoint from, Platform.Endpoint to) {
        to.extensions = from.extensions;
        to.published = from.published;
        to.publishedAt = from.publishedAt;
        to.publishedStamp = from.publishedStamp;
        to.publishedRevisionId = from.publishedRevisionId;
        to.publishedRevisionNumber = from.publishedRevisionNumber;
        to.publishedSnapshot = from.publishedSnapshot;
        to.rowVersion = from.rowVersion;
        to.revisionSeq = from.revisionSeq;
        to.revisionHistory = copyHistory(from.revisionHistory);
    }

    static List<Platform.PublishedSnapshot> copyHistory(List<Platform.PublishedSnapshot> history) {
        if (history == null || history.isEmpty()) return new ArrayList<>();
        return new ArrayList<>(history);
    }

    static final int CAP = 50;

    /** 仅发布成功时归档。同 revisionId 不重复，也不改写已有快照。保存和回退不能调用。 */
    static void remember(Platform.Endpoint owner, String revisionId, Supplier<Platform.PublishedSnapshot> snapshot) {
        if (owner.revisionHistory == null) owner.revisionHistory = new ArrayList<>();
        if (revisionId == null || revisionId.isBlank()) return;
        for (Platform.PublishedSnapshot existing : owner.revisionHistory) {
            if (revisionId.equals(existing.revisionId)) return;
        }
        owner.revisionHistory.add(snapshot.get());
        while (owner.revisionHistory.size() > CAP) {
            owner.revisionHistory.remove(0);
        }
    }

    static Platform.PublishedSnapshot find(Platform.Endpoint endpoint, String revisionId) {
        if (revisionId == null || revisionId.isBlank()) return null;
        if (endpoint.revisionHistory != null) {
            for (Platform.PublishedSnapshot snap : endpoint.revisionHistory) {
                if (revisionId.equals(snap.revisionId)) return snap;
            }
        }
        if (endpoint.publishedSnapshot != null && revisionId.equals(endpoint.publishedSnapshot.revisionId)) {
            return endpoint.publishedSnapshot;
        }
        return null;
    }

    static Map<String, Object> summary(Platform.PublishedSnapshot snap, boolean published, boolean currentDraft, String appCode) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("revisionId", snap.revisionId);
        row.put("revisionNumber", snap.revisionNumber);
        row.put("mode",snap.mode); row.put("workflow",snap.workflow); row.put("responseMapping",snap.responseMapping); row.put("frozenWorkflow",snap.frozenWorkflow);
        row.put("stamp", snap.stamp);
        row.put("method", snap.method);
        row.put("path", snap.path);
        row.put("pathMode", snap.pathMode == null || snap.pathMode.isBlank() ? EndpointRoutePolicy.PREFIXED : snap.pathMode);
        row.put("successHttpStatus", snap.successHttpStatus == 0 ? 200 : snap.successHttpStatus);
        row.put("transport", EndpointTransport.stored(snap.transport));
        row.put("requestPath", EndpointRoutePolicy.requestPath(appCode, snap.pathMode, snap.path));
        row.put("sqlPreview", snap.sql == null ? "" : (snap.sql.length() > 120 ? snap.sql.substring(0, 120) + "…" : snap.sql));
        row.put("published", published);
        row.put("currentDraft", currentDraft);
        return row;
    }

    private static void rememberExisting(Map<String, Long> byId, Set<Long> used, String revisionId, Long number) {
        if (revisionId == null || revisionId.isBlank() || byId.containsKey(revisionId)) return;
        Long n = CatalogCodec.validRevisionNumber(number);
        if (n == null || used.contains(n)) return;
        byId.put(revisionId, n);
        used.add(n);
    }

    private static void addOrder(List<String> order, String revisionId) {
        if (revisionId == null || revisionId.isBlank() || order.contains(revisionId)) return;
        order.add(revisionId);
    }

    /** 读取目录后为每份已发布快照补齐版本号：保留已有且不冲突的号，其余按发布顺序补最小空号。 */
    static void assignNumbers(Platform.Endpoint endpoint) {
        Map<String, Long> byId = new LinkedHashMap<>();
        Set<Long> used = new HashSet<>();
        List<String> order = new ArrayList<>();
        if (endpoint.revisionHistory != null) {
            for (Platform.PublishedSnapshot snap : endpoint.revisionHistory) {
                if (snap == null) continue;
                rememberExisting(byId, used, snap.revisionId, snap.revisionNumber);
                addOrder(order, snap.revisionId);
            }
        }
        if (endpoint.publishedSnapshot != null) {
            rememberExisting(byId, used, endpoint.publishedSnapshot.revisionId, endpoint.publishedSnapshot.revisionNumber);
            rememberExisting(byId, used, endpoint.publishedSnapshot.revisionId, endpoint.publishedRevisionNumber);
            addOrder(order, endpoint.publishedSnapshot.revisionId);
        } else {
            rememberExisting(byId, used, endpoint.publishedRevisionId, endpoint.publishedRevisionNumber);
            addOrder(order, endpoint.publishedRevisionId);
        }
        // Legacy revisionSeq included draft saves. Recover the publication sequence only
        // from retained published snapshots; draft/test identities never allocate numbers.
        long maxKnown = 0L;
        for (Long n : used) maxKnown = Math.max(maxKnown, n);
        for (String id : order) {
            if (byId.containsKey(id)) continue;
            long n = 1;
            while (used.contains(n)) n++;
            byId.put(id, n);
            used.add(n);
            maxKnown = Math.max(maxKnown, n);
        }
        if (endpoint.revisionHistory != null) {
            for (Platform.PublishedSnapshot snap : endpoint.revisionHistory) {
                if (snap != null && snap.revisionId != null) snap.revisionNumber = byId.get(snap.revisionId);
            }
        }
        if (endpoint.publishedSnapshot != null && endpoint.publishedSnapshot.revisionId != null) {
            endpoint.publishedSnapshot.revisionNumber = byId.get(endpoint.publishedSnapshot.revisionId);
        }
        endpoint.revisionNumber = endpoint.revisionId == null ? null : byId.get(endpoint.revisionId);
        endpoint.testedRevisionNumber = endpoint.testedRevisionId == null || endpoint.testedRevisionId.isBlank() ? null : byId.get(endpoint.testedRevisionId);
        endpoint.publishedRevisionNumber = endpoint.publishedRevisionId == null || endpoint.publishedRevisionId.isBlank() ? null : byId.get(endpoint.publishedRevisionId);
        endpoint.revisionSeq = maxKnown;
        if (endpoint.lastTest != null && JSON.readTree(endpoint.lastTest) instanceof ObjectNode summary) {
            summary.set("revisionNumber", JSON.valueToTree(byId.get(summary.path("revisionId").asString(""))));
            summary.set("testedRevisionNumber", JSON.valueToTree(byId.get(summary.path("testedRevisionId").asString(""))));
            endpoint.lastTest = JSON.writeValueAsString(summary);
        }
    }

    /** 发布成功才分配新号：取所有已知号的最大值加一。 */
    static long allocateNext(Platform.Endpoint endpoint) {
        long max = Math.max(0L, endpoint.revisionSeq);
        if (endpoint.revisionNumber != null) max = Math.max(max, endpoint.revisionNumber);
        if (endpoint.testedRevisionNumber != null) max = Math.max(max, endpoint.testedRevisionNumber);
        if (endpoint.publishedRevisionNumber != null) max = Math.max(max, endpoint.publishedRevisionNumber);
        if (endpoint.publishedSnapshot != null && endpoint.publishedSnapshot.revisionNumber != null) {
            max = Math.max(max, endpoint.publishedSnapshot.revisionNumber);
        }
        if (endpoint.revisionHistory != null) {
            for (Platform.PublishedSnapshot snap : endpoint.revisionHistory) {
                if (snap != null && snap.revisionNumber != null) max = Math.max(max, snap.revisionNumber);
            }
        }
        long next = max + 1;
        if (next > CatalogCodec.MAX_SAFE_REVISION) throw RuleException.bad("发布版本号已达上限");
        endpoint.revisionSeq = next;
        return next;
    }
}
