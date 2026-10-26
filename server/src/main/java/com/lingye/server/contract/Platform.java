package com.lingye.server.contract;

import com.lingye.server.RuleException;
import com.lingye.server.workflow.WorkflowEngine;
import com.lingye.server.sqlasset.SqlAssetLibrary;
import com.lingye.server.datasource.AuditLog;
import com.lingye.server.datasource.BusinessExecutionSettings;
import com.lingye.server.datasource.SourceAdmission;
import com.lingye.server.engine.ParamBinder;
import com.lingye.server.engine.RequestPath;
import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.PgConnectionTester;
import com.lingye.server.datasource.SecretBox;
import com.lingye.server.idempotency.ExecutionAttempt;
import com.lingye.server.cache.PublishedRouteCache;
import com.lingye.server.cache.PublishedRouteCacheConfig;
import com.lingye.server.cache.PublishedRouteCacheStore;
import com.lingye.server.cache.RedisPublishedRouteCacheStore;
import com.lingye.server.cache.RouteCacheMutationJournal;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.sql.SqlSession;
import com.lingye.server.sql.SqlAnalysis;
import com.lingye.server.sql.ParameterPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 页面实际调用的目录。连接口令只进密文，任何查询视图都不带 password。
 */
public final class Platform implements AutoCloseable {
    static final ZoneId TAIPEI = ZoneId.of("Asia/Taipei");
    static final DateTimeFormatter STAMP = DateTimeFormatter.ISO_OFFSET_DATE_TIME;
    private static final Pattern NAME = Pattern.compile("[\\p{L}\\p{N}_\\-]{1,40}");
    private static final Pattern PATH = Pattern.compile("/[A-Za-z0-9/_\\-]{0,120}");

    /** 写事务上下文：仅主实例在 catalogOperation 内设置，提交或回滚后清空。 */
    private com.lingye.server.store.CatalogRepository.Session catalogSession;
    /** 进程内共享依赖；请求视图与主实例共用同一份。 */
    final PlatformServices services;
    /** 本实例的目录状态；请求视图各有一份，从快照加载。 */
    final CatalogState state = new CatalogState();
    /** 基于本实例目录状态的只读视图。 */
    final EndpointViews views;
    /** 本实例目录状态与根节点之间的读写。 */
    final CatalogStore store;
    /** 数据源管理编排。 */
    final DatasourceAdmin datasources;
    /** 发布、下线与回退编排。 */
    final PublishService publishing;
    /** 应用与接口管理编排。 */
    final EndpointAdmin endpointAdmin;
    /** 执行核心：业务连接、测试执行与业务 Groovy。 */
    final ScriptExecution execution;
    /** 测试、试跑与修订查看编排。 */
    final EndpointTests tests;
    /** 正式调用、调用日志与调用幂等编排。 */
    final InvocationService invocation;
    /** 请求视图专用：指回主实例（调用日志、幂等等归主实例所有）与本次请求开始时刻；主实例上为空。 */
    Platform callOwner;
    long executionStartedNanos;
    private final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
    /** Tests inject a cache without opening Redis. Production leaves this empty. */
    static final ThreadLocal<PublishedRouteCache> routeCacheOverride = new ThreadLocal<>();
    /** 写事务上下文：本次写事务产生的路由缓存变更，提交前交给恢复协调器。 */
    private RouteCacheMutationJournal activeCacheJournal;

    public Platform(Path dataDir, ConnectionTester connections, VersionRegistry versions, SessionOpener sessions) {
        this(dataDir, connections, versions, sessions, null);
    }

    public Platform(Path dataDir, ConnectionTester connections, VersionRegistry versions, SessionOpener sessions, com.lingye.server.store.CatalogRepository repository) {
        this(dataDir, connections, versions, sessions, repository, BusinessExecutionSettings.configured());
    }

    public Platform(Path dataDir, ConnectionTester connections, VersionRegistry versions, SessionOpener sessions, com.lingye.server.store.CatalogRepository repository, BusinessExecutionSettings businessSettings) {
        this(dataDir, connections, versions, sessions, repository, businessSettings,
                com.lingye.server.transform.GroovyHttpClient.Settings.configured());
    }

    public Platform(Path dataDir, ConnectionTester connections, VersionRegistry versions, SessionOpener sessions,
                    com.lingye.server.store.CatalogRepository repository, BusinessExecutionSettings businessSettings,
                    com.lingye.server.transform.GroovyHttpClient.Settings httpSettings) {
        this.services = new PlatformServices();
        this.views = new EndpointViews(services, state);
        this.store = new CatalogStore(services, state, views, this::sourceSnapshot);
        this.datasources = new DatasourceAdmin(this);
        this.publishing = new PublishService(this);
        this.endpointAdmin = new EndpointAdmin(this);
        this.execution = new ScriptExecution(this);
        this.tests = new EndpointTests(this);
        this.invocation = new InvocationService(this);
        services.repository = repository;
        services.businessSettings = businessSettings;
        services.sourceAdmission = new SourceAdmission(businessSettings.admission());
        services.pools = new com.lingye.server.datasource.HikariBusinessDataSourcePool.SimpleRegistry(businessSettings.sourceRevisionCapacity(), businessSettings.testRevisionCapacity());
        if (repository != null) repository.retain();
        com.lingye.server.store.DurableCallLogStore initializedCallLogs = null;
        com.lingye.server.calllog.CallLogDatabase initializedCallLogDatabase = null;
        PublishedRouteCache initializedRouteCache = null;
        com.lingye.server.cache.RouteCacheRecoveryCoordinator initializedRecovery = null;
        com.lingye.server.idempotency.IdempotencyRetention initializedRetention = null;
        com.lingye.server.transform.GroovyHttpClient initializedHttp = null;
        try {
            services.groovyHttp = new com.lingye.server.transform.GroovyHttpClient(httpSettings);
            initializedHttp = services.groovyHttp;
            services.groovyRuntimeId = java.util.UUID.randomUUID().toString();
            Files.createDirectories(dataDir);
            services.dataDir = dataDir;
            services.file = dataDir.resolve("contract-catalog.json");
            services.errorLog = dataDir.resolve("error.log");
            services.callLogMax = callLogMaxFromEnv();
            services.secrets = SecretBox.load(dataDir);
            services.invocationIdempotency = new java.util.concurrent.atomic.AtomicReference<>();
            services.requireIdempotencyKey = com.lingye.server.http.InvocationRequestIdentity.requireWriteKey();
            PublishedRouteCache override = routeCacheOverride.get();
            if (override != null) {
                initializedRouteCache = override;
                services.routeCache = override;
                services.routeRecovery = repository != null && override.enabled()
                        ? new com.lingye.server.cache.RouteCacheRecoveryCoordinator(repository, override) : null;
                initializedRecovery = services.routeRecovery;
            } else {
                PublishedRouteCacheConfig cacheConfig = repository == null ? PublishedRouteCacheConfig.disabled() : PublishedRouteCacheConfig.fromEnvironment();
                PublishedRouteCacheStore cacheStore = cacheConfig.enabled() ? new RedisPublishedRouteCacheStore(cacheConfig) : null;
                initializedRouteCache = new PublishedRouteCache(cacheConfig, services.secrets, services.mapper, cacheStore);
                services.routeCache = initializedRouteCache;
                services.routeRecovery = repository != null && cacheConfig.enabled()
                        ? new com.lingye.server.cache.RouteCacheRecoveryCoordinator(repository, services.routeCache) : null;
                initializedRecovery = services.routeRecovery;
            }
            services.audit = new AuditLog();
            services.connections = connections;
            services.versions = versions;
            services.pooledSessions = sessions == null;
            services.sessions = sessions;
            services.trustedProxies = com.lingye.server.http.TrustedProxies.configured();
            // 启用日志库（LINGYE_CALL_LOG_STORE=postgres）后只写日志库，不再打开 open-calls.jsonl；旧文件原样保留。
            services.callLogDatabase = com.lingye.server.calllog.CallLogDatabase.startIfConfigured(dataDir, services.mapper);
            initializedCallLogDatabase = services.callLogDatabase;
            if (services.callLogDatabase == null) {
                services.callLogs = new com.lingye.server.store.DurableCallLogStore(dataDir, services.callLogMax, callLogRetention());
                initializedCallLogs = services.callLogs;
            }
            services.callLogQueries = services.callLogDatabase == null ? new CallLogQueries(services.callLogs, services.mapper)
                    : new CallLogQueries(services.callLogDatabase, services.mapper);
            if (repository == null) load();
            else try (var transaction = repository.beginRead()) { store.loadRoot(transaction.read()); transaction.commit(); }
            if (services.routeRecovery != null) services.routeRecovery.start();
            services.idempotencyRetention = new com.lingye.server.idempotency.IdempotencyRetention(invocation::existingInvocationIdempotency);
            initializedRetention = services.idempotencyRetention;
            services.idempotencyRetention.start();
        } catch (RuleException e) {
            if (initializedRetention != null) initializedRetention.close();
            try { if (initializedRecovery != null) initializedRecovery.close(); } catch (Exception shutdown) { e.addSuppressed(shutdown); }
            if (initializedHttp != null) initializedHttp.close();
            if (initializedCallLogDatabase != null) initializedCallLogDatabase.close();
            if (initializedCallLogs != null) initializedCallLogs.close();
            try { if (initializedRouteCache != null) initializedRouteCache.close(); } catch (Exception ignored) {}
            if (repository != null) repository.release();
            throw e;
        } catch (Exception e) {
            if (initializedRetention != null) initializedRetention.close();
            try { if (initializedRecovery != null) initializedRecovery.close(); } catch (Exception shutdown) { e.addSuppressed(shutdown); }
            if (initializedHttp != null) initializedHttp.close();
            if (initializedCallLogDatabase != null) initializedCallLogDatabase.close();
            if (initializedCallLogs != null) initializedCallLogs.close();
            try { if (initializedRouteCache != null) initializedRouteCache.close(); } catch (Exception ignored) {}
            if (repository != null) repository.release();
            throw new IllegalStateException("无法打开目录", e);
        }
    }

