package com.lingye.server.contract;

import com.lingye.server.RuleException;
import com.lingye.server.support.RequestIds;
import com.lingye.server.http.HttpsSettings;
import com.lingye.server.http.InvocationChannel;
import com.lingye.server.http.PublicBusinessAccess;
import com.lingye.server.http.PublicHttpSettings;
import com.lingye.server.http.PublicListeners;
import com.lingye.server.http.RequestAdmission;
import com.lingye.server.http.HttpTransport;
import com.lingye.server.http.ResponseIoGuard;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsServer;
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
public final class ContractServer implements AutoCloseable {
    private final Platform platform;
    private final ObjectMapper mapper = new ObjectMapper();
    private HttpServer server;
    private HttpsServer httpsServer;
    private HttpServer publicHttpServer;
    private final HttpsSettings https;
    private final PublicHttpSettings publicHttp;
    private final com.lingye.server.metadata.MetadataService metadata;
    private final com.lingye.server.sqlagent.SqlAgentService sqlAgent;
    private final com.lingye.server.sqlagent.SqlAgentHttp sqlAgentHttp;
    private final com.lingye.server.files.FileResourceLegacyHttp fileHttp;
    private final RequestAdmission admission;
    private final java.util.concurrent.ExecutorService requests;
    private final ResponseIoGuard responseIo;
    private final java.util.concurrent.atomic.AtomicBoolean stopped = new java.util.concurrent.atomic.AtomicBoolean();

    public ContractServer(Platform platform) { this(platform, RequestAdmission.Limits.configured()); }

    public ContractServer(Platform platform, RequestAdmission.Limits limits) {
        this(platform, limits, com.lingye.server.sqlagent.SqlAgentSettings.configured());
    }

    public ContractServer(Platform platform, RequestAdmission.Limits limits, com.lingye.server.sqlagent.SqlAgentSettings settings) {
        this(platform, limits, settings, com.lingye.server.files.FileResourceProperties.configured());
    }

    public ContractServer(Platform platform, RequestAdmission.Limits limits, com.lingye.server.sqlagent.SqlAgentSettings settings,
                          com.lingye.server.files.FileResourceProperties fileProperties) {
        this(platform, limits, settings, fileProperties, HttpsSettings.configured(), PublicHttpSettings.configured());
    }

    public ContractServer(Platform platform, RequestAdmission.Limits limits, com.lingye.server.sqlagent.SqlAgentSettings settings,
                          com.lingye.server.files.FileResourceProperties fileProperties, HttpsSettings https) {
        this(platform, limits, settings, fileProperties, https, PublicHttpSettings.disabled());
    }

    public ContractServer(Platform platform, RequestAdmission.Limits limits, com.lingye.server.sqlagent.SqlAgentSettings settings,
                          com.lingye.server.files.FileResourceProperties fileProperties, HttpsSettings https, PublicHttpSettings publicHttp) {
        this.https = https;
        this.publicHttp = publicHttp == null ? PublicHttpSettings.disabled() : publicHttp;
        platform.configurePublicAccess(https, this.publicHttp, this::httpsBoundPort, this::httpBoundPort);
        var fileService = new com.lingye.server.files.FileResourceService(fileProperties, platform.dataDirectory());
        this.responseIo = new ResponseIoGuard(ResponseIoGuard.Settings.configured());
        this.fileHttp = new com.lingye.server.files.FileResourceLegacyHttp(fileService, responseIo);
        this.platform = platform;
        this.metadata = new com.lingye.server.metadata.MetadataService(platform);
        this.sqlAgent = new com.lingye.server.sqlagent.SqlAgentService(settings,
                com.lingye.server.sqlagent.SqlAgentService.platformAccess(platform, metadata::tableStructure));
        this.sqlAgentHttp = new com.lingye.server.sqlagent.SqlAgentHttp(sqlAgent);
        this.admission = new RequestAdmission(limits);
        platform.configurePublishedCapacity(limits.published());
        this.requests = HttpTransport.executor(limits);
    }

