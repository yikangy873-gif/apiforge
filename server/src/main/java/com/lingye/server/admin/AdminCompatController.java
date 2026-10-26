package com.lingye.server.admin;

import com.lingye.server.contract.Platform;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * 阶段3：把既有管理 API 挂到 Boot（兼容 /api/... 路径），内部委托 Platform。
 * 正式切流前 18080 演示仍可用。
 */
@RestController
public class AdminCompatController {
    private final Platform platform;

    public AdminCompatController(Platform platform) {
        this.platform = platform;
    }

    @PostMapping("/api/admin/invocations/status")
    public Map<String, Object> invocationStatus(@RequestBody JsonNode body,
            jakarta.servlet.http.HttpServletRequest request) {
        return platform.invocationStatus(body, com.lingye.server.openapi.OpenInvokeController.headers(request));
    }

    /** 人工核对后处置一条结果未知的幂等记录；调用方头与状态查询相同。 */
    @PostMapping("/api/admin/invocations/resolve")
    public Map<String, Object> resolveInvocation(@RequestBody JsonNode body,
            jakarta.servlet.http.HttpServletRequest request) {
        return platform.resolveInvocation(body, com.lingye.server.openapi.OpenInvokeController.headers(request));
    }

    @PostMapping("/api/sql/analyze")
    public com.lingye.server.sql.SqlAnalysis.Analysis analyzeSql(@RequestBody JsonNode body) {
        return platform.analyzeSql(body);
    }

    @GetMapping("/api/apps")
    public List<Map<String, Object>> listApps() { return platform.listApps(); }

    @PostMapping("/api/apps")
    public Map<String, Object> createApp(@RequestBody JsonNode body) { return platform.createApp(body); }

    @GetMapping("/api/apps/{appId}")
    public Map<String, Object> getApp(@PathVariable String appId) { return platform.getApp(appId); }

    @PutMapping("/api/apps/{appId}")
    public Map<String, Object> updateApp(@PathVariable String appId, @RequestBody JsonNode body) { return platform.updateApp(appId, body); }