    /**
     * 请求视图：引用主实例的共享依赖（PlatformServices），从目录快照加载自己的 CatalogState，
     * 并记录主实例与开始时刻。视图上的读与执行只锁视图自身，不与主实例的写事务争用。
     */
    private Platform(Platform owner, ObjectNode root, long started) {
        this.services = owner.services;
        this.views = new EndpointViews(services, state);
        this.store = new CatalogStore(services, state, views, this::sourceSnapshot);
        this.datasources = new DatasourceAdmin(this);
        this.publishing = new PublishService(this);
        this.endpointAdmin = new EndpointAdmin(this);
        this.execution = new ScriptExecution(this);
        this.tests = new EndpointTests(this);
        this.invocation = new InvocationService(this);
        this.callOwner = owner.callOwner == null ? owner : owner.callOwner;
        this.executionStartedNanos = started;
        store.loadRoot(root);
    }

    public static Platform open(Path dataDir) {
        if ("postgres".equalsIgnoreCase(System.getenv("LINGYE_CATALOG_MODE"))) {
            return openPostgres(dataDir, requiredEnv("LINGYE_META_URL"), requiredEnv("LINGYE_META_USER"), requiredEnv("LINGYE_META_PASSWORD"));
        }
        return new Platform(dataDir, new PgConnectionTester(), new VersionRegistry(dataDir.resolve("tested-versions.json")), null);
    }

    public Path dataDirectory() { return services.dataDir; }