    public int start(int port) throws IOException {
        if (stopped.get()) throw new IllegalStateException("Server already stopped");
        HttpTransport.configureJdk();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.setExecutor(requests);
        server.createContext("/", this::handle);
        server.start();
        int bound = server.getAddress().getPort();
        platform.setListenPort(bound);
        HttpsServer secure = null;
        HttpServer plain = null;
        try {
            PublicListeners.ensureDistinct(bound, https, this.publicHttp);
            if (https.enabled()) {
                secure = HttpsServer.create(new InetSocketAddress(https.bindAddress(), https.port()), 0);
                secure.setExecutor(requests);
                secure.setHttpsConfigurator(https.configurator());
                secure.createContext("/", this::handleHttps);
                secure.start();
                httpsServer = secure;
            }
            if (this.publicHttp.enabled()) {
                plain = HttpServer.create(new InetSocketAddress(this.publicHttp.bindAddress(), this.publicHttp.port()), 0);
                plain.setExecutor(requests);
                plain.createContext("/", this::handlePublicHttp);
                plain.start();
                publicHttpServer = plain;
            }
        } catch (IOException | RuntimeException error) {
            // 对外端口没起来时不能留下已经 start 的本机 HTTP。这里只关套接字，完整清理仍由调用方 stop()。
            if (plain != null) plain.stop(0);
            if (secure != null) secure.stop(0);
            server.stop(0);
            server = null;
            httpsServer = null;
            publicHttpServer = null;
            if (error instanceof IOException io) throw io;
            if (error instanceof IllegalArgumentException invalid) throw invalid;
            throw new IOException("对外监听启动失败", error);
        }
        return bound;
    }

    private int httpsBoundPort() {
        return httpsServer == null ? -1 : httpsServer.getAddress().getPort();
    }

    private int httpBoundPort() {
        return publicHttpServer == null ? -1 : publicHttpServer.getAddress().getPort();
    }

    /** 实际绑定的对外 HTTPS 端口。未启用或尚未启动时失败，供测试读取随机端口。 */
    public int httpsPort() {
        if (httpsServer == null) throw new IllegalStateException("HTTPS 未启用");
        return httpsServer.getAddress().getPort();
    }

    public String httpsUrl() {
        return externalUrl("https", https.bind(), httpsPort());
    }

    /** 实际绑定的对外 HTTP 端口。未启用或尚未启动时失败，供测试读取随机端口。 */
    public int publicHttpPort() {
        if (publicHttpServer == null) throw new IllegalStateException("对外 HTTP 未启用");
        return publicHttpServer.getAddress().getPort();
    }

    public String publicHttpUrl() {
        return externalUrl("http", publicHttp.bind(), publicHttpPort());
    }

    private static String externalUrl(String scheme, String host, int port) {
        if (host.indexOf(':') >= 0 && !host.startsWith("[")) host = "[" + host + "]";
        return scheme + "://" + host + ":" + port;
    }

    public void stop() {
        if (!stopped.compareAndSet(false, true)) return;
        admission.stopAccepting();
        admission.awaitDrained(admission.limits().drainTimeout());
        responseIo.close();
        if (publicHttpServer != null) publicHttpServer.stop(0);
        if (httpsServer != null) httpsServer.stop(0);
        if (server != null) server.stop(0);
        requests.shutdownNow();
        try { requests.awaitTermination(1, java.util.concurrent.TimeUnit.SECONDS); }
        catch (InterruptedException error) { Thread.currentThread().interrupt(); }
        try { sqlAgent.close(); } finally { try { metadata.close(); } finally { platform.close(); } }
    }

    @Override public void close() { stop(); }

    private void handle(HttpExchange exchange) throws IOException {
        RequestAdmission.Lane lane = RequestAdmission.lane(exchange.getRequestMethod(), exchange.getRequestURI().getRawPath());
        try (RequestAdmission.Permit permit = admission.tryAcquire(lane)) {
            if (permit == null) {
                exchange.getResponseHeaders().set("Connection", "close");
                write(exchange, 429, lane.busyBody(), resolveRequestId(exchange), true, true);
                return;
            }
            handleRequest(exchange);
        } finally { exchange.close(); }
    }

    /** 对外端口只接受已发布业务调用。管理、SQL Agent、文件和其它路径都不进入 route()。 */
    private void handleHttps(HttpExchange exchange) throws IOException {
        handlePublic(exchange, InvocationChannel.PUBLIC_HTTPS);
    }

    private void handlePublicHttp(HttpExchange exchange) throws IOException {
        handlePublic(exchange, InvocationChannel.PUBLIC_HTTP);
    }

    private void handlePublic(HttpExchange exchange, InvocationChannel channel) throws IOException {
        RequestAdmission.Lane lane = RequestAdmission.Lane.PUBLISHED;
        try (RequestAdmission.Permit permit = admission.tryAcquire(lane)) {
            if (permit == null) {
                exchange.getResponseHeaders().set("Connection", "close");
                write(exchange, 429, lane.busyBody(), resolveRequestId(exchange), true, true);
                return;
            }
            servePublic(exchange, channel);
        } finally { exchange.close(); }
    }

