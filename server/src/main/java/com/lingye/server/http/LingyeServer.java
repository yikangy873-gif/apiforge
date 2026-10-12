package com.lingye.server.http;

import com.lingye.server.RuleException;
import com.lingye.server.api.ApiService;
import com.lingye.server.datasource.DataSourceService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

public final class LingyeServer {
    private final DataSourceService dataSources;
    private final ApiService apis;
    private final ObjectMapper mapper = new ObjectMapper();
    private HttpServer server;

    public LingyeServer(DataSourceService dataSources, ApiService apis) {
        this.dataSources = dataSources;
        this.apis = apis;
    }

    public int start(int port) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/", this::handle);
        server.start();
        return server.getAddress().getPort();
    }

    public void stop() {
        if (server != null) server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            String raw = read(exchange);
            Object body = route(method, path, exchange.getRequestURI().getQuery(), raw);
            write(exchange, 200, body);
        } catch (RuleException e) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ok", false);
            body.put("error", e.getMessage());
            if (e.field != null) body.put("field", e.field);
            if (e.limit != null) body.put("limit", e.limit);
            if (e.outcome != null) body.put("outcome", e.outcome);
            body.putAll(e.details);
            write(exchange, e.status, body);
        } catch (RuntimeException e) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ok", false);
            body.put("error", "处理失败");
            write(exchange, 500, body);
        }
    }

    private Object route(String method, String path, String query, String raw) {
        if (method.equals("GET") && path.equals("/api/health")) return Map.of("ok", true);
        if (method.equals("POST") && path.equals("/api/data-sources/test")) return testSource(raw);
        if (method.equals("POST") && path.equals("/api/data-sources")) return dataSources.create(draft(mapper.readTree(raw), true).draft());
        if (method.equals("GET") && path.equals("/api/data-sources")) return dataSources.list();
        if (method.equals("GET") && path.equals("/api/data-sources/compatibility")) return dataSources.compatibility(major(query));
        if (method.equals("GET") && path.startsWith("/api/data-sources/")) return dataSources.get(id(path));
        if (method.equals("PUT") && path.startsWith("/api/data-sources/")) {
            ParsedDraft parsed = draft(mapper.readTree(raw), false);
            return dataSources.update(id(path), parsed.draft(), parsed.passwordProvided());
        }
        if (method.equals("DELETE") && path.startsWith("/api/data-sources/")) {
            dataSources.delete(id(path));
            return Map.of("ok", true);
        }
        if (method.equals("POST") && path.equals("/api/interfaces")) {
            if (raw == null || raw.isBlank() || mapper.readTree(raw).size() == 0) return apis.createBlank();
            Map<String, Object> created = apis.createBlank();
            return apis.update(String.valueOf(created.get("id")), mapper.readTree(raw));
        }
        if (method.equals("GET") && path.equals("/api/interfaces")) return apis.list();
        if (method.equals("POST") && path.equals("/api/interfaces/parameters")) return apis.parametersFromExample(raw);
        if (method.equals("POST") && path.equals("/api/sql/preview")) {
            JsonNode node = mapper.readTree(raw);
            return apis.preview(node.path("sql").asString(), node.path("method").asString("POST"));
        }
        if (method.equals("GET") && path.startsWith("/api/interfaces/")) return apis.get(id(path));
        if (method.equals("PUT") && path.startsWith("/api/interfaces/")) return apis.update(id(path), mapper.readTree(raw));
        if (method.equals("POST") && path.endsWith("/test") && path.startsWith("/api/interfaces/")) return apis.test(actionId(path), raw);
        if (method.equals("POST") && path.endsWith("/invoke") && path.startsWith("/api/interfaces/")) return apis.invoke(actionId(path), raw);
        if (method.equals("POST") && path.endsWith("/publish") && path.startsWith("/api/interfaces/")) return apis.publish(actionId(path));
        throw RuleException.bad("没有这个接口");
    }

    private Map<String, Object> testSource(String raw) {
        ParsedDraft parsed = draft(mapper.readTree(raw), false);
        String existing = null;
        JsonNode node = mapper.readTree(raw);
        if (node.hasNonNull("id")) existing = node.get("id").asString();
        return dataSources.test(existing, parsed.draft(), parsed.passwordProvided());
    }

    private ParsedDraft draft(JsonNode node, boolean passwordRequired) {
        if (!node.isObject()) throw RuleException.bad("无法按 JSON 解析");
        Map<String, String> options = new LinkedHashMap<>();
        JsonNode optionNode = node.get("options");
        if (optionNode != null && optionNode.isObject()) optionNode.properties().forEach(entry -> options.put(entry.getKey(), entry.getValue().asString()));
        else if (optionNode != null && optionNode.isTextual() && !optionNode.asString().isBlank()) throw RuleException.bad("连接选项必须是 JSON 对象");
        boolean passwordProvided = node.has("password") && !node.get("password").isNull();
        if (passwordRequired && !passwordProvided) throw RuleException.bad("密码不能为空");
        String password = passwordProvided ? node.get("password").asString() : null;
        DataSourceService.Draft draft = new DataSourceService.Draft(
                node.path("name").asString(""),
                node.path("dbType").asString("PostgreSQL"),
                node.path("host").asString(""),
                node.path("port").asInt(5432),
                node.path("database").asString(""),
                node.path("schema").asString("public"),
                node.path("username").asString(""),
                password,
                options);
        return new ParsedDraft(draft, passwordProvided);
    }

    private static int major(String query) {
        if (query == null) throw RuleException.bad("缺少 major");
        for (String part : query.split("&")) {
            if (part.startsWith("major=")) return Integer.parseInt(part.substring(6));
        }
        throw RuleException.bad("缺少 major");
    }

    private static String id(String path) {
        String[] parts = path.split("/");
        return parts[parts.length - 1];
    }

    private static String actionId(String path) {
        String[] parts = path.split("/");
        return parts[parts.length - 2];
    }

    private static String read(HttpExchange exchange) throws IOException {
        try (InputStream input = exchange.getRequestBody()) {
            byte[] bytes = input.readNBytes(1_000_001);
            if (bytes.length > 1_000_000) throw RuleException.bad("请求过大");
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private void write(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = mapper.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private record ParsedDraft(DataSourceService.Draft draft, boolean passwordProvided) {}
}
