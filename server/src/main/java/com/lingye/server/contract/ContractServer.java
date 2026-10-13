package com.lingye.server.contract;

import com.lingye.server.RuleException;
import com.lingye.server.support.RequestIds;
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

/** 只暴露 tasks/03-fin.md 里的路径。 */
public final class ContractServer {
    private final Platform platform;
    private final ObjectMapper mapper = new ObjectMapper();
    private HttpServer server;

    public ContractServer(Platform platform) { this.platform = platform; }

    public int start(int port) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/", this::handle);
        server.start();
        int bound = server.getAddress().getPort();
        platform.setListenPort(bound);
        return bound;
    }

    public void stop() { if (server != null) server.stop(0); platform.close(); }

    private void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();
        String query = exchange.getRequestURI().getRawQuery();
        String requestId = resolveRequestId(exchange);
        exchange.setAttribute("lingye.requestId",requestId);
        try {
            if ("DELETE".equals(method) && (path.matches("/api/apps/[^/]+") || path.matches("/api/apps/[^/]+/endpoints/[^/]+"))) {
                route(method, path, query, "", exchange);
                writeEmpty(exchange, requestId);
                return;
            }
            Object body = route(method, path, query, read(exchange), exchange);
            boolean open = path.startsWith("/api/open/");
            int status = !open && body instanceof Map<?, ?> map && Boolean.FALSE.equals(map.get("deleted")) ? 409 : 200;
            // 管理成功响应可带 requestId；正式成功只靠响应头，避免污染业务外形
            boolean attachBody = !open;
            write(exchange, status, body == null ? Map.of() : body, requestId, attachBody);
        } catch (RuleException e) {
            if (path.startsWith("/api/open/")) {
                Object wrapped = platform.openFailure(path.substring("/api/open/".length()), e.getMessage(), e.errorId);
                if (wrapped != null) {
                    write(exchange, e.status, wrapped, requestId, true);
                    return;
                }
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("code", e.resolvedCode());
            body.put("message", e.getMessage());
            if (e.field != null) body.put("field", e.field);
            if (e.errorId != null) body.put("errorId", e.errorId);
            body.putAll(e.details);
            write(exchange, e.status, body, requestId, true);
        } catch (RuntimeException e) {
            RuleException mapped = platform.classifyUnexpected(e);
            platform.logError(mapped.errorId, e);
            if (path.startsWith("/api/open/")) {
                Object wrapped = platform.openFailure(path.substring("/api/open/".length()), mapped.getMessage(), mapped.errorId);
                if (wrapped != null) {
                    write(exchange, mapped.status, wrapped, requestId, true);
                    return;
                }
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("message", mapped.getMessage());
            body.put("errorId", mapped.errorId);
            write(exchange, mapped.status, body, requestId, true);
        }
    }

    private Object route(String method, String path, String query, String raw, HttpExchange exchange) {
        JsonNode body = raw == null || raw.isBlank() ? mapper.createObjectNode() : readJson(raw);
        if ("POST".equals(method) && "/api/sql/analyze".equals(path)) return platform.analyzeSql(body);
        if ("GET".equals(method) && "/api/apps".equals(path)) return platform.listApps();
        if ("POST".equals(method) && "/api/apps".equals(path)) return platform.createApp(body);
        if ("GET".equals(method) && path.matches("/api/apps/[^/]+")) return platform.getApp(seg(path, 3));
        if ("PUT".equals(method) && path.matches("/api/apps/[^/]+")) return platform.updateApp(seg(path, 3), body);
        if ("DELETE".equals(method) && path.matches("/api/apps/[^/]+")) { platform.deleteApp(seg(path, 3)); return null; }
        if(path.matches("/api/apps/[^/]+/sql-assets")) {
            if("GET".equals(method))return platform.listSqlAssets(seg(path,3));
            if("POST".equals(method))return platform.createSqlAsset(seg(path,3),body);
        }
        if(path.matches("/api/apps/[^/]+/sql-assets/[^/]+")) {
            if("GET".equals(method))return platform.getSqlAsset(seg(path,3),seg(path,5));
            if("PUT".equals(method))return platform.updateSqlAsset(seg(path,3),seg(path,5),body);
            if("DELETE".equals(method)){platform.deleteSqlAsset(seg(path,3),seg(path,5));return Map.of("deleted",true);}
        }
        if("GET".equals(method)&&path.matches("/api/apps/[^/]+/sql-assets/[^/]+/revisions"))return platform.sqlAssetRevisions(seg(path,3),seg(path,5));
        if("GET".equals(method)&&path.matches("/api/apps/[^/]+/sql-assets/[^/]+/references"))return platform.sqlAssetReferences(seg(path,3),seg(path,5));
        if("POST".equals(method)&&path.matches("/api/apps/[^/]+/sql-assets/[^/]+/test"))return platform.testSqlAsset(seg(path,3),seg(path,5),body);
        if ("GET".equals(method) && path.matches("/api/apps/[^/]+/endpoints")) return platform.listEndpoints(seg(path, 3));
        if ("POST".equals(method) && path.matches("/api/apps/[^/]+/endpoints")) return platform.createEndpoint(seg(path, 3), body);
        if ("POST".equals(method) && path.matches("/api/apps/[^/]+/endpoints/[^/]+/test")) return platform.testEndpoint(seg(path, 3), seg(path, 5), body,(String)exchange.getAttribute("lingye.requestId"));
        if ("POST".equals(method) && path.matches("/api/apps/[^/]+/endpoints/[^/]+/publish")) return platform.publish(seg(path, 3), seg(path, 5), body);
        if ("POST".equals(method) && path.matches("/api/apps/[^/]+/endpoints/[^/]+/offline")) return platform.offline(seg(path, 3), seg(path, 5));
        if ("POST".equals(method) && path.matches("/api/apps/[^/]+/endpoints/[^/]+/rollback")) return platform.rollback(seg(path, 3), seg(path, 5), body);
        if ("POST".equals(method) && path.matches("/api/datasources/[^/]+/invalidate-active")) return platform.invalidateActive(seg(path, 3));
        if ("GET".equals(method) && path.matches("/api/apps/[^/]+/endpoints/[^/]+/calls")) {
            return platform.listCalls(seg(path, 3), seg(path, 5), queryInt(query, "limit", 50), queryInt(query, "offset", 0));
        }
        if ("GET".equals(method) && path.matches("/api/apps/[^/]+/endpoints/[^/]+/revisions")) return platform.listRevisions(seg(path, 3), seg(path, 5));
        if ("GET".equals(method) && path.matches("/api/apps/[^/]+/endpoints/[^/]+")) return platform.getEndpoint(seg(path, 3), seg(path, 5));
        if ("PUT".equals(method) && path.matches("/api/apps/[^/]+/endpoints/[^/]+")) return platform.updateEndpoint(seg(path, 3), seg(path, 5), body);
        if ("DELETE".equals(method) && path.matches("/api/apps/[^/]+/endpoints/[^/]+")) { platform.deleteEndpoint(seg(path, 3), seg(path, 5)); return null; }
        if ("GET".equals(method) && "/api/datasources".equals(path)) return platform.listSources();
        if ("POST".equals(method) && "/api/datasources".equals(path)) return platform.createSource(body);
        if ("POST".equals(method) && "/api/datasources/test-connection".equals(path)) return platform.testConnection(body);
        if ("GET".equals(method) && path.matches("/api/datasources/[^/]+/references")) return platform.references(seg(path, 3));
        if ("POST".equals(method) && path.matches("/api/datasources/[^/]+/invalidate")) return platform.invalidate(seg(path, 3));
        if ("GET".equals(method) && path.matches("/api/datasources/[^/]+")) return platform.getSource(seg(path, 3));
        if ("PUT".equals(method) && path.matches("/api/datasources/[^/]+")) return platform.updateSource(seg(path, 3), body);
        if ("DELETE".equals(method) && path.matches("/api/datasources/[^/]+")) return platform.deleteSource(seg(path, 3), query != null && query.contains("force=true"));
        if (path.startsWith("/api/open/") && ("POST".equals(method) || "GET".equals(method))) {
            Map<String,Object> headers=new java.util.LinkedHashMap<>();exchange.getRequestHeaders().forEach((k,v)->headers.put(k.toLowerCase(java.util.Locale.ROOT),v.isEmpty()?"":v.getFirst()));
            return platform.openInvoke(method, path.substring("/api/open/".length()), body, clientAddress(exchange), query,headers,(String)exchange.getAttribute("lingye.requestId"));
        }
        throw RuleException.bad("没有这个接口");
    }

    private static String resolveRequestId(HttpExchange exchange) {
        List<String> vals = exchange.getRequestHeaders().get(RequestIds.HEADER);
        String incoming = (vals == null || vals.isEmpty()) ? null : vals.get(0);
        return RequestIds.resolve(incoming);
    }

    private static String clientAddress(HttpExchange exchange) {
        if (exchange == null || exchange.getRemoteAddress() == null || exchange.getRemoteAddress().getAddress() == null) return "";
        return exchange.getRemoteAddress().getAddress().getHostAddress();
    }

    private static int queryInt(String query, String key, int fallback) {
        if (query == null || query.isBlank()) return fallback;
        for (String part : query.split("&")) {
            int eq = part.indexOf('=');
            if (eq <= 0) continue;
            if (!key.equals(part.substring(0, eq))) continue;
            try {
                return Integer.parseInt(part.substring(eq + 1));
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    private JsonNode readJson(String raw) {
        try {
            JsonNode node = mapper.readTree(raw);
            if (!node.isObject()) throw RuleException.bad("无法按 JSON 解析");
            return node;
        } catch (RuleException e) {
            throw e;
        } catch (RuntimeException e) {
            throw RuleException.bad("无法按 JSON 解析");
        }
    }

    private static String seg(String path, int index) { return path.split("/")[index]; }

    private static String read(HttpExchange exchange) throws IOException {
        try (InputStream input = exchange.getRequestBody()) {
            byte[] bytes = input.readNBytes(1_000_001);
            if (bytes.length > 1_000_000) throw RuleException.bad("请求过大");
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private void write(HttpExchange exchange, int status, Object body, String requestId, boolean attachBody) throws IOException {
        Object out = attachBody ? RequestIds.attach(body, requestId) : body;
        byte[] bytes = mapper.writeValueAsBytes(out);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set(RequestIds.HEADER, requestId);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static void writeEmpty(HttpExchange exchange, String requestId) throws IOException {
        exchange.getResponseHeaders().set(RequestIds.HEADER, requestId);
        exchange.sendResponseHeaders(204, -1);
        exchange.close();
    }
}