    private void servePublic(HttpExchange exchange, InvocationChannel channel) throws IOException {
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getRawPath();
        if (path == null || path.isBlank()) path = exchange.getRequestURI().getPath();
        String query = exchange.getRequestURI().getRawQuery();
        String requestId = resolveRequestId(exchange);
        boolean allowed;
        try {
            allowed = PublicBusinessAccess.permitted(method, path, platform);
        } catch (RuleException error) {
            writeRule(exchange, error, requestId);
            return;
        } catch (RuntimeException error) {
            write(exchange, 404, PublicBusinessAccess.notFoundBody(), requestId, true);
            return;
        }
        if (!allowed) {
            // HEAD 不能带内容长度，否则 JDK HttpServer 会告警；状态仍是 404。
            if ("HEAD".equals(method)) {
                exchange.getResponseHeaders().set(RequestIds.HEADER, requestId);
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            write(exchange, 404, PublicBusinessAccess.notFoundBody(), requestId, true);
            return;
        }
        try {
            Map<String, Object> headers = com.lingye.server.http.InvocationRequestIdentity.headers(
                    exchange.getRequestHeaders().keySet(), exchange.getRequestHeaders()::get);
            Platform.InvocationResponse response = platform.openHttp(channel, method, path, read(exchange, false), query, headers, clientAddress(exchange), requestId);
            boolean error = response.status() < 200 || response.status() >= 300;
            write(exchange, response.status(), response.body(), requestId, error);
        } catch (RuleException error) {
            writeRule(exchange, error, requestId);
        } catch (RuntimeException error) {
            RuleException mapped = platform.classifyUnexpected(error);
            platform.logError(mapped.errorId, error);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("message", mapped.getMessage());
            body.put("errorId", mapped.errorId);
            write(exchange, mapped.status, body, requestId, true);
        }
    }

    private void writeRule(HttpExchange exchange, RuleException error, String requestId) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", error.resolvedCode());
        body.put("message", error.getMessage());
        if (error.field != null) body.put("field", error.field);
        if (error.errorId != null) body.put("errorId", error.errorId);
        body.putAll(error.details);
        write(exchange, error.status, body, requestId, true);
    }

    private void handleRequest(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getRawPath();
        if (path == null || path.isBlank()) path = exchange.getRequestURI().getPath();
        String query = exchange.getRequestURI().getRawQuery();
        String requestId = resolveRequestId(exchange);
        if (fileHttp.matches(path)) {
            fileHttp.handle(exchange, requestId);
            return;
        }
        try {
            if (com.lingye.server.sqlagent.SqlAgentHttp.matches(path)) {
                var local = new com.lingye.server.sqlagent.LocalRequest(clientAddress(exchange), singleHeader(exchange, "Host"),
                        singleHeader(exchange, "Origin"), singleHeader(exchange, "X-SQL-Agent-CSRF"));
                var response = sqlAgentHttp.handle(method, path, local, exchange.getRequestBody());
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                if (response.status() == 204) writeEmpty(exchange, requestId);
                else write(exchange, response.status(), response.body(), requestId, true);
                return;
            }
            if ("POST".equals(method) && "/api/admin/invocations/status".equals(path)) {
                var headers = com.lingye.server.http.InvocationRequestIdentity.headers(
                        exchange.getRequestHeaders().keySet(), exchange.getRequestHeaders()::get);
                write(exchange, 200, platform.invocationStatus(readJson(read(exchange)), headers), requestId, true);
                return;
            }
            if (!RequestAdmission.management(path) && java.util.Set.of("GET", "POST", "PUT", "DELETE").contains(method)) {
                Map<String, Object> headers = com.lingye.server.http.InvocationRequestIdentity.headers(
                        exchange.getRequestHeaders().keySet(), exchange.getRequestHeaders()::get);
                Platform.InvocationResponse response = platform.openHttp(method, path, read(exchange, false), query, headers, clientAddress(exchange), requestId);
                boolean error = response.status() < 200 || response.status() >= 300;
                write(exchange, response.status(), response.body(), requestId, error);
                return;
            }
            if ("DELETE".equals(method) && (path.matches("/api/apps/[^/]+") || path.matches("/api/apps/[^/]+/endpoints/[^/]+"))) {
                route(method, path, query, "", requestId);
                writeEmpty(exchange, requestId);
                return;
            }
            Object body = route(method, path, query, read(exchange), requestId);
            int status = body instanceof Map<?, ?> map && Boolean.FALSE.equals(map.get("deleted")) ? 409 : 200;
            boolean callLogs = "GET".equals(method) && "/api/admin/call-logs".equals(path);
            boolean logPage = callLogs || ("GET".equals(method) && path.matches("/api/apps/[^/]+/endpoints/[^/]+/calls"));
            write(exchange, status, body == null ? Map.of() : body, requestId, !callLogs, false, logPage);
        } catch (RuleException e) {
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
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("message", mapped.getMessage());
            body.put("errorId", mapped.errorId);
            write(exchange, mapped.status, body, requestId, true);
        }
    }

