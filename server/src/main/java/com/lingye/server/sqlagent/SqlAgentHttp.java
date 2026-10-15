package com.lingye.server.sqlagent;

import com.lingye.server.RuleException;
import java.io.IOException;
import java.io.InputStream;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/** Thin shared HTTP contract for Boot and the existing legacy transport. */
public final class SqlAgentHttp {
    private static final Pattern TASK = Pattern.compile("/api/apps/([A-Za-z0-9_-]{1,128})/endpoints/([A-Za-z0-9_-]{1,128})/sql-agent/tasks(?:/([A-Za-z0-9_-]{1,128})(?:/(cancel|validate))?)?");
    private static final Pattern DRAFT_TASK = Pattern.compile("/api/apps/([A-Za-z0-9_-]{1,128})/sql-agent/drafts/([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})/tasks(?:/([A-Za-z0-9_-]{1,128})(?:/(cancel|validate))?)?");
    public record Response(int status, JsonNode body) {}
    private final SqlAgentService service;
    public SqlAgentHttp(SqlAgentService service) { this.service = service; }
    public static boolean matches(String path) { return "/api/sql/agent/status".equals(path) || TASK.matcher(path).matches() || DRAFT_TASK.matcher(path).matches(); }
    public Response handle(String method, String path, LocalRequest request, InputStream input) throws IOException {
        // Even malformed/disabled calls are checked against the socket/Host/Origin boundary before body parsing.
        service.status(request);
        if ("GET".equals(method) && "/api/sql/agent/status".equals(path)) return new Response(200, service.status(request));
        Matcher matcher = TASK.matcher(path);
        boolean draft = false;
        if (!matcher.matches()) { matcher = DRAFT_TASK.matcher(path); draft = true; }
        if (!matcher.matches()) throw RuleException.notFound("没有这个 SQL Agent 接口");
        String app = matcher.group(1), endpoint = (draft ? "~draft-" : "") + matcher.group(2), id = matcher.group(3), operation = matcher.group(4);
        if ("POST".equals(method) && id == null) return new Response(202, service.create(request, app, endpoint, AgentJson.read(input)));
        if ("GET".equals(method) && id != null && operation == null) return new Response(200, service.get(request, app, endpoint, id));
        if ("POST".equals(method) && id != null && "cancel".equals(operation)) { service.cancel(request, app, endpoint, id); return new Response(204, null); }
        if ("POST".equals(method) && id != null && "validate".equals(operation)) return new Response(200, service.validate(request, app, endpoint, id, AgentJson.read(input)));
        throw RuleException.notFound("没有这个 SQL Agent 接口");
    }
}