    private static String requiredEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException("缺少环境变量 " + name);
        return value;
    }

    public static Platform openPostgres(Path dataDir, String url, String user, String password) {
        return new Platform(dataDir, new PgConnectionTester(), new VersionRegistry(dataDir.resolve("tested-versions.json")), null,
                new com.lingye.server.store.PostgresCatalogRepository(url, user, password));
    }

    @Override public void close() {
        if (callOwner == null && closed.compareAndSet(false, true)) {
            // 先停幂等清理：它用元库连接，必须在仓库释放前退出；关闭本身不抛异常。
            if (services.idempotencyRetention != null) services.idempotencyRetention.close();
            try { if (services.routeRecovery != null) services.routeRecovery.close(); }
            finally {
                try { services.groovyHttp.close(); }
                finally {
                    services.sourceAdmission.close();
                    try { services.pools.closeAll(); }
                    finally {
                        try { if (services.callLogDatabase != null) services.callLogDatabase.close(); }
                        catch (RuntimeException ignored) { /* 未写入数据库的记录留在本地缓冲，下次启动补写 */ }
                        try { if (services.callLogs != null) services.callLogs.close(); }
                        finally { try { services.routeCache.close(); } finally { if (services.repository != null) services.repository.release(); } }
                    }
                }
            }
        }
    }

    <T> T catalogOperation(java.util.function.Supplier<T> action) {
        if (services.repository == null) { synchronized (this) { return action.get(); } }
        synchronized (this) {
        if (catalogSession != null) return action.get();
        RouteCacheMutationJournal journal = new RouteCacheMutationJournal();
        activeCacheJournal = journal;
        T result;
        try (var transaction = services.repository.begin()) {
            catalogSession = transaction;
            store.loadRoot(transaction.read());
            result = action.get();
            if (services.routeRecovery != null) services.routeRecovery.beforeCommit(transaction, journal);
            transaction.commit();
        } catch (RuntimeException e) { throw e; }
        catch (Exception e) { throw new IllegalStateException("无法读取元库", e); }
        finally { catalogSession = null; if (activeCacheJournal == journal) activeCacheJournal = null; }
        applyCacheMutations(result, journal);
        return result;
        }
    }

    /** Business execution uses a detached request snapshot; no metadata lock is held while SQL runs. */
    private <T> T executionOperation(java.util.function.Function<Platform,T> action) {
        if (services.repository == null) return action.apply(this);
        long started = System.nanoTime();
        ObjectNode root;
        try (var transaction = services.repository.beginRead()) {
            root = transaction.read();
            transaction.commit();
        }
        return action.apply(new Platform(this, root, started));
    }

    <T> T catalogRead(java.util.function.Function<Platform,T> action) {
        if (services.repository == null) { synchronized (this) { return action.apply(this); } }
        return executionOperation(action);
    }

    private <T> T invocationOperation(String method, String rawPath, java.util.function.Function<Platform,T> action) {
        if (services.repository == null) return action.apply(this);
        long started = System.nanoTime();
        String path = EndpointRoutePolicy.routingKey(rawPath);
        ObjectNode root = services.routeCache.enabled() ? services.routeCache.resolve(path == null ? "" : path) : loadInvocationRoot(method, path);
        return action.apply(new Platform(this, root, started));
    }

    private ObjectNode loadInvocationRoot(String method, String path) {
        try (var transaction = services.repository.beginRead()) {
            ObjectNode root = transaction.readInvocation(method, path == null ? "" : path);
            transaction.commit();
            return root;
        }
    }

    @SuppressWarnings("unchecked")
    private void applyCacheMutations(Object result, RouteCacheMutationJournal journal) {
        if (!services.routeCache.enabled() || journal == null || journal.isEmpty()) return;
        try {
            PublishedRouteCache.RefreshResult recovered = services.routeRecovery.recoverNow();
            if (!recovered.cacheReady()) throw new IllegalStateException("Cache recovery is pending");
            if (result instanceof Map<?, ?> map) ((Map<Object, Object>) map).put("cacheReady", true);
        } catch (RuntimeException error) {
            if (result instanceof Map<?, ?> map) {
                ((Map<Object, Object>) map).put("cacheReady", false);
                ((Map<Object, Object>) map).put("cacheError", "发布已提交，但接口缓存尚未就绪，请刷新缓存");
            }
            note("route-cache", "mutation", "failed");
        }
    }

    void markCacheRefresh(String path) { if (activeCacheJournal != null) activeCacheJournal.refresh(path); }
    void markCacheInvalidate(String path) { if (activeCacheJournal != null) activeCacheJournal.invalidate(path); }






















    public void configurePublishedCapacity(int capacity) {
        services.sourceAdmission.setPublishedHttpCapacity(capacity);
    }


    /** 实际监听端口，供 callUrl 使用；Web 服务启动后由 PlatformConfiguration 写入。 */
    public void setListenPort(int listenPort) { services.addresses.listenPort(listenPort); }

    /** 发布后展示的 HTTPS 调用地址前缀。空白恢复为端口回退规则。 */
    public void setPublicBaseUrl(String publicBaseUrl) { services.addresses.httpsBaseUrl(publicBaseUrl); }

    /** 启动绑定之后写入。实际端口由 supplier 在生成 callUrl 时读取。 */
    public void configurePublicAccess(com.lingye.server.http.HttpsSettings https, com.lingye.server.http.PublicHttpSettings http,
                                      java.util.function.IntSupplier httpsPort, java.util.function.IntSupplier httpPort) {
        services.addresses.configure(https, http, httpsPort, httpPort);
    }

    /** 管理接口看到的对外协议。 */
    public Map<String, Object> publicTransport() { return services.addresses.publicTransport(); }

    public interface SessionOpener {
        SqlSession open(Source source, SecretBox secrets, int timeoutSec);
    }

    private static int callLogMaxFromEnv() {
        String raw = System.getenv("LINGYE_CALL_LOG_MAX");
        if (raw == null || raw.isBlank()) return 1000;
        try {
            int value = Integer.parseInt(raw.trim());
            return value < 1 ? 1000 : Math.min(value, 100_000);
        } catch (NumberFormatException e) {
            return 1000;
        }
    }

    private static java.time.Duration callLogRetention() {
        String value = System.getenv("LINGYE_CALL_LOG_RETENTION_DAYS");
        if (value == null || value.isBlank()) return java.time.Duration.ZERO;
        try { return java.time.Duration.ofDays(Math.max(0, Math.min(3650, Long.parseLong(value.trim())))); }
        catch (NumberFormatException error) { return java.time.Duration.ZERO; }
    }




    static Map<String, Object> maskParams(Map<String, Object> payload) {
        Object masked = maskValue(payload == null ? Map.of() : payload);
        if (!(masked instanceof Map<?, ?> map)) return new LinkedHashMap<>();
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) out.put(String.valueOf(entry.getKey()), entry.getValue());
        return out;
    }

    static Object maskValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = entry.getKey() == null ? "" : String.valueOf(entry.getKey());
                out.put(key, sensitiveName(key) ? "***" : maskValue(entry.getValue()));
            }
            return out;
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>();
            for (Object item : list) out.add(maskValue(item));
            return out;
        }
        return value;
    }

    private static boolean sensitiveName(String key) {
        String lower = key.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("password") || lower.contains("pwd") || lower.contains("token") || lower.contains("secret");
    }



    private Object openInvokeLocal(String httpMethod, String appCodeAndPath, JsonNode body) { return invocation.openInvoke(httpMethod, appCodeAndPath, body); }

    private Object openInvokeLocal(String httpMethod, String appCodeAndPath, JsonNode body, String clientAddress) { return invocation.openInvoke(httpMethod, appCodeAndPath, body, clientAddress); }

    private Object openInvokeLocal(String httpMethod, String appCodeAndPath, JsonNode body, String clientAddress, String queryString) { return invocation.openInvoke(httpMethod, appCodeAndPath, body, clientAddress, queryString); }

    private Object openInvokeLocal(String httpMethod,String appCodeAndPath,JsonNode body,String clientAddress,String queryString,Map<String,Object> headers) { return invocation.openInvoke(httpMethod, appCodeAndPath, body, clientAddress, queryString, headers); }

    private Object openInvokeLocal(String httpMethod,String appCodeAndPath,JsonNode body,String clientAddress,String queryString,Map<String,Object> headers,String requestId) { return invocation.openInvoke(httpMethod, appCodeAndPath, body, clientAddress, queryString, headers, requestId); }

    private InvocationResponse openHttpLocal(String httpMethod, String rawPath, String rawBody, String clientAddress, String queryString, Map<String, Object> headers, String requestId, com.lingye.server.http.InvocationChannel channel, ExecutionAttempt attempt) { return invocation.openHttp(httpMethod, rawPath, rawBody, clientAddress, queryString, headers, requestId, channel, attempt); }

    private InvocationResponse dispatch(String httpMethod, String requestPath, JsonNode parsed, String rawBody, String clientAddress, String queryString, Map<String, Object> headers, String requestId, com.lingye.server.http.InvocationChannel channel, ExecutionAttempt attempt) { return invocation.dispatch(httpMethod, requestPath, parsed, rawBody, clientAddress, queryString, headers, requestId, channel, attempt); }

    private synchronized boolean transportDenied(com.lingye.server.http.InvocationChannel channel, String httpMethod, String requestPath) { return invocation.transportDenied(channel, httpMethod, requestPath); }

    private InvocationResponse missingInterface() { return invocation.missingInterface(); }

    /** 入口协议与发布协议不符：对外仍是 404，另计入拒绝计数。 */
    private InvocationResponse protocolMismatch(com.lingye.server.http.InvocationChannel lane) {
        invocation.countRejection(lane, "PROTOCOL_MISMATCH", null);
        return invocation.missingInterface();
    }

    /** 在一份新的请求视图上执行（用于幂等重放补记日志时解析当前发布快照）。 */
    <T> T invocationView(String method, String rawPath, java.util.function.Function<Platform, T> action) { return invocationOperation(method, rawPath, action); }

    /** HTTP 过滤器层的拒绝（对外端口的非业务路径 404、并发已满 429）计入拒绝计数；未启用日志库时不计。 */
    public void recordRejection(com.lingye.server.http.InvocationChannel channel, String reason) { invocation.countRejection(channel, reason, null); }

    private Object failureShell(PublishedSnapshot snap, RuleException error) { return invocation.failureShell(snap, error); }

    private synchronized boolean publishedHit(String httpMethod, String rawPath) { return invocation.publishedHit(httpMethod, rawPath); }

    private Object openFailureLocal(String appCodeAndPath, String reason) { return invocation.openFailure(appCodeAndPath, reason); }

    private Object openFailureLocal(String appCodeAndPath, String reason, String errorId) { return invocation.openFailure(appCodeAndPath, reason, errorId); }

    private InvocationResponse idempotentInvocation(String method, String path, String body, String query,
            Map<String, Object> headers, InvocationService.CallContext context, java.util.function.Function<ExecutionAttempt, InvocationResponse> invocation) { return this.invocation.idempotentInvocation(method, path, body, query, headers, context, invocation); }

    private com.lingye.server.idempotency.InvocationIdempotency invocationIdempotency() { return invocation.invocationIdempotency(); }

    void note(String action, String name, String status) {
        String line = action + " " + name + " " + status;
        services.audit.add(line);
        try {
            Files.writeString(services.file.getParent().resolve("audit.log"), line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ignored) {
            // 审计写失败不影响本次请求，也不把口令补进去
        }
    }





    private List<Map<String, Object>> listAppsLocal() { return endpointAdmin.listApps(); }

    private Map<String, Object> getAppLocal(String id) { return endpointAdmin.getApp(id); }

    private Map<String, Object> createAppLocal(JsonNode body) { return endpointAdmin.createApp(body); }

    private synchronized Map<String, Object> updateAppLocal(String id, JsonNode body) { return endpointAdmin.updateApp(id, body); }

    private synchronized void deleteAppLocal(String id) { endpointAdmin.deleteApp(id); }

    private List<Map<String, Object>> listEndpointsLocal(String appId) { return endpointAdmin.listEndpoints(appId); }

    private Map<String, Object> getEndpointLocal(String appId, String id) { return endpointAdmin.getEndpoint(appId, id); }

    private synchronized Map<String, Object> createEndpointLocal(String appId, JsonNode body) { return endpointAdmin.createEndpoint(appId, body); }

    private synchronized Map<String, Object> updateEndpointLocal(String appId, String id, JsonNode body) { return endpointAdmin.updateEndpoint(appId, id, body); }

    private synchronized void deleteEndpointLocal(String appId, String id) { endpointAdmin.deleteEndpoint(appId, id); }


    private List<Map<String, Object>> listSourcesLocal() { return datasources.list(); }
    private Map<String, Object> getSourceLocal(String id) { return datasources.get(id); }
    private List<Map<String, Object>> referencesLocal(String id) { return datasources.references(id); }

    private Map<String, Object> testConnectionLocal(JsonNode body) { return datasources.testConnection(body); }


    private synchronized Map<String, Object> createSourceLocal(JsonNode body) { return datasources.create(body); }

    private synchronized Map<String, Object> updateSourceLocal(String id, JsonNode body) { return datasources.update(id, body); }


    private Map<String, Object> invalidateLocal(String id) { return datasources.invalidate(id); }

    private synchronized Map<String, Object> invalidateActiveLocal(String id) { return datasources.invalidateActive(id); }

    /** 正式调用与选源门禁使用的生效状态。 */
    static String activeStatus(Source source) {
        return source.status;
    }

    private synchronized Map<String, Object> deleteSourceLocal(String id, boolean force) { return datasources.delete(id, force); }







    private Map<String,Object> testEndpointLocal(String appId,String id,JsonNode body) { return tests.testEndpoint(appId, id, body); }

    private Map<String, Object> testEndpointLocal(String appId, String id, JsonNode body,String requestId) { return tests.testEndpoint(appId, id, body, requestId); }

    private List<Map<String, Object>> listRevisionsLocal(String appId, String id) { return tests.listRevisions(appId, id); }

    private Map<String, Object> getRevisionLocal(String appId, String endpointId, String revisionId) { return tests.getRevision(appId, endpointId, revisionId); }

    private Map<String, Object> testRevisionLocal(String appId, String endpointId, String revisionId, JsonNode body, String requestId) { return tests.testRevision(appId, endpointId, revisionId, body, requestId); }


    public SqlAnalysis.Analysis analyzeSql(JsonNode body) {
        SqlAnalysis.Analysis result = SqlAnalysis.analyze(body.path("sql").asString(""), body.path("method").asString("POST"));
        if (body.path("params").isArray()) {
            try { ParameterPolicy.validate(body.path("sql").asString(""), body.path("method").asString("POST"), params(body.path("params"))); }
            catch (RuleException e) {
                List<SqlAnalysis.Diagnostic> diagnostics = new ArrayList<>(result.diagnostics());
                diagnostics.add(new SqlAnalysis.Diagnostic("PARAM_CAST_MISMATCH", "error", e.getMessage(), null, null, e.field));
                return new SqlAnalysis.Analysis(result.parameters(), result.statements(), diagnostics, "invalid");
            }
        }
        return result;
    }






    private synchronized Map<String, Object> publishLocal(String appId, String id) { return publishing.publish(appId, id); }

    private synchronized Map<String, Object> offlineLocal(String appId, String id) { return publishing.offline(appId, id); }

    private synchronized Map<String, Object> rollbackLocal(String appId, String id, JsonNode body) { return publishing.rollback(appId, id, body); }

    private synchronized Map<String, Object> rollbackAndPublishLocal(String appId, String id, JsonNode body) { return publishing.rollbackAndPublish(appId, id, body); }






















    public RuleException classifyUnexpected(Throwable error) {
        Throwable cur = error;
        while (cur != null) {
            String name = cur.getClass().getName();
            String msg = cur.getMessage() == null ? "" : cur.getMessage().toLowerCase();
            if (cur instanceof java.sql.SQLTimeoutException || cur instanceof com.lingye.server.sql.SqlFault fault && fault.kind == com.lingye.server.sql.SqlFault.Kind.TIMEOUT) return ExecutionFaults.timeout();
            if (cur instanceof java.sql.SQLException || name.contains("SQLException") || msg.contains("connection") || msg.contains("连接")) {
                return RuleException.coded(503, "数据库连接失败");
            }
            if (msg.contains("timeout") || msg.contains("timed out") || msg.contains("超时")) {
                return ExecutionFaults.timeout();
            }
            if (name.contains("Json") || msg.contains("json") || msg.contains("转换")) {
                return RuleException.coded(500, "返回结果无法转换");
            }
            cur = cur.getCause();
        }
        return RuleException.coded(500, "服务内部错误");
    }

    public void logError(String errorId, Throwable error) {
        try {
            StringBuilder sb = new StringBuilder();
            sb.append(now()).append(" errorId=").append(errorId == null ? "-" : errorId).append('\n');
            for (Throwable cur = error; cur != null; cur = cur.getCause()) {
                sb.append(cur.getClass().getName()).append(": ").append(cur.getMessage() == null ? "" : cur.getMessage()).append('\n');
                for (StackTraceElement el : cur.getStackTrace()) {
                    sb.append("  at ").append(el).append('\n');
                    if (sb.length() > 8000) break;
                }
                if (sb.length() > 8000) break;
            }
            sb.append('\n');
            Files.writeString(services.errorLog, sb.toString(), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ignored) {
        }
    }




    static String shown(String value, String fallback) { return value == null || value.isBlank() ? fallback : value; }










    static void validateBusinessMode(String mode, String sql, String script) {
        if (com.lingye.server.transform.BusinessGroovy.supports(script)
                && ("workflow".equals(mode) || sql != null && !sql.isBlank()))
            throw RuleException.field("responseScript", "含 import 或 class 的业务脚本请使用仅 Groovy，SQL 编辑框保持为空");
    }


    static boolean pureScript(String mode, String sql, String script) {
        return !"workflow".equals(mode) && (sql == null || sql.isBlank()) && script != null && !script.isBlank()
                && !(com.lingye.server.transform.BusinessGroovy.supports(script)
                    && com.lingye.server.transform.BusinessGroovy.usesDatabase(script));
    }





    static boolean usesHttp(ResponseRenderer.Config config) {
        return config.responseScript() != null && !config.responseScript().isBlank()
                && com.lingye.server.transform.GroovyResponseTransform.requiresHttp(config.responseScript());
    }








    // 参数绑定见 ParamBinder（测试/正式共用，修 S05）

    static Map<String, Object> payload(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) return Map.of();
        if (!node.isObject()) throw RuleException.bad("payload 必须是本次请求的 JSON 对象", "payload");
        Map<String, Object> values = new LinkedHashMap<>();
        node.properties().forEach(entry -> values.put(entry.getKey(), scalar(entry.getValue(), entry.getKey())));
        return values;
    }

    private static Object scalar(JsonNode value, String name) {
        if (value.isNull()) return null;
        if (value.isBoolean()) return value.asBoolean();
        if (value.isIntegralNumber()) return value.bigIntegerValue();
        if (value.isFloatingPointNumber()) return value.decimalValue();
        if (value.isString()) return value.asString();
        if (value.isArray()) {
            List<Object> values = new ArrayList<>();
            for (JsonNode item : value) values.add(scalar(item, name));
            return values;
        }
        if (value.isObject()) {
            Map<String,Object> values = new LinkedHashMap<>();
            value.properties().forEach(entry -> values.put(entry.getKey(), scalar(entry.getValue(),name)));
            return values;
        }
        throw RuleException.bad("参数类型不对：" + name, name);
    }










    /** 缺省或 null 沿用已保存的（新建当成空）。空白存成空字符串，调用时仍走 responseShape。非空原样保存，不改写。 */
    String responseTemplate(JsonNode body, Endpoint current) {
        String fallback = current == null || current.responseTemplate == null ? "" : current.responseTemplate;
        if (!body.has("responseTemplate") || body.path("responseTemplate").isNull()) return fallback;
        JsonNode node = body.path("responseTemplate");
        if (!node.isString()) throw RuleException.bad("返回外壳必须是文本", "responseTemplate");
        String raw = node.asString();
        if (raw.isBlank()) return "";
        services.renderer.validateTemplate(raw);
        return raw;
    }


    private static Object scalarOrNull(JsonNode value, String name) {
        return value.isMissingNode() ? null : scalar(value, name);
    }

    static List<Param> params(JsonNode node) { return params(node, true); }

    static List<Param> params(JsonNode node, boolean validate) {
        if (node.size() > 200) throw RuleException.bad("参数最多 200 个", "params");
        List<Param> params = new ArrayList<>();
        for (JsonNode item : node) {
            String sourceKey = item.path("sourceKey").asString("").trim();
            String name = item.path("name").asString("").trim();
            String type = item.path("type").asString("").trim();
            if (validate && (!name.matches("[A-Za-z_][A-Za-z0-9_]{0,62}") || sourceKey.isBlank())) throw RuleException.bad("参数名必须以英文字母或下划线开头，只含英文字母、数字、下划线，最长 63 字符", name.isBlank() ? "params" : name);
            if (!type.matches("string|integer|number|boolean|null|array|json|jsonb")) throw RuleException.bad("参数类型不对", "params");
            boolean required = item.path("required").asBoolean(false);
            boolean nullable = item.has("nullable") ? item.path("nullable").asBoolean() : !required;
            boolean hasDefault = item.path("hasDefault").asBoolean(false);
            if (hasDefault && !item.has("defaultValue")) throw RuleException.bad("参数默认值未设置：" + name, name);
            if (params.stream().anyMatch(param -> param.name().equals(name))) throw RuleException.bad("参数名重复：" + name, name);
            String requestPath = RequestPath.normalize(item.get("requestPath"), name.isBlank() ? "params" : name);
            Param param = new Param(sourceKey, name, type, required, nullable, hasDefault,
                    scalarOrNull(item.path("defaultValue"), name), item.path("description").asString(""),
                    scalarOrNull(item.path("exampleValue"), name), item.path("itemType").asString(null), requestPath);
            if (validate) ParamBinder.validateDefinition(param);
            params.add(param);
        }
        return List.copyOf(params);
    }














    App requireApp(String id) { return state.requireApp(id); }

    synchronized Source sourceSnapshot(String id) { return DatasourceRules.copy(requireSource(id)); }

    /** Detached authoritative credentials; auxiliary reads never hold the full catalog transaction or monitor. */
    public com.lingye.server.metadata.MetadataSource metadataSource(String id) {
        Source source = services.repository == null ? sourceSnapshot(id) : sourceNode(services.repository.readSource(id));
        if (!"PostgreSQL".equalsIgnoreCase(source.dbType)) throw RuleException.bad("表结构读取只支持 PostgreSQL");
        return new com.lingye.server.metadata.MetadataSource(source.id, source.configVersion,
                source.host, source.port, source.database, source.schema, source.username,
                services.secrets.decrypt(source.passwordCipher), DatasourceRules.parseOptions(source.options));
    }

    private Source requireSource(String id) { return state.requireSource(id); }
    Endpoint requireEndpoint(String appId, String id) { requireApp(appId); return state.endpoints.stream().filter(endpoint -> endpoint.appId.equals(appId) && endpoint.id.equals(id)).findFirst().orElseThrow(() -> RuleException.notFound("接口不存在")); }

    static String requiredName(JsonNode body, String label) { String name = body.path("name").asString("").trim(); if (!NAME.matcher(name).matches()) throw RuleException.bad(label + "只接受 1 到 40 个字母、数字、_、-", "name"); return name; }
    static List<String> strings(Object value) { if (!(value instanceof List<?> list)) return List.of(); return list.stream().map(String::valueOf).toList(); }
    static String now() { return STAMP.format(Instant.now().atZone(TAIPEI)); }
    static String id() { return java.util.UUID.randomUUID().toString(); }

    private void load() throws Exception {
        if (!Files.exists(services.file)) return;
        store.loadRoot((ObjectNode) services.mapper.readTree(Files.readString(services.file)));
    }


    Source sourceNode(JsonNode node) { return DatasourceRules.fromNode(node); }


    synchronized Set<String> livePoolKeys() { return store.livePoolKeys(); }


    void save() {
        try {
            ObjectNode root = store.composeRoot();
            (callOwner == null ? this : callOwner).services.pools.retainKeys(livePoolKeys());
            if (catalogSession != null) catalogSession.save(root);
            else Files.writeString(services.file, services.mapper.writeValueAsString(root));
        } catch (RuleException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("无法保存目录", e);
        }
    }


    /** HTTP-only page: serialize its Iterable items directly; do not convert the whole body to a tree first. */
    public Map<String, Object> listCallLogsStreamed(String appId, String endpointId, String outcome,
            String appKeyword, String endpointKeyword, String payloadKeyword, String requestKeyword, String responseKeyword,
            String startTime, String endTime, String limit, String offset) {
        return services.callLogQueries.logs(appId, endpointId, outcome, appKeyword, endpointKeyword, payloadKeyword, requestKeyword, responseKeyword,
                startTime, endTime, limit, offset, true);
    }

    /** 管理页调用日志查询（含状态码、来源入口、requestId / errorId 与游标），HTTP 直接序列化。 */
    public Map<String, Object> searchCallLogs(CallLogSearch search) { return services.callLogQueries.logs(search, true); }

    /** 调用统计：拒绝计数与大报文接口（日志库模式）。 */
    public Map<String, Object> callLogStats(String startTime, String endTime) { return services.callLogQueries.stats(startTime, endTime); }

    /** 单条调用日志详情（含脱敏报文）。at 为列表返回的调用时间；full 为 false 时大报文只返回前 64 KB。 */
    public Map<String, Object> getCallLog(String id, String at, boolean full) { return services.callLogQueries.detail(id, at, full); }

    /** HTTP-only counterpart of listCalls; the direct API retains detached eager List semantics. */
    public Map<String, Object> listCallsStreamed(String appId, String endpointId, int limit, int offset) {
        return services.callLogQueries.callsStreamed(appId, endpointId, limit, offset);
    }

    public Map<String, Object> listCalls(String appId, String endpointId, int limit, int offset) { return services.callLogQueries.calls(appId, endpointId, limit, offset); }
    public Map<String, Object> listCallLogs(String appId, String endpointId, String outcome, String limit, String offset) {
        return services.callLogQueries.logs(appId, endpointId, outcome, limit, offset);
    }
    public Map<String, Object> listCallLogs(String appId, String endpointId, String outcome, String appKeyword, String endpointKeyword, String payloadKeyword, String startTime, String endTime, String limit, String offset) {
        return services.callLogQueries.logs(appId, endpointId, outcome, appKeyword, endpointKeyword, payloadKeyword, startTime, endTime, limit, offset);
    }
    public Map<String, Object> listCallLogs(String appId, String endpointId, String outcome, String appKeyword, String endpointKeyword, String payloadKeyword, String requestKeyword, String responseKeyword, String startTime, String endTime, String limit, String offset) {
        return services.callLogQueries.logs(appId, endpointId, outcome, appKeyword, endpointKeyword, payloadKeyword, requestKeyword, responseKeyword, startTime, endTime, limit, offset);
    }
    public List<Map<String, Object>> listApps() { return catalogRead(p -> p.listAppsLocal()); }
    public Map<String, Object> getApp(String id) { return catalogRead(p -> p.getAppLocal(id)); }
    public Map<String, Object> createApp(JsonNode body) { return catalogOperation(() -> createAppLocal(body)); }
    public Map<String, Object> updateApp(String id, JsonNode body) { return catalogOperation(() -> updateAppLocal(id, body)); }
    public void deleteApp(String id) { catalogOperation(() -> { deleteAppLocal(id); return null; }); }
    public List<Map<String, Object>> listSources() { return catalogRead(p -> p.listSourcesLocal()); }
    public Map<String, Object> getSource(String id) { return catalogRead(p -> p.getSourceLocal(id)); }
    public List<Map<String, Object>> references(String id) { return catalogRead(p -> p.referencesLocal(id)); }
    public Map<String, Object> testConnection(JsonNode body) { return testConnectionLocal(body); }
    public Map<String, Object> createSource(JsonNode body) { return catalogOperation(() -> createSourceLocal(body)); }
    public Map<String, Object> updateSource(String id, JsonNode body) { return catalogOperation(() -> updateSourceLocal(id, body)); }
    public Map<String, Object> invalidate(String id) { return catalogOperation(() -> invalidateLocal(id)); }
    public Map<String, Object> invalidateActive(String id) { return catalogOperation(() -> invalidateActiveLocal(id)); }
    public Map<String, Object> deleteSource(String id, boolean force) { return catalogOperation(() -> deleteSourceLocal(id, force)); }
    public List<Map<String, Object>> listEndpoints(String appId) { return catalogRead(p -> p.listEndpointsLocal(appId)); }
    public Map<String, Object> getEndpoint(String appId, String id) { return catalogRead(p -> p.getEndpointLocal(appId, id)); }
    public Map<String, Object> createEndpoint(String appId, JsonNode body) { return catalogOperation(() -> createEndpointLocal(appId, body)); }
    public Map<String, Object> updateEndpoint(String appId, String id, JsonNode body) { return catalogOperation(() -> updateEndpointLocal(appId, id, body)); }
    public void deleteEndpoint(String appId, String id) { catalogOperation(() -> { deleteEndpointLocal(appId, id); return null; }); }
    public Map<String, Object> testEndpoint(String appId, String id, JsonNode body) { return executionOperation(request -> request.testEndpointLocal(appId, id, body)); }
    /** Trusted in-process helper; HTTP callers must use the revision-guarded overload. */
    public Map<String, Object> publish(String appId, String id) { return catalogOperation(() -> publishLocal(appId, id)); }
    public Map<String, Object> publish(String appId, String id, JsonNode request) {
        JsonNode expected = request == null ? null : request.get("expectedRevisionId");
        if (expected == null || !expected.isString() || expected.asString().isBlank()) {
            throw RuleException.bad("发布必须提供已测试并确认的 expectedRevisionId", "expectedRevisionId");
        }
        String expectedRevisionId = expected.asString();
        return catalogOperation(() -> {
            synchronized (this) {
                Endpoint current = requireEndpoint(appId, id);
                if (!expectedRevisionId.equals(current.revisionId)) {
                    RuleException error = new RuleException(409,
                            "接口草稿已变化，本次未发布。请重新加载并确认测试版本。",
                            "expectedRevisionId", null, null, null, "PUBLISH_REVISION_CONFLICT");
                    error.details.put("expectedRevisionId", expectedRevisionId);
                    error.details.put("currentRevisionId", current.revisionId);
                    error.details.put("ok", false);
                    error.details.put("blocked", true);
                    error.details.put("blockReasons", List.of(Map.of("code", "PUBLISH_REVISION_CONFLICT", "message", error.getMessage())));
                    throw error;
                }
                return publishLocal(appId, id);
            }
        });
    }
    public Map<String, Object> offline(String appId, String id) { return catalogOperation(() -> offlineLocal(appId, id)); }
    public Map<String, Object> refreshEndpointCache(String appId, String id) {
        if (!services.routeCache.enabled()) throw new RuleException(503, "已发布接口缓存未启用", null, null, null, RuleException.newErrorId(), "ROUTE_CACHE_UNAVAILABLE");
        return catalogRead(current -> {
            Endpoint endpoint = current.requireEndpoint(appId, id);
            String path = current.views.publishedRoutePath(endpoint);
            if (path == null) throw RuleException.bad("接口当前未发布");
            PublishedRouteCache.RefreshResult refreshed = services.routeRecovery.recoverNow();
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("cacheReady", refreshed.cacheReady()); result.put("requestPath", path);
            result.put("message", refreshed.cacheReady() ? "接口缓存已刷新" : "接口缓存同步未完成，将自动恢复");
            if (refreshed.cacheReady()) services.routeCache.metadata(path, endpoint.id).ifPresent(metadata -> {
                result.put("cacheRefreshedAt", metadata.loadedAt());
                result.put("cacheRevisionNumber", metadata.revisionNumber());
            });
            return result;
        });
    }
    public Map<String, Object> refreshPublishedRouteCache() {
        if (!services.routeCache.enabled()) throw new RuleException(503, "已发布接口缓存未启用", null, null, null, RuleException.newErrorId(), "ROUTE_CACHE_UNAVAILABLE");
        PublishedRouteCache.RefreshResult result = services.routeRecovery.recoverNow();
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("cacheReady", result.cacheReady()); response.put("written", result.written());
        response.put("failed", result.failed()); response.put("namespace", result.namespace());
        response.put("message", result.cacheReady() ? "已完成全部接口缓存刷新" : "全量缓存刷新失败");
        return response;
    }
    public Map<String, Object> publishedRouteCacheStatus() { return services.routeCache.status(); }
    public Map<String, Object> rollback(String appId, String id, JsonNode body) { return catalogOperation(() -> rollbackLocal(appId, id, body)); }
    public Map<String, Object> rollbackAndPublish(String appId, String id, JsonNode body) {
        Map<String, Object> result = catalogOperation(() -> rollbackAndPublishLocal(appId, id, body));
        if (Boolean.TRUE.equals(result.get("cacheReady")) && services.routeCache.enabled()) {
            Object path = result.get("requestPath");
            if (path != null) {
                services.routeCache.metadata(String.valueOf(path), id).ifPresent(metadata -> {
                    result.put("cacheRefreshedAt", metadata.loadedAt());
                    result.put("cacheRevisionNumber", metadata.revisionNumber());
                });
            }
        }
        return result;
    }
    public List<Map<String, Object>> listRevisions(String appId, String id) { return catalogRead(p -> p.listRevisionsLocal(appId, id)); }

    /** 只读取已保留快照。当前草稿没有快照时返回 404，不为它临时构造可测试历史。 */
    public Map<String, Object> getRevision(String appId, String endpointId, String revisionId) {
        return catalogRead(p -> p.getRevisionLocal(appId, endpointId, revisionId));
    }

    public Map<String, Object> testRevision(String appId, String endpointId, String revisionId, JsonNode body) {
        return testRevision(appId, endpointId, revisionId, body, null);
    }

    /** 捕获快照后释放目录锁再执行。固定回滚，不写调用日志，也不回写草稿或发布证明。 */
    public Map<String, Object> testRevision(String appId, String endpointId, String revisionId, JsonNode body, String requestId) {
        return executionOperation(request -> request.testRevisionLocal(appId, endpointId, revisionId, body, requestId));
    }
    ArrayNode sqlAssets() { return state.sqlAssets(); }

    private void validateAssetSource(JsonNode body) {
        Source source=requireSource(body.path("datasourceId").asString());
        if(!"connected".equals(source.status))throw RuleException.bad("数据源还没连接成功");
    }
    public List<JsonNode> listSqlAssets(String appId) { return catalogRead(p->{p.requireApp(appId);List<JsonNode> result=new ArrayList<>();for(JsonNode a:p.sqlAssets())if(a.path("appId").asString().equals(appId))result.add(a.deepCopy());return result;}); }
    public JsonNode getSqlAsset(String appId,String id) { return catalogRead(p->{p.requireApp(appId);return SqlAssetLibrary.get(p.sqlAssets(),appId,id).deepCopy();}); }
    public JsonNode createSqlAsset(String appId,JsonNode body) { return catalogOperation(()->{requireApp(appId);validateAssetSource(body);JsonNode asset=SqlAssetLibrary.create(sqlAssets(),appId,body);save();return asset;}); }
    public JsonNode updateSqlAsset(String appId,String id,JsonNode body) { return catalogOperation(()->{requireApp(appId);validateAssetSource(body);JsonNode asset=SqlAssetLibrary.update(sqlAssets(),appId,id,body);save();return asset;}); }
    public JsonNode sqlAssetRevisions(String appId,String id) { return getSqlAsset(appId,id).path("revisions"); }
    private boolean usesAsset(JsonNode workflow,String code) {if(workflow==null)return false;for(JsonNode step:workflow.path("steps"))if(code.equals(step.path("sqlAssetCode").asString()))return true;return false;}
    private List<Map<String,Object>> assetReferences(String appId,String id) {
        String code=SqlAssetLibrary.get(sqlAssets(),appId,id).path("code").asString();List<Map<String,Object>> refs=new ArrayList<>();
        for(Endpoint e:state.endpoints)if(e.appId.equals(appId)){
            if(usesAsset(e.workflow,code))refs.add(Map.of("endpointId",e.id,"name",e.name,"revisionId",e.revisionId,"kind","draft"));
            if(e.publishedSnapshot!=null&&usesAsset(e.publishedSnapshot.workflow,code))refs.add(Map.of("endpointId",e.id,"name",e.name,"revisionId",e.publishedSnapshot.revisionId,"kind","published"));
            for(PublishedSnapshot r:e.revisionHistory)if(usesAsset(r.workflow,code))refs.add(Map.of("endpointId",e.id,"name",e.name,"revisionId",r.revisionId,"kind","history"));
        }return refs;
    }
    public List<Map<String,Object>> sqlAssetReferences(String appId,String id) {return catalogRead(p->p.assetReferences(appId,id));}
    public void deleteSqlAsset(String appId,String id) {catalogOperation(()->{var refs=assetReferences(appId,id);if(!refs.isEmpty())throw RuleException.conflict("SQL 资产仍被接口修订引用",Map.of("references",refs));SqlAssetLibrary.remove(sqlAssets(),appId,id);save();return null;});}
    public Map<String,Object> testSqlAsset(String appId,String id,JsonNode body) {return executionOperation(p->{
        JsonNode a=SqlAssetLibrary.get(p.sqlAssets(),appId,id);JsonNode r=SqlAssetLibrary.resolve(p.sqlAssets(),appId,a.path("code").asString(),body.path("revision").asInt(a.path("latestRevision").asInt()));
        Source source=p.sourceSnapshot(r.path("datasourceId").asString());if(!"connected".equals(source.status))throw RuleException.bad("数据源还没连接成功");
        return p.execution.execute(source,r.path("sql").asString(),"POST",WorkflowEngine.parameters(r.path("params")),payload(body.path("payload")),5,1000,1000,new ResponseRenderer.Config("rows","","0000","成功","9999","失败","structured"));
    });}

    public Map<String,Object> testEndpoint(String appId,String id,JsonNode body,String requestId) {return executionOperation(p->p.testEndpointLocal(appId,id,body,requestId));}
    public Object openInvoke(String method,String path,JsonNode body,String address,String query,Map<String,Object> headers,String requestId) {return invocationOperation(method,"/api/open/"+path,p->p.openInvokeLocal(method,path,body,address,query,headers,requestId));}
    public Object openInvoke(String method,String path,JsonNode body,String address,String query,Map<String,Object> headers) { return invocationOperation(method,"/api/open/"+path,p -> p.openInvokeLocal(method,path,body,address,query,headers)); }
    public Object openInvoke(String httpMethod, String appCodeAndPath, JsonNode body) { return invocationOperation(httpMethod,"/api/open/"+appCodeAndPath,request -> request.openInvokeLocal(httpMethod, appCodeAndPath, body)); }
    public Object openInvoke(String httpMethod, String appCodeAndPath, JsonNode body, String clientAddress) { return invocationOperation(httpMethod,"/api/open/"+appCodeAndPath,request -> request.openInvokeLocal(httpMethod, appCodeAndPath, body, clientAddress)); }
    public Object openInvoke(String httpMethod, String appCodeAndPath, JsonNode body, String clientAddress, String queryString) { return invocationOperation(httpMethod,"/api/open/"+appCodeAndPath,request -> request.openInvokeLocal(httpMethod, appCodeAndPath, body, clientAddress, queryString)); }
    public Object openFailure(String appCodeAndPath, String reason) { return catalogRead(p -> p.openFailureLocal(appCodeAndPath, reason)); }
    public Object openFailure(String appCodeAndPath, String reason, String errorId) { return catalogRead(p -> p.openFailureLocal(appCodeAndPath, reason, errorId)); }
    public InvocationResponse openHttp(String method, String rawPath, String rawBody, String query, Map<String, Object> headers, String address, String requestId) {
        return openHttp(com.lingye.server.http.InvocationChannel.LOCAL, method, rawPath, rawBody, query, headers, address, requestId);
    }
    public InvocationResponse openHttp(com.lingye.server.http.InvocationChannel channel, String method, String rawPath, String rawBody, String query, Map<String, Object> headers, String address, String requestId) {
        com.lingye.server.http.InvocationChannel lane = channel == null ? com.lingye.server.http.InvocationChannel.LOCAL : channel;
        if (lane == com.lingye.server.http.InvocationChannel.LOCAL) {
            return idempotentInvocation(method, rawPath, rawBody, query, headers, new InvocationService.CallContext(lane, address, requestId),
                    attempt -> invocationOperation(method, rawPath, p -> p.openHttpLocal(method, rawPath, rawBody, address, query, headers, requestId, lane, attempt)));
        }
        return rejectionCounted(lane, () -> invocationOperation(method, rawPath, p -> {
            if (p.transportDenied(lane, method, rawPath)) return p.protocolMismatch(lane);
            return p.idempotentInvocation(method, rawPath, rawBody, query, headers, new InvocationService.CallContext(lane, address, requestId),
                    attempt -> p.openHttpLocal(method, rawPath, rawBody, address, query, headers, requestId, lane, attempt));
        }));
    }

    /** 对外端口在进入执行前被拒（例如路由缓存判定接口不存在）：计入拒绝计数后照常抛出。 */
    private InvocationResponse rejectionCounted(com.lingye.server.http.InvocationChannel lane, java.util.function.Supplier<InvocationResponse> call) {
        try { return call.get(); }
        catch (RuleException rejected) {
            invocation.countRejection(lane, rejected.resolvedCode(), null);
            throw rejected;
        }
    }
    public InvocationResponse openPrepared(String method, String rawPath, JsonNode body, String query, Map<String, Object> headers, String address, String requestId) {
        return openPrepared(com.lingye.server.http.InvocationChannel.LOCAL, method, rawPath, body, query, headers, address, requestId);
    }
    public InvocationResponse openPrepared(com.lingye.server.http.InvocationChannel channel, String method, String rawPath, JsonNode body, String query, Map<String, Object> headers, String address, String requestId) {
        com.lingye.server.http.InvocationChannel lane = channel == null ? com.lingye.server.http.InvocationChannel.LOCAL : channel;
        java.util.function.Function<ExecutionAttempt, InvocationResponse> invocation = attempt -> invocationOperation(method, rawPath, p -> {
            try {
                return p.dispatch(method, rawPath, body == null ? p.services.mapper.createObjectNode() : body, null, address, query, headers, requestId, lane, attempt);
            } catch (RuleException e) {
                RuleException err = e.errorId == null ? e.withErrorId() : e;
                Object shell = err.responseShell != null ? err.responseShell : p.failureShell(null, err);
                return new InvocationResponse(err.status, shell);
            }
        });
        if (lane == com.lingye.server.http.InvocationChannel.LOCAL) {
            return idempotentInvocation(method, rawPath, body == null ? "{}" : services.mapper.writeValueAsString(body), query, headers,
                    new InvocationService.CallContext(lane, address, requestId), invocation);
        }
        return rejectionCounted(lane, () -> invocationOperation(method, rawPath, p -> {
            if (p.transportDenied(lane, method, rawPath)) return p.protocolMismatch(lane);
            return p.idempotentInvocation(method, rawPath, body == null ? "{}" : services.mapper.writeValueAsString(body), query, headers,
                    new InvocationService.CallContext(lane, address, requestId),
                    attempt -> {
                        try {
                            return p.dispatch(method, rawPath, body == null ? p.services.mapper.createObjectNode() : body, null, address, query, headers, requestId, lane, attempt);
                        } catch (RuleException e) {
                            RuleException err = e.errorId == null ? e.withErrorId() : e;
                            Object shell = err.responseShell != null ? err.responseShell : p.failureShell(null, err);
                            return new InvocationResponse(err.status, shell);
                        }
                    });
        }));
    }



    /** Read-only status in the existing local management security boundary; never returns response data. */
    public Map<String, Object> invocationStatus(JsonNode request, Map<String, Object> headers) {
        if (request == null || !request.isObject() || !request.path("method").isTextual()
                || !request.path("path").isTextual() || !request.path("key").isTextual())
            throw RuleException.bad("需要 method、path 和 key 字符串");
        String scope = com.lingye.server.http.InvocationRequestIdentity.scope(request.path("method").asString(),
                request.path("path").asString(), headers);
        var status = invocationIdempotency().lookup(scope, request.path("key").asString());
        if (status == null) return Map.of("state", "not_found");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("state", status.state()); result.put("createdAt", status.createdAt());
        result.put("completedAt", status.completedAt()); result.put("httpStatus", status.status());
        result.put("expiresAt", status.expiresAt());
        result.put("automaticRetryAllowed", false);
        return result;
    }

    /**
     * 人工处置一条结果未知（unknown）的幂等记录（管理接口）。调用方头与状态查询相同，用于还原作用域；
     * createdAt 必须是状态查询看到的认领时间。resolution=not_executed：业务确认未发生，删除记录，同键可重新执行；
     * executed：业务确认已发生，改为 completed 并保存一条固定的 409 响应，同键重放该响应，过保留期后照常清理。
     */
    public Map<String, Object> resolveInvocation(JsonNode request, Map<String, Object> headers) {
        return resolveInvocation(request, headers, System.currentTimeMillis());
    }

    /** 测试可指定当前时刻，以覆盖最小处置间隔。 */
    Map<String, Object> resolveInvocation(JsonNode request, Map<String, Object> headers, long nowMillis) {
        if (request == null || !request.isObject() || !request.path("method").isTextual() || !request.path("path").isTextual()
                || !request.path("key").isTextual() || !request.path("createdAt").isIntegralNumber() || !request.path("resolution").isTextual())
            throw RuleException.bad("需要 method、path、key、resolution 字符串和 createdAt 整数");
        String resolution = request.path("resolution").asString();
        if (!"not_executed".equals(resolution) && !"executed".equals(resolution))
            throw RuleException.bad("resolution 只能是 not_executed 或 executed", "resolution");
        String scope = com.lingye.server.http.InvocationRequestIdentity.scope(request.path("method").asString(),
                request.path("path").asString(), headers);
        com.lingye.server.idempotency.InvocationIdempotency.StoredResponse executed = null;
        if ("executed".equals(resolution)) {
            var marker = new RuleException(409, "该请求已人工核对为业务已执行，原响应未保存，请勿重试", null, null, null, null, "IDEMPOTENCY_RESOLVED_EXECUTED");
            executed = new com.lingye.server.idempotency.InvocationIdempotency.StoredResponse(409, services.mapper.writeValueAsString(failureShell(null, marker)));
        }
        var guard = invocation.existingInvocationIdempotency();
        if (guard == null) throw new RuleException(404, "没有该幂等记录", null, null, null, null, "IDEMPOTENCY_NOT_FOUND");
        var status = guard.resolveUnknown(scope, request.path("key").asString(), request.path("createdAt").asLong(), executed, nowMillis);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("resolution", resolution);
        result.put("state", status == null ? "not_found" : status.state());
        if (status != null) {
            result.put("createdAt", status.createdAt()); result.put("completedAt", status.completedAt());
            result.put("httpStatus", status.status()); result.put("expiresAt", status.expiresAt());
        }
        return result;
    }

    /** 在线修改幂等存储的持久化容量（管理接口），所有共享该存储的实例立即生效；之后同步修改各实例环境变量。 */
    public Map<String, Object> reconfigureIdempotency(JsonNode request) {
        if (request == null || !request.isObject() || !request.path("maxRecords").isIntegralNumber()
                || !request.path("maxStoredBytes").isIntegralNumber() || !request.path("maxResponseBytes").isIntegralNumber()
                || !request.path("maxRecords").canConvertToInt() || !request.path("maxResponseBytes").canConvertToInt()
                || !request.path("maxStoredBytes").canConvertToLong())
            throw RuleException.bad("需要 maxRecords、maxStoredBytes、maxResponseBytes 整数");
        var guard = invocation.existingInvocationIdempotency();
        if (guard == null) throw new RuleException(409, "幂等存储尚未建立，直接修改环境变量即可", null, null, null, null, "IDEMPOTENCY_NOT_INITIALIZED");
        var before = guard.reconfigure(new com.lingye.server.idempotency.InvocationIdempotencyStore.CapacityLimits(
                request.path("maxRecords").asInt(), request.path("maxStoredBytes").asLong(), request.path("maxResponseBytes").asInt()));
        Map<String, Object> previous = new LinkedHashMap<>();
        previous.put("maxRecords", before.maxRecords()); previous.put("maxStoredBytes", before.maxStoredBytes());
        previous.put("maxResponseBytes", before.maxResponseBytes());
        Map<String, Object> result = idempotencyStatus();
        result.put("previous", previous);
        return result;
    }

    /** 幂等容量与清理状态（管理接口）。从未有带键调用时不建存储，只返回配置；unknown 记录需人工核对，不会自动删除。 */
    public Map<String, Object> idempotencyStatus() {
        var guard = invocation.existingInvocationIdempotency();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("initialized", guard != null);
        if (guard == null) {
            var limits = com.lingye.server.idempotency.IdempotencyLimits.configured();
            result.put("retentionHours", limits.retentionHours());
            result.put("maxRecords", limits.maxRecords()); result.put("maxStoredBytes", limits.maxStoredBytes());
            result.put("maxResponseBytes", limits.maxResponseBytes());
        } else {
            var capacity = guard.usage();
            result.put("retentionHours", capacity.retentionHours());
            result.put("records", capacity.records()); result.put("maxRecords", capacity.maxRecords());
            result.put("storedBytes", capacity.storedBytes()); result.put("maxStoredBytes", capacity.maxStoredBytes());
            result.put("maxResponseBytes", capacity.maxResponseBytes()); result.put("reservationBytes", capacity.reservationBytes());
            result.put("unknownRecords", capacity.unknownRecords()); result.put("oldestUnknownAt", capacity.oldestUnknownAt());
            result.put("oldestCompletedAt", capacity.oldestCompletedAt());
            var configured = capacity.configured();
            Map<String, Object> config = new LinkedHashMap<>();
            config.put("maxRecords", configured.maxRecords()); config.put("maxStoredBytes", configured.maxStoredBytes());
            config.put("maxResponseBytes", configured.maxResponseBytes());
            result.put("configured", config);
            result.put("configMatchesStore", configured.maxRecords() == capacity.maxRecords()
                    && configured.maxStoredBytes() == capacity.maxStoredBytes() && configured.maxResponseBytes() == capacity.maxResponseBytes());
            // 本实例单响应上限大于存储时，带键调用在执行前被拒绝（503），需调大存储容量或调低本实例配置。
            result.put("keyedCallsAccepted", configured.maxResponseBytes() <= capacity.maxResponseBytes());
        }
        var run = services.idempotencyRetention == null ? null : services.idempotencyRetention.lastRun();
        Map<String, Object> purge = new LinkedHashMap<>();
        purge.put("lastRunAt", run == null ? null : run.at()); purge.put("lastRemoved", run == null ? 0 : run.removed());
        purge.put("removedTotal", run == null ? 0 : run.removedTotal()); purge.put("lastError", run == null ? null : run.error());
        result.put("purge", purge);
        return result;
    }

    /** 测试用：按给定时刻清理一轮过期幂等记录，返回删除条数。 */
    int purgeExpiredIdempotency(long nowMillis) {
        var guard = invocation.existingInvocationIdempotency();
        return guard == null ? 0 : guard.purgeExpired(nowMillis, System.nanoTime() + 60_000_000_000L);
    }
    public boolean hasPublishedRoute(String method, String rawPath) {
        try { return Boolean.TRUE.equals(invocationOperation(method, rawPath, p -> p.publishedHit(method, rawPath))); }
        catch (RuleException error) { throw error; }
        catch (RuntimeException error) {
            RuleException mapped = classifyUnexpected(error);
            logError(mapped.errorId, error);
            throw mapped;
        }
    }

    /** 只在 Java 传输层使用，禁止写进业务响应。 */
    public record InvocationResponse(int status, Object body) {}


}