    private Object route(String method, String path, String query, String raw, String requestId) {
        JsonNode body = raw == null || raw.isBlank() ? mapper.createObjectNode() : readJson(raw);
        if ("GET".equals(method) && "/api/admin/infra/transport".equals(path)) return platform.publicTransport();
        if ("POST".equals(method) && "/api/sql/tables".equals(path)) {
            if (!body.path("sql").isString()) throw RuleException.bad("sql 必须是字符串", "sql");
            return com.lingye.server.metadata.SqlTableReferences.analyze(body.path("sql").asString());
        }
        if ("GET".equals(method) && path.matches("/api/datasources/[^/]+/tables"))
            return metadata.listTables(seg(path, 3), queryParam(query, "schema"), queryParam(query, "search"), metadataPage(query, "limit", 50), metadataPage(query, "offset", 0), "true".equals(queryParam(query, "refresh")));
        if ("GET".equals(method) && path.matches("/api/datasources/[^/]+/table-structure"))
            return metadata.tableStructure(seg(path, 3), queryParam(query, "schema"), queryParam(query, "name"), "true".equals(queryParam(query, "refresh")));
        if ("GET".equals(method) && "/api/admin/call-logs".equals(path)) {
            return platform.listCallLogsStreamed(queryParam(query, "appId"), queryParam(query, "endpointId"), queryParam(query, "outcome"), queryParam(query, "appKeyword"), queryParam(query, "endpointKeyword"), queryParam(query, "payloadKeyword"), queryParam(query, "requestKeyword"), queryParam(query, "responseKeyword"), queryParam(query, "startTime"), queryParam(query, "endTime"), queryParam(query, "limit"), queryParam(query, "offset"));
        }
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
        if ("POST".equals(method) && path.matches("/api/apps/[^/]+/endpoints/[^/]+/test")) return platform.testEndpoint(seg(path, 3), seg(path, 5), body,requestId);
        if ("POST".equals(method) && path.matches("/api/apps/[^/]+/endpoints/[^/]+/publish")) return platform.publish(seg(path, 3), seg(path, 5), body);
        if ("POST".equals(method) && path.matches("/api/apps/[^/]+/endpoints/[^/]+/offline")) return platform.offline(seg(path, 3), seg(path, 5));
        if ("POST".equals(method) && path.matches("/api/apps/[^/]+/endpoints/[^/]+/cache/refresh")) return platform.refreshEndpointCache(seg(path, 3), seg(path, 5));
        if ("POST".equals(method) && "/api/cache/published/refresh-all".equals(path)) return platform.refreshPublishedRouteCache();
        if ("GET".equals(method) && "/api/cache/published/status".equals(path)) return platform.publishedRouteCacheStatus();
        if ("POST".equals(method) && path.matches("/api/apps/[^/]+/endpoints/[^/]+/rollback-publish")) return platform.rollbackAndPublish(seg(path, 3), seg(path, 5), body);
        if ("POST".equals(method) && path.matches("/api/apps/[^/]+/endpoints/[^/]+/rollback")) return platform.rollback(seg(path, 3), seg(path, 5), body);
        if ("POST".equals(method) && path.matches("/api/datasources/[^/]+/invalidate-active")) return platform.invalidateActive(seg(path, 3));
        if ("GET".equals(method) && path.matches("/api/apps/[^/]+/endpoints/[^/]+/calls")) {
            return platform.listCallsStreamed(seg(path, 3), seg(path, 5), queryInt(query, "limit", 50), queryInt(query, "offset", 0));
        }
        if ("GET".equals(method) && path.matches("/api/apps/[^/]+/endpoints/[^/]+/revisions/[^/]+")) return platform.getRevision(seg(path, 3), seg(path, 5), seg(path, 7));
        if ("POST".equals(method) && path.matches("/api/apps/[^/]+/endpoints/[^/]+/revisions/[^/]+/test")) return platform.testRevision(seg(path, 3), seg(path, 5), seg(path, 7), body, requestId);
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
        throw RuleException.bad("没有这个接口");
    }

    private static String resolveRequestId(HttpExchange exchange) {
        List<String> vals = exchange.getRequestHeaders().get(RequestIds.HEADER);
        String incoming = (vals == null || vals.isEmpty()) ? null : vals.get(0);
        return RequestIds.resolve(incoming);
    }