    @DeleteMapping("/api/apps/{appId}")
    public ResponseEntity<Void> deleteApp(@PathVariable String appId) {
        platform.deleteApp(appId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/api/apps/{appId}/sql-assets") public Object sqlAssets(@PathVariable String appId){return platform.listSqlAssets(appId);}
    @PostMapping("/api/apps/{appId}/sql-assets") public Object createAsset(@PathVariable String appId,@RequestBody JsonNode body){return platform.createSqlAsset(appId,body);}
    @GetMapping("/api/apps/{appId}/sql-assets/{id}") public Object asset(@PathVariable String appId,@PathVariable String id){return platform.getSqlAsset(appId,id);}
    @PutMapping("/api/apps/{appId}/sql-assets/{id}") public Object updateAsset(@PathVariable String appId,@PathVariable String id,@RequestBody JsonNode body){return platform.updateSqlAsset(appId,id,body);}
    @DeleteMapping("/api/apps/{appId}/sql-assets/{id}") public Object deleteAsset(@PathVariable String appId,@PathVariable String id){platform.deleteSqlAsset(appId,id);return Map.of("deleted",true);}
    @GetMapping("/api/apps/{appId}/sql-assets/{id}/revisions") public Object assetRevisions(@PathVariable String appId,@PathVariable String id){return platform.sqlAssetRevisions(appId,id);}
    @GetMapping("/api/apps/{appId}/sql-assets/{id}/references") public Object assetReferences(@PathVariable String appId,@PathVariable String id){return platform.sqlAssetReferences(appId,id);}
    @PostMapping("/api/apps/{appId}/sql-assets/{id}/test") public Object testAsset(@PathVariable String appId,@PathVariable String id,@RequestBody JsonNode body){return platform.testSqlAsset(appId,id,body);}

    @GetMapping("/api/apps/{appId}/endpoints")
    public List<Map<String, Object>> listEndpoints(@PathVariable String appId) { return platform.listEndpoints(appId); }

    @PostMapping("/api/apps/{appId}/endpoints")
    public Map<String, Object> createEndpoint(@PathVariable String appId, @RequestBody JsonNode body) {
        return platform.createEndpoint(appId, body);
    }

    @GetMapping("/api/apps/{appId}/endpoints/{id}")
    public Map<String, Object> getEndpoint(@PathVariable String appId, @PathVariable String id) {
        return platform.getEndpoint(appId, id);
    }

    @PutMapping("/api/apps/{appId}/endpoints/{id}")
    public Map<String, Object> updateEndpoint(@PathVariable String appId, @PathVariable String id, @RequestBody JsonNode body) {
        return platform.updateEndpoint(appId, id, body);
    }

    @DeleteMapping("/api/apps/{appId}/endpoints/{id}")
    public ResponseEntity<Void> deleteEndpoint(@PathVariable String appId, @PathVariable String id) {
        platform.deleteEndpoint(appId, id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/api/apps/{appId}/endpoints/{id}/test")
    public Map<String, Object> testEndpoint(@PathVariable String appId, @PathVariable String id, @RequestBody JsonNode body, jakarta.servlet.http.HttpServletRequest request) {
        return platform.testEndpoint(appId, id, body,com.lingye.server.bootstrap.web.RequestIdFilter.current(request));
    }

    @PostMapping("/api/apps/{appId}/endpoints/{id}/publish")
    public Map<String, Object> publish(@PathVariable String appId, @PathVariable String id, @RequestBody(required = false) JsonNode body) {
        return platform.publish(appId, id, body);
    }

    @PostMapping("/api/apps/{appId}/endpoints/{id}/offline")
    public Map<String, Object> offline(@PathVariable String appId, @PathVariable String id) {
        return platform.offline(appId, id);
    }

    @PostMapping("/api/apps/{appId}/endpoints/{id}/rollback")
    public Map<String, Object> rollback(@PathVariable String appId, @PathVariable String id, @RequestBody(required = false) JsonNode body) {
        return platform.rollback(appId, id, body);
    }

    @PostMapping("/api/apps/{appId}/endpoints/{id}/rollback-publish")
    public Map<String, Object> rollbackAndPublish(@PathVariable String appId, @PathVariable String id, @RequestBody(required = false) JsonNode body) {
        return platform.rollbackAndPublish(appId, id, body);
    }

    @PostMapping("/api/apps/{appId}/endpoints/{id}/cache/refresh")
    public Map<String, Object> refreshEndpointCache(@PathVariable String appId, @PathVariable String id) {
        return platform.refreshEndpointCache(appId, id);
    }

    @PostMapping("/api/cache/published/refresh-all")
    public Map<String, Object> refreshPublishedRouteCache() { return platform.refreshPublishedRouteCache(); }

    @GetMapping("/api/cache/published/status")
    public Map<String, Object> publishedRouteCacheStatus() { return platform.publishedRouteCacheStatus(); }

    @GetMapping("/api/apps/{appId}/endpoints/{id}/revisions")
    public List<Map<String, Object>> listRevisions(@PathVariable String appId, @PathVariable String id) {
        return platform.listRevisions(appId, id);
    }

    @GetMapping("/api/apps/{appId}/endpoints/{id}/revisions/{revisionId}")
    public Map<String, Object> getRevision(@PathVariable String appId, @PathVariable String id, @PathVariable String revisionId) {
        return platform.getRevision(appId, id, revisionId);
    }

    @PostMapping("/api/apps/{appId}/endpoints/{id}/revisions/{revisionId}/test")
    public Map<String, Object> testRevision(@PathVariable String appId, @PathVariable String id, @PathVariable String revisionId,
                                            @RequestBody(required = false) JsonNode body, jakarta.servlet.http.HttpServletRequest request) {
        return platform.testRevision(appId, id, revisionId, body, com.lingye.server.bootstrap.web.RequestIdFilter.current(request));
    }

    @GetMapping("/api/apps/{appId}/endpoints/{id}/calls")
    public Map<String, Object> calls(@PathVariable String appId, @PathVariable String id,
                                    @RequestParam(defaultValue = "50") int limit,
                                    @RequestParam(defaultValue = "0") int offset) {
        return platform.listCallsStreamed(appId, id, limit, offset);
    }

    @GetMapping("/api/admin/call-logs")
    public Map<String, Object> callLogs(@RequestParam(required = false) String appId,
                                        @RequestParam(required = false) String endpointId,
                                        @RequestParam(required = false) String outcome,
                                        @RequestParam(required = false) String appKeyword,
                                        @RequestParam(required = false) String endpointKeyword,
                                        @RequestParam(required = false) String payloadKeyword,
                                        @RequestParam(required = false) String requestKeyword,
                                        @RequestParam(required = false) String responseKeyword,
                                        @RequestParam(required = false) String startTime,
                                        @RequestParam(required = false) String endTime,
                                        @RequestParam(required = false) String httpStatus,
                                        @RequestParam(required = false) String channel,
                                        @RequestParam(required = false) String requestId,
                                        @RequestParam(required = false) String errorId,
                                        @RequestParam(required = false) String lookup,
                                        @RequestParam(required = false) String before,
                                        @RequestParam(required = false) String limit,
                                        @RequestParam(required = false) String offset) {
        return platform.searchCallLogs(new com.lingye.server.contract.CallLogSearch(appId, endpointId, outcome, appKeyword, endpointKeyword,
                payloadKeyword, requestKeyword, responseKeyword, startTime, endTime, httpStatus, channel, requestId, errorId, lookup, before,
                limit, offset));
    }

    @GetMapping("/api/admin/call-logs/stats")
    public Map<String, Object> callLogStats(@RequestParam(required = false) String startTime, @RequestParam(required = false) String endTime) {
        return platform.callLogStats(startTime, endTime);
    }

    @GetMapping("/api/admin/call-logs/{id}")
    public Map<String, Object> callLog(@PathVariable String id, @RequestParam(required = false) String at,
                                       @RequestParam(defaultValue = "false") boolean full) {
        return platform.getCallLog(id, at, full);
    }

    @GetMapping("/api/datasources")
    public List<Map<String, Object>> listSources() { return platform.listSources(); }

    @PostMapping("/api/datasources")
    public Map<String, Object> createSource(@RequestBody JsonNode body) { return platform.createSource(body); }

    @PostMapping("/api/datasources/test-connection")
    public Map<String, Object> testConnection(@RequestBody JsonNode body) { return platform.testConnection(body); }

    @GetMapping("/api/datasources/{id}")
    public Map<String, Object> getSource(@PathVariable String id) { return platform.getSource(id); }

    @PutMapping("/api/datasources/{id}")
    public Map<String, Object> updateSource(@PathVariable String id, @RequestBody JsonNode body) {
        return platform.updateSource(id, body);
    }

    @PostMapping("/api/datasources/{id}/invalidate")
    public Map<String, Object> invalidate(@PathVariable String id) { return platform.invalidate(id); }

    @PostMapping("/api/datasources/{id}/invalidate-active")
    public Map<String, Object> invalidateActive(@PathVariable String id) { return platform.invalidateActive(id); }

    @GetMapping("/api/datasources/{id}/references")
    public List<Map<String, Object>> references(@PathVariable String id) { return platform.references(id); }

    /** 有引用而未删除时返回 409，正文仍是引用明细。 */
    @DeleteMapping("/api/datasources/{id}")
    public ResponseEntity<Map<String, Object>> deleteSource(@PathVariable String id, @RequestParam(defaultValue = "false") boolean force) {
        Map<String, Object> result = platform.deleteSource(id, force);
        return ResponseEntity.status(Boolean.FALSE.equals(result.get("deleted")) ? 409 : 200).body(result);
    }
}
