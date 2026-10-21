package com.lingye.server.sqlagent;

import com.lingye.server.admin.MetadataController;
import com.lingye.server.contract.Platform;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Collections;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Boot shares MetadataController's existing bounded service, including its cache and connection budget. */
@RestController
public final class SqlAgentController {
    private final SqlAgentService service;
    private final SqlAgentHttp http;
    public SqlAgentController(Platform platform, MetadataController metadata,
            org.springframework.beans.factory.ObjectProvider<SqlAgentSettings> settings) {
        service = new SqlAgentService(settings.getIfAvailable(SqlAgentSettings::configured), SqlAgentService.platformAccess(platform, metadata::tableStructure));
        http = new SqlAgentHttp(service);
    }
    @RequestMapping({"/api/apps/{appId}/sql-agent/drafts/{draftId}/tasks", "/api/apps/{appId}/sql-agent/drafts/{draftId}/tasks/{taskId}", "/api/apps/{appId}/sql-agent/drafts/{draftId}/tasks/{taskId}/{operation}", "/api/sql/agent/status", "/api/apps/{appId}/endpoints/{endpointId}/sql-agent/tasks", "/api/apps/{appId}/endpoints/{endpointId}/sql-agent/tasks/{taskId}", "/api/apps/{appId}/endpoints/{endpointId}/sql-agent/tasks/{taskId}/{operation}"})
    public ResponseEntity<?> handle(HttpServletRequest request) throws IOException {
        LocalRequest local = new LocalRequest(request.getRemoteAddr(), single(request, "Host"), single(request, "Origin"), single(request, "X-SQL-Agent-CSRF"));
        var result = http.handle(request.getMethod(), request.getRequestURI(), local, request.getInputStream());
        return ResponseEntity.status(result.status()).header("Cache-Control", "no-store").body(result.body());
    }
    private static String single(HttpServletRequest request, String name) {
        var values = Collections.list(request.getHeaders(name));
        return values.isEmpty() ? null : values.size() == 1 ? values.getFirst() : "invalid-duplicate-header";
    }
    @PreDestroy public void close() { service.close(); }
}