    private static String singleHeader(HttpExchange exchange, String name) {
        List<String> values = exchange.getRequestHeaders().get(name);
        return values == null || values.isEmpty() ? null : values.size() == 1 ? values.getFirst() : "invalid-duplicate-header";
    }

    private static String clientAddress(HttpExchange exchange) {
        if (exchange == null || exchange.getRemoteAddress() == null || exchange.getRemoteAddress().getAddress() == null) return "";
        return exchange.getRemoteAddress().getAddress().getHostAddress();
    }

    private static String queryParam(String query, String key) {
        if (query == null || query.isBlank()) return null;
        for (String part : query.split("&")) {
            if (part.isEmpty()) continue;
            int eq = part.indexOf('=');
            String name = decodeQuery(eq < 0 ? part : part.substring(0, eq));
            if (!key.equals(name)) continue;
            return eq < 0 ? "" : decodeQuery(part.substring(eq + 1));
        }
        return null;
    }

    private static String decodeQuery(String raw) {
        try {
            return java.net.URLDecoder.decode(raw, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException error) {
            throw RuleException.bad("查询参数无法解析");
        }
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

    private static int metadataPage(String query, String key, int fallback) {
        String value = queryParam(query, key);
        if (value == null || value.isBlank()) return fallback;
        try { return Integer.parseInt(value); }
        catch (NumberFormatException error) { throw RuleException.bad("分页参数必须是整数", key); }
    }

    private static String read(HttpExchange exchange) throws IOException {
        return read(exchange, true);
    }

    private static String read(HttpExchange exchange, boolean enforceLimit) throws IOException {
        try (InputStream input = exchange.getRequestBody()) {
            byte[] bytes = input.readNBytes(1_000_001);
            if (enforceLimit && bytes.length > 1_000_000) throw RuleException.bad("请求过大");
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private void write(HttpExchange exchange, int status, Object body, String requestId, boolean attachBody) throws IOException {
        write(exchange, status, body, requestId, attachBody, false);
    }

    private void write(HttpExchange exchange, int status, Object body, String requestId, boolean attachBody, boolean rejected) throws IOException {
        write(exchange, status, body, requestId, attachBody, rejected, false);
    }

    private void write(HttpExchange exchange, int status, Object body, String requestId, boolean attachBody, boolean rejected, boolean streamed) throws IOException {
        try (var scope = responseIo.scope(() -> abortJdkExchange(exchange))) {
            scope.armWrite();
            boolean headersSent = false;
            try {
                Object out = attachBody ? RequestIds.attach(body, requestId) : body;
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                exchange.getResponseHeaders().set(RequestIds.HEADER, requestId);
                if (streamed) {
                    // Log pages may exceed the heap. Jackson consumes their Iterable one item at a time.
                    exchange.sendResponseHeaders(status, 0);
                    headersSent = true;
                    var target = new java.io.FilterOutputStream(exchange.getResponseBody()) {
                        @Override public void close() throws IOException { flush(); }
                    };
                    mapper.writeValue(scope.output(target), out);
                } else {
                    var bytes = new java.io.ByteArrayOutputStream();
                    mapper.writeValue(scope.output(bytes), out);
                    scope.check();
                    exchange.sendResponseHeaders(status, bytes.size());
                    headersSent = true;
                    bytes.writeTo(scope.output(exchange.getResponseBody()));
                }
                exchange.getResponseBody().flush();
                if (rejected) responseIo.discardRejectedBody(exchange.getRequestBody(), scope);
                exchange.close();
                scope.check();
            } catch (RuntimeException error) {
                if (scope.expired()) throw new IOException("HTTP response I/O deadline exceeded", error);
                if (headersSent) throw new IOException("HTTP response serialization failed after headers", error);
                throw error;
            }
        }
    }

    private static void abortJdkExchange(HttpExchange exchange) {
        // JDK close may drain input even when configureJdk() set drainAmount=0: another server
        // can have cached the process-wide default first. Make any close-time channel read abort.
        boolean interrupted = Thread.currentThread().isInterrupted();
        Thread.currentThread().interrupt();
        try { exchange.close(); }
        finally { if (!interrupted) Thread.interrupted(); }
    }

    private void writeEmpty(HttpExchange exchange, String requestId) throws IOException {
        try (var scope = responseIo.scope(() -> abortJdkExchange(exchange))) {
            scope.armWrite();
            exchange.getResponseHeaders().set(RequestIds.HEADER, requestId);
            exchange.sendResponseHeaders(204, -1);
            scope.check();
        }
    }
}
