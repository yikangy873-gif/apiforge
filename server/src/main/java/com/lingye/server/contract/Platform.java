package com.lingye.server.contract;

import com.lingye.server.RuleException;
import com.lingye.server.workflow.WorkflowEngine;
import com.lingye.server.sqlasset.SqlAssetLibrary;
import com.lingye.server.datasource.AuditLog;
import com.lingye.server.datasource.BusinessExecutionSettings;
import com.lingye.server.datasource.SourceAdmission;
import com.lingye.server.engine.ParamBinder;
import com.lingye.server.engine.RequestPath;
import com.lingye.server.engine.TransactionStatus;
import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.PgConnectionTester;
import com.lingye.server.datasource.PgConnections;
import com.lingye.server.datasource.SecretBox;
import com.lingye.server.idempotency.ExecutionAttempt;
import com.lingye.server.cache.PublishedRouteCache;
import com.lingye.server.cache.PublishedRouteCacheConfig;
import com.lingye.server.cache.PublishedRouteCacheStore;
import com.lingye.server.cache.RedisPublishedRouteCacheStore;
import com.lingye.server.cache.RouteCacheMutationJournal;
import com.lingye.server.datasource.VersionRegistry;
import com.lingye.server.sql.ExecutionReport;
import com.lingye.server.sql.ExecutionDeadline;
import com.lingye.server.sql.ResultSelector;
import com.lingye.server.sql.JdbcSqlSession;
import com.lingye.server.sql.ScriptExecutor;
import com.lingye.server.sql.ScriptPolicy;
import com.lingye.server.sql.SqlSession;
import com.lingye.server.sql.SqlText;
import com.lingye.server.sql.SqlAnalysis;
import com.lingye.server.sql.ParameterPolicy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 页面实际调用的目录。连接口令只进密文，任何查询视图都不带 password。
 */
public final class Platform implements AutoCloseable {
    private static final ZoneId TAIPEI = ZoneId.of("Asia/Taipei");
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ISO_OFFSET_DATE_TIME;
    private static final Pattern NAME = Pattern.compile("[\\p{L}\\p{N}_\\-]{1,40}");
    private static final Pattern PATH = Pattern.compile("/[A-Za-z0-9/_\\-]{0,120}");
    private static final TypeReference<LinkedHashMap<String, Object>> OBJECT_MAP = new TypeReference<>() {};

    private final com.lingye.server.store.CatalogRepository repository;
    private com.lingye.server.store.CatalogRepository.Session catalogSession;
    private ObjectNode catalogExtras;
    private final com.lingye.server.datasource.HikariBusinessDataSourcePool.SimpleRegistry pools;
    private final BusinessExecutionSettings businessSettings;
    private final SourceAdmission sourceAdmission;
    private final Path file;
    private final SecretBox secrets;
    private final AuditLog audit;
    private final ConnectionTester connections;
    private final VersionRegistry versions;
    private final SessionOpener sessions;
    private final boolean pooledSessions;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ResponseRenderer renderer = new ResponseRenderer(mapper);
    private final com.lingye.server.transform.GroovyHttpClient groovyHttp;
    private final String groovyRuntimeId;
    private final List<App> apps = new ArrayList<>();
    private final List<Source> sources = new ArrayList<>();
    private final List<Endpoint> endpoints = new ArrayList<>();
    private final List<Proof> proofs = new ArrayList<>();
    private final Path dataDir;
    private final com.lingye.server.store.DurableCallLogStore callLogs;
    private final Path errorLog;
    private final int callLogMax;
    private int listenPort = 18080;
    /** 对外协议地址。复制出来的调用快照与主平台共用这一份，绑定端口可以在启动后填上。 */
    private PublicAccess publicAccess = new PublicAccess();
    private Platform callOwner;
    private long executionStartedNanos;
    private final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
    /** Tests inject a cache without opening Redis. Production leaves this empty. */
    static final ThreadLocal<PublishedRouteCache> routeCacheOverride = new ThreadLocal<>();
    private final PublishedRouteCache routeCache;
    private final com.lingye.server.cache.RouteCacheRecoveryCoordinator routeRecovery;
    private final java.util.concurrent.atomic.AtomicReference<com.lingye.server.idempotency.InvocationIdempotency> invocationIdempotency;
    private final boolean requireIdempotencyKey;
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
        this.repository = repository;
        this.businessSettings = businessSettings;
        this.sourceAdmission = new SourceAdmission(businessSettings.admission());
        this.pools = new com.lingye.server.datasource.HikariBusinessDataSourcePool.SimpleRegistry(businessSettings.sourceRevisionCapacity(), businessSettings.testRevisionCapacity());
        if (repository != null) repository.retain();
        com.lingye.server.store.DurableCallLogStore initializedCallLogs = null;
        PublishedRouteCache initializedRouteCache = null;
        com.lingye.server.cache.RouteCacheRecoveryCoordinator initializedRecovery = null;
        com.lingye.server.transform.GroovyHttpClient initializedHttp = null;
        try {
            this.groovyHttp = new com.lingye.server.transform.GroovyHttpClient(httpSettings);
            initializedHttp = this.groovyHttp;
            this.groovyRuntimeId = java.util.UUID.randomUUID().toString();
            Files.createDirectories(dataDir);
            this.dataDir = dataDir;
            this.file = dataDir.resolve("contract-catalog.json");
            this.errorLog = dataDir.resolve("error.log");
            this.callLogMax = callLogMaxFromEnv();
            this.secrets = SecretBox.load(dataDir);
            this.invocationIdempotency = new java.util.concurrent.atomic.AtomicReference<>();
            this.requireIdempotencyKey = com.lingye.server.http.InvocationRequestIdentity.requireWriteKey();
            PublishedRouteCache override = routeCacheOverride.get();
            if (override != null) {
                initializedRouteCache = override;
                this.routeCache = override;
                this.routeRecovery = repository != null && override.enabled()
                        ? new com.lingye.server.cache.RouteCacheRecoveryCoordinator(repository, override) : null;
                initializedRecovery = this.routeRecovery;
            } else {
                PublishedRouteCacheConfig cacheConfig = repository == null ? PublishedRouteCacheConfig.disabled() : PublishedRouteCacheConfig.fromEnvironment();
                PublishedRouteCacheStore cacheStore = cacheConfig.enabled() ? new RedisPublishedRouteCacheStore(cacheConfig) : null;
                initializedRouteCache = new PublishedRouteCache(cacheConfig, this.secrets, this.mapper, cacheStore);
                this.routeCache = initializedRouteCache;
                this.routeRecovery = repository != null && cacheConfig.enabled()
                        ? new com.lingye.server.cache.RouteCacheRecoveryCoordinator(repository, this.routeCache) : null;
                initializedRecovery = this.routeRecovery;
            }
            this.audit = new AuditLog();
            this.connections = connections;
            this.versions = versions;
            this.pooledSessions = sessions == null;
            this.sessions = sessions;
            this.callLogs = new com.lingye.server.store.DurableCallLogStore(dataDir, callLogMax, callLogRetention());
            initializedCallLogs = this.callLogs;
            if (repository == null) load();
            else try (var transaction = repository.beginRead()) { loadRoot(transaction.read()); transaction.commit(); }
            if (routeRecovery != null) routeRecovery.start();
        } catch (RuleException e) {
            try { if (initializedRecovery != null) initializedRecovery.close(); } catch (Exception shutdown) { e.addSuppressed(shutdown); }
            if (initializedHttp != null) initializedHttp.close();
            if (initializedCallLogs != null) initializedCallLogs.close();
            try { if (initializedRouteCache != null) initializedRouteCache.close(); } catch (Exception ignored) {}
            if (repository != null) repository.release();
            throw e;
        } catch (Exception e) {
            try { if (initializedRecovery != null) initializedRecovery.close(); } catch (Exception shutdown) { e.addSuppressed(shutdown); }
            if (initializedHttp != null) initializedHttp.close();
            if (initializedCallLogs != null) initializedCallLogs.close();
            try { if (initializedRouteCache != null) initializedRouteCache.close(); } catch (Exception ignored) {}
            if (repository != null) repository.release();
            throw new IllegalStateException("无法打开目录", e);
        }
    }

    /** Lightweight immutable request state; the owner keeps credentials, pools and call-log lifecycle. */
    private Platform(Platform owner, ObjectNode root, long started) {
        this.repository = owner.repository;
        this.groovyHttp = owner.groovyHttp; this.groovyRuntimeId = owner.groovyRuntimeId;
        this.businessSettings = owner.businessSettings; this.sourceAdmission = owner.sourceAdmission; this.pools = owner.pools;
        this.dataDir = owner.dataDir; this.file = owner.file; this.callLogs = owner.callLogs;
        this.errorLog = owner.errorLog; this.callLogMax = owner.callLogMax;
        this.secrets = owner.secrets; this.audit = owner.audit;
        this.routeCache = owner.routeCache;
        this.routeRecovery = owner.routeRecovery;
        this.invocationIdempotency = owner.invocationIdempotency;
        this.requireIdempotencyKey = owner.requireIdempotencyKey;
        this.connections = owner.connections; this.versions = owner.versions; this.sessions = owner.sessions;
        this.pooledSessions = owner.pooledSessions;
        this.listenPort = owner.listenPort; this.publicAccess = owner.publicAccess; this.callOwner = owner.callOwner == null ? owner : owner.callOwner;
        this.executionStartedNanos = started;
        loadRoot(root);
    }

    public static Platform open(Path dataDir) {
        if ("postgres".equalsIgnoreCase(System.getenv("LINGYE_CATALOG_MODE"))) {
            return openPostgres(dataDir, requiredEnv("LINGYE_META_URL"), requiredEnv("LINGYE_META_USER"), requiredEnv("LINGYE_META_PASSWORD"));
        }
        return new Platform(dataDir, new PgConnectionTester(), new VersionRegistry(dataDir.resolve("tested-versions.json")), null);
    }

    public Path dataDirectory() { return dataDir; }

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
            try { if (routeRecovery != null) routeRecovery.close(); }
            finally {
                try { groovyHttp.close(); }
                finally {
                    sourceAdmission.close();
                    try { pools.closeAll(); }
                    finally {
                        try { callLogs.close(); }
                        finally { try { routeCache.close(); } finally { if (repository != null) repository.release(); } }
                    }
                }
            }
        }
    }

    private <T> T catalogOperation(java.util.function.Supplier<T> action) {
        if (repository == null) { synchronized (this) { return action.get(); } }
        synchronized (this) {
        if (catalogSession != null) return action.get();
        RouteCacheMutationJournal journal = new RouteCacheMutationJournal();
        activeCacheJournal = journal;
        T result;
        try (var transaction = repository.begin()) {
            catalogSession = transaction;
            loadRoot(transaction.read());
            result = action.get();
            if (routeRecovery != null) routeRecovery.beforeCommit(transaction, journal);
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
        if (repository == null) return action.apply(this);
        long started = System.nanoTime();
        ObjectNode root;
        try (var transaction = repository.beginRead()) {
            root = transaction.read();
            transaction.commit();
        }
        return action.apply(new Platform(this, root, started));
    }

    private <T> T catalogRead(java.util.function.Function<Platform,T> action) {
        if (repository == null) { synchronized (this) { return action.apply(this); } }
        return executionOperation(action);
    }

    private <T> T invocationOperation(String method, String rawPath, java.util.function.Function<Platform,T> action) {
        if (repository == null) return action.apply(this);
        long started = System.nanoTime();
        String path = EndpointRoutePolicy.routingKey(rawPath);
        ObjectNode root = routeCache.enabled() ? routeCache.resolve(path == null ? "" : path) : loadInvocationRoot(method, path);
        return action.apply(new Platform(this, root, started));
    }

    private ObjectNode loadInvocationRoot(String method, String path) {
        try (var transaction = repository.beginRead()) {
            ObjectNode root = transaction.readInvocation(method, path == null ? "" : path);
            transaction.commit();
            return root;
        }
    }

    @SuppressWarnings("unchecked")
    private void applyCacheMutations(Object result, RouteCacheMutationJournal journal) {
        if (!routeCache.enabled() || journal == null || journal.isEmpty()) return;
        try {
            PublishedRouteCache.RefreshResult recovered = routeRecovery.recoverNow();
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

    private void markCacheRefresh(String path) { if (activeCacheJournal != null) activeCacheJournal.refresh(path); }
    private void markCacheInvalidate(String path) { if (activeCacheJournal != null) activeCacheJournal.invalidate(path); }

    private long operationDeadline(int timeoutSec) {
        return (executionStartedNanos == 0 ? System.nanoTime() : executionStartedNanos) + timeoutSec * 1_000_000_000L;
    }

    private SqlSession openSession(Source source, int timeoutSec, long deadline) {
        return openSession(source, timeoutSec, deadline, SourceAdmission.Kind.TEST);
    }

    /** Admission stays outside the marker. begin and execute are the first JDBC side effects. */
    private SqlSession publishedSession(Source source, int timeoutSec, long deadline, ExecutionAttempt attempt) {
        SqlSession session = openSession(source, timeoutSec, deadline, SourceAdmission.Kind.PUBLISHED);
        return attempt == null ? session : marking(session, attempt);
    }

    private static SqlSession marking(SqlSession session, ExecutionAttempt attempt) {
        return new SqlSession() {
            @Override public void setResponseEncoding(String encoding) { session.setResponseEncoding(encoding); }
            @Override public void setDeadlineNanos(long deadlineNanos) { session.setDeadlineNanos(deadlineNanos); }
            @Override public void begin(int timeoutSeconds) { attempt.markStarted(); session.begin(timeoutSeconds); }
            @Override public SqlSession.QueryResult execute(String sql, List<Object> params, int timeoutSeconds, int maxRows) {
                attempt.markStarted();
                return session.execute(sql, params, timeoutSeconds, maxRows);
            }
            @Override public void commit() { session.commit(); }
            @Override public boolean rollback() { return session.rollback(); }
            @Override public void close() { session.close(); }
        };
    }

    private SqlSession openSession(Source source, int timeoutSec, long deadline, SourceAdmission.Kind kind) {
        return sourceAdmission.open(source.id, kind, deadline, () -> {
            int remaining;
            try { remaining = ExecutionDeadline.remainingSeconds(deadline); }
            catch (com.lingye.server.sql.SqlFault error) { throw executionTimeout(); }
            if (!pooledSessions) return sessions.open(source, secrets, remaining);
            Platform owner = callOwner == null ? this : callOwner;
            return owner.openPooled(source, deadline, !livePoolKeys().contains(source.id + "@" + source.configVersion), kind);
        });
    }

    public void configurePublishedCapacity(int capacity) {
        sourceAdmission.setPublishedHttpCapacity(capacity);
    }

    private static RuleException executionTimeout() {
        return new RuleException(504, "超过总执行超时", null, "超时", null, RuleException.newErrorId(), "TIMEOUT");
    }

    private SqlSession openPooled(Source source, long deadline, boolean temporary, SourceAdmission.Kind kind) {
        String password = secrets.decrypt(source.passwordCipher);
        try {
            PgConnections.requireSafe(source.host, source.port, source.database, source.schema, source.username);
            boolean temporaryTest = temporary && kind == SourceAdmission.Kind.TEST;
            var config = new com.lingye.server.datasource.BusinessDataSourcePool.PoolConfig(
                PgConnections.jdbcUrl(source.host, source.port, source.database, parseOptions(source.options)),
                source.username, password, source.schema,
                kind == SourceAdmission.Kind.TEST ? (temporaryTest ? 1 : businessSettings.testPoolSize()) : businessSettings.maximumPoolSize(),
                kind == SourceAdmission.Kind.TEST ? 0 : businessSettings.minimumIdle(), businessSettings.connectionWaitMs());
            String key = source.id + "@" + source.configVersion + (kind == SourceAdmission.Kind.TEST ? "#test" : "");
            // Each historical session retires its pool immediately after borrowing. A
            // unique single-connection pool prevents concurrent trials sharing that window.
            if (temporaryTest) key += ":" + java.util.UUID.randomUUID();
            long connectionDeadline = Math.min(deadline, System.nanoTime() + businessSettings.connectionWaitMs() * 1_000_000L);
            try {
                while (true) {
                    if (Thread.currentThread().isInterrupted() || connectionDeadline - System.nanoTime() <= 0)
                        throw new java.sql.SQLTimeoutException("等待业务连接超时或取消，尚未开始事务", "57014");
                    try {
                        return new JdbcSqlSession(pools.getOrCreate(source.id, key, config, kind, connectionDeadline).borrow(connectionDeadline), source.schema);
                    } catch (com.lingye.server.datasource.PoolRetiredException retired) {
                        // Idle cache eviction may race with the lookup. No connection was
                        // acquired and no SQL began; retry only within the original deadline.
                    }
                }
            }
            finally { if (temporary) pools.evict(key); }
        } catch (RuleException error) {
            throw error;
        } catch (java.sql.SQLTimeoutException e) {
            throw executionTimeout();
        } catch (Exception e) {
            throw RuleException.coded(503, "数据库连接失败：" + PgConnections.redact(e.getMessage(), password));
        }
    }

    /** 实际监听端口，供 callUrl 使用；Web 服务启动后由 PlatformConfiguration 写入。 */
    public void setListenPort(int listenPort) {
        this.listenPort = listenPort;
    }

    /** 发布后展示的 HTTPS 调用地址前缀。空白恢复为端口回退规则。 */
    public void setPublicBaseUrl(String publicBaseUrl) {
        publicAccess.httpsBaseUrl = publicBaseUrl == null || publicBaseUrl.isBlank() ? null : publicBaseUrl;
    }

    /** 启动绑定之后写入。实际端口由 supplier 在生成 callUrl 时读取。 */
    public void configurePublicAccess(com.lingye.server.http.HttpsSettings https, com.lingye.server.http.PublicHttpSettings http,
                                      java.util.function.IntSupplier httpsPort, java.util.function.IntSupplier httpPort) {
        publicAccess.httpsBaseUrl = https == null ? null : https.publicBaseUrl();
        publicAccess.httpsEnabled = https != null && https.enabled();
        publicAccess.httpsPort = httpsPort == null ? () -> -1 : httpsPort;
        publicAccess.httpEnabled = http != null && http.enabled();
        publicAccess.httpBaseUrl = publicAccess.httpEnabled && http != null ? http.publicBaseUrl() : null;
        publicAccess.httpPort = httpPort == null ? () -> -1 : httpPort;
    }

    /** 管理接口看到的对外协议。未启用且未配置前缀时 baseUrl 为 null，不回落到本机地址。 */
    public Map<String, Object> publicTransport() {
        Map<String, Object> https = new LinkedHashMap<>();
        https.put("enabled", publicAccess.httpsEnabled);
        https.put("port", advertisedPort(publicAccess.httpsEnabled, publicAccess.httpsPort));
        https.put("baseUrl", advertisedBase(true));
        Map<String, Object> http = new LinkedHashMap<>();
        http.put("enabled", publicAccess.httpEnabled);
        http.put("port", advertisedPort(publicAccess.httpEnabled, publicAccess.httpPort));
        http.put("baseUrl", advertisedBase(false));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("https", https);
        body.put("http", http);
        return body;
    }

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

    private void recordOpenCall(CallHit hit, String clientAddress, Map<String, Object> requestParams, String outcome, String resultCode, int httpStatus, long durationMs, Integer rowCount, String errorMessage, String errorId, String requestId, Object responseBody, com.lingye.server.store.DurableCallLogStore.Reservation reservation) {
        if (hit == null || !hit.recordable) return;
        if (callOwner != null) {
            callOwner.recordOpenCall(hit, clientAddress, requestParams, outcome, resultCode, httpStatus, durationMs, rowCount, errorMessage, errorId, requestId, responseBody, reservation);
            return;
        }
        Map<String, Object> row = openCallRow(hit, clientAddress, requestParams, outcome, resultCode, httpStatus, durationMs, rowCount, errorMessage, errorId, requestId, responseBody);
        callLogs.append(row, reservation);
    }

    private Map<String, Object> openCallRow(CallHit hit, String clientAddress, Map<String, Object> requestParams, String outcome, String resultCode, int httpStatus, long durationMs, Integer rowCount, String errorMessage, String errorId, String requestId, Object responseBody) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id());
        row.put("at", now());
        row.put("appId", hit.appId);
        row.put("appCode", hit.appCode);
        row.put("appName", hit.appName);
        row.put("endpointId", hit.endpointId);
        row.put("endpointName", hit.endpointName);
        row.put("method", hit.method);
        row.put("path", hit.path);
        row.put("revisionId", hit.revisionId);
        row.put("revisionNumber", hit.revisionNumber);
        row.put("clientAddress", clientAddress == null ? "" : clientAddress);
        row.put("requestParams", maskParams(requestParams));
        row.put("outcome", outcome);
        row.put("resultCode", resultCode);
        row.put("httpStatus", httpStatus);
        row.put("durationMs", durationMs);
        row.put("rowCount", rowCount);
        row.put("errorMessage", errorMessage);
        row.put("errorId", errorId);
        row.put("requestId", com.lingye.server.support.RequestIds.resolve(requestId));
        row.put("test", false);
        row.put("source", "published");
        // JSON nodes and ordinary maps must pass through the same recursive masking before disk.
        // A captured JSON null is distinct from an older record without a responseBody field.
        row.put("responseBody", maskValue(mapper.convertValue(responseBody, Object.class)));
        return row;
    }

    private com.lingye.server.store.DurableCallLogStore.Reservation reserveOpenCall(CallHit hit, String clientAddress, Map<String, Object> requestParams, String requestId) {
        PublishedSnapshot snap = hit.snap;
        String success = shown(snap.successCode, "0000");
        String failure = shown(snap.failureCode, "9999");
        String fallback = mapper.writeValueAsBytes(success).length >= mapper.writeValueAsBytes(failure).length ? success : failure;
        Map<String, Object> skeleton = openCallRow(hit, clientAddress, requestParams, "unknown", fallback, 500,
                Long.MAX_VALUE, Integer.MAX_VALUE, null, "00000000000000000000000000000000", requestId, null);
        long allowance;
        // Masking a shortest sensitive key (pwd) can grow its one-byte value by four
        // bytes, at most half the original JSON size. Existing Map/List code extraction
        // adds at most one space per list element, also at most half its JSON size.
        // Reserve 1.5 responses for each copy, plus bounded diagnostic/envelope slack.
        try { allowance = Math.addExact(Math.multiplyExact(3, ResponseBudget.configured().maxBytes()), 64L * 1024); }
        catch (ArithmeticException tooLarge) { allowance = Long.MAX_VALUE; }
        var reservation = callLogs.reserve(skeleton, allowance);
        if (reservation == null) throw new RuleException(429, "调用日志繁忙，请稍后重试", null, null, null, null, "CALL_LOG_BUSY");
        return reservation;
    }

    private Map<String, Object> listCallsLocal(String appId, String endpointId, int limit, int offset) {
        int safeLimit = limit < 1 ? 50 : Math.min(limit, 200);
        int safeOffset = Math.max(0, offset);
        return pageCalls(selectCalls(appId, endpointId, ""), safeLimit, safeOffset, false);
    }

    private Map<String, Object> listCallLogsLocal(String appId, String endpointId, String outcome, String limitRaw, String offsetRaw) {
        return listCallLogsLocal(appId, endpointId, outcome, null, null, null, null, null, null, null, limitRaw, offsetRaw);
    }

    private Map<String, Object> listCallLogsLocal(String appId, String endpointId, String outcome,
                                                  String appKeyword, String endpointKeyword, String payloadKeyword,
                                                  String startTime, String endTime,
                                                  String limitRaw, String offsetRaw) {
        return listCallLogsLocal(appId, endpointId, outcome, appKeyword, endpointKeyword, payloadKeyword, null, null, startTime, endTime, limitRaw, offsetRaw);
    }

    private Map<String, Object> listCallLogsLocal(String appId, String endpointId, String outcome,
                                                  String appKeyword, String endpointKeyword, String payloadKeyword,
                                                  String requestKeyword, String responseKeyword,
                                                  String startTime, String endTime,
                                                  String limitRaw, String offsetRaw) {
        return listCallLogsLocal(appId, endpointId, outcome, appKeyword, endpointKeyword, payloadKeyword, requestKeyword, responseKeyword,
                startTime, endTime, limitRaw, offsetRaw, false);
    }

    private Map<String, Object> listCallLogsLocal(String appId, String endpointId, String outcome,
                                                  String appKeyword, String endpointKeyword, String payloadKeyword,
                                                  String requestKeyword, String responseKeyword, String startTime, String endTime,
                                                  String limitRaw, String offsetRaw, boolean streamed) {
        String outcomeFilter = filterText(outcome);
        if (!outcomeFilter.isEmpty() && !"success".equals(outcomeFilter) && !"failed".equals(outcomeFilter) && !"unknown".equals(outcomeFilter)) {
            throw RuleException.bad("结果只能是 success、failed 或 unknown", "outcome");
        }
        int limit = queryBound(limitRaw, "limit", 50, true);
        int offset = queryBound(offsetRaw, "offset", 0, false);
        return pageCalls(selectCalls(
                filterText(appId),
                filterText(endpointId),
                outcomeFilter,
                filterText(appKeyword),
                filterText(endpointKeyword),
                filterText(payloadKeyword),
                filterText(requestKeyword),
                filterText(responseKeyword),
                filterText(startTime),
                filterText(endTime)), limit, offset, true, streamed);
    }

    private java.util.function.Predicate<Map<String, Object>> selectCalls(String appId, String endpointId, String outcome) {
        return selectCalls(appId, endpointId, outcome, "", "", "", "", "", "", "");
    }

    private java.util.function.Predicate<Map<String, Object>> selectCalls(String appId, String endpointId, String outcome,
                                                  String appKeyword, String endpointKeyword, String payloadKeyword,
                                                  String requestKeyword, String responseKeyword,
                                                  String startTime, String endTime) {
        String appFilter = filterText(appId);
        String endpointFilter = filterText(endpointId);
        String outcomeFilter = filterText(outcome);
        String appKw = filterText(appKeyword).toLowerCase(java.util.Locale.ROOT);
        String epKw = filterText(endpointKeyword).toLowerCase(java.util.Locale.ROOT);
        String payloadKw = filterText(payloadKeyword).toLowerCase(java.util.Locale.ROOT);
        String reqKw = filterText(requestKeyword).toLowerCase(java.util.Locale.ROOT);
        String respKw = filterText(responseKeyword).toLowerCase(java.util.Locale.ROOT);
        String startRaw = filterText(startTime);
        String endRaw = filterText(endTime);
        Instant startInstant = parseCallTimeBound(startRaw, false);
        Instant endInstant = parseCallTimeBound(endRaw, true);

        return row -> {
            if (!confirmableCall(row)) return false;
            if (!appFilter.isEmpty() && !appFilter.equals(String.valueOf(row.get("appId")))) return false;
            if (!endpointFilter.isEmpty() && !endpointFilter.equals(String.valueOf(row.get("endpointId")))) return false;
            if (!outcomeFilter.isEmpty() && !outcomeFilter.equals(String.valueOf(row.get("outcome")))) return false;
            if ((!startRaw.isEmpty() || !endRaw.isEmpty()) && !matchesCallTime(row.get("at"), startRaw, startInstant, endRaw, endInstant)) return false;
            if (!appKw.isEmpty() && !matchesAnyField(appKw, row.get("appName"), row.get("appCode"), row.get("appId"))) return false;
            if (!epKw.isEmpty() && !matchesAnyField(epKw, row.get("endpointName"), row.get("path"), row.get("method"), row.get("endpointId"))) return false;
            if (!payloadKw.isEmpty() && !matchesPayload(row, payloadKw)) return false;
            if (!reqKw.isEmpty() && !matchesRequestPayload(row, reqKw)) return false;
            if (!respKw.isEmpty() && !matchesResponsePayload(row, respKw)) return false;
            return true;
        };
    }

    private static boolean matchesAnyField(String keywordLower, Object... values) {
        for (Object val : values) {
            if (val == null) continue;
            if (String.valueOf(val).toLowerCase(java.util.Locale.ROOT).contains(keywordLower)) return true;
        }
        return false;
    }

    private boolean matchesRequestPayload(Map<String, Object> row, String keywordLower) {
        Object maskedParams = maskValue(row.get("requestParams") == null ? Map.of() : row.get("requestParams"));
        return containsInPayloadValue(maskedParams, keywordLower);
    }

    private boolean matchesResponsePayload(Map<String, Object> row, String keywordLower) {
        if (row.containsKey("responseBody")) {
            Object maskedResponse = maskValue(row.get("responseBody"));
            if (containsInPayloadValue(maskedResponse, keywordLower)) return true;
        }
        return matchesAnyField(keywordLower, row.get("errorMessage"), row.get("resultCode"), row.get("requestId"), row.get("errorId"));
    }

    private boolean matchesPayload(Map<String, Object> row, String keywordLower) {
        return matchesRequestPayload(row, keywordLower) || matchesResponsePayload(row, keywordLower);
    }

    private boolean containsInPayloadValue(Object maskedValue, String keywordLower) {
        if (maskedValue == null) {
            return "null".contains(keywordLower);
        }
        if (maskedValue instanceof String s && s.toLowerCase(java.util.Locale.ROOT).contains(keywordLower)) {
            return true;
        }
        try {
            String serialized = mapper.writeValueAsString(maskedValue);
            if (serialized != null && serialized.toLowerCase(java.util.Locale.ROOT).contains(keywordLower)) {
                return true;
            }
        } catch (Exception ignored) {
        }
        return String.valueOf(maskedValue).toLowerCase(java.util.Locale.ROOT).contains(keywordLower);
    }

    private static Instant parseCallTimeBound(String raw, boolean isEnd) {
        if (raw == null || raw.isBlank()) return null;
        String text = raw.trim();
        try {
            return java.time.OffsetDateTime.parse(text).toInstant();
        } catch (Exception ignored) {
        }
        try {
            return Instant.parse(text);
        } catch (Exception ignored) {
        }
        String normalized = text.replace(' ', 'T');
        try {
            if (normalized.matches("\\d{4}-\\d{2}-\\d{2}")) {
                java.time.LocalDate date = java.time.LocalDate.parse(normalized);
                java.time.LocalDateTime ldt = isEnd ? date.atTime(23, 59, 59, 999_999_999) : date.atStartOfDay();
                return ldt.atZone(TAIPEI).toInstant();
            }
            if (normalized.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}")) {
                java.time.LocalDateTime ldt = java.time.LocalDateTime.parse(normalized);
                if (isEnd) ldt = ldt.withSecond(59).withNano(999_999_999);
                return ldt.atZone(TAIPEI).toInstant();
            }
            if (normalized.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}")) {
                java.time.LocalDateTime ldt = java.time.LocalDateTime.parse(normalized);
                if (isEnd) ldt = ldt.withNano(999_999_999);
                return ldt.atZone(TAIPEI).toInstant();
            }
            java.time.LocalDateTime ldt = java.time.LocalDateTime.parse(normalized);
            return ldt.atZone(TAIPEI).toInstant();
        } catch (Exception ignored) {
        }
        return null;
    }

    private static boolean matchesCallTime(Object rowAtObj, String startRaw, Instant startInstant, String endRaw, Instant endInstant) {
        if (rowAtObj == null) return false;
        String rowAtText = String.valueOf(rowAtObj).trim();
        if (rowAtText.isEmpty()) return false;
        Instant rowInstant = parseCallTimeBound(rowAtText, false);
        if (rowInstant != null) {
            if (!startRaw.isEmpty()) {
                if (startInstant != null) {
                    if (rowInstant.isBefore(startInstant)) return false;
                } else if (!normalizeTimeDisplay(rowAtText).contains(startRaw.toLowerCase(java.util.Locale.ROOT))) {
                    return false;
                }
            }
            if (!endRaw.isEmpty()) {
                if (endInstant != null) {
                    if (rowInstant.isAfter(endInstant)) return false;
                } else if (!normalizeTimeDisplay(rowAtText).contains(endRaw.toLowerCase(java.util.Locale.ROOT))) {
                    return false;
                }
            }
            return true;
        }
        String normRow = normalizeTimeDisplay(rowAtText);
        if (!startRaw.isEmpty() && normRow.compareTo(normalizeTimeDisplay(startRaw)) < 0 && !normRow.contains(startRaw.toLowerCase(java.util.Locale.ROOT))) {
            return false;
        }
        if (!endRaw.isEmpty() && normRow.compareTo(normalizeTimeDisplay(endRaw)) > 0 && !normRow.contains(endRaw.toLowerCase(java.util.Locale.ROOT))) {
            return false;
        }
        return true;
    }

    private static String normalizeTimeDisplay(String raw) {
        return raw.trim().replace('T', ' ').toLowerCase(java.util.Locale.ROOT);
    }

    private Map<String, Object> pageCalls(java.util.function.Predicate<Map<String, Object>> filter, int limit, int offset, boolean admin) {
        return pageCalls(filter, limit, offset, admin, false);
    }

    private Map<String, Object> pageCalls(java.util.function.Predicate<Map<String, Object>> filter, int limit, int offset, boolean admin, boolean streamed) {
        var page = callLogs.query(filter, limit, offset);
        Iterable<Map<String, Object>> presented = () -> new java.util.Iterator<>() {
            private final java.util.Iterator<Map<String, Object>> entries = page.items().iterator();
            public boolean hasNext() { return entries.hasNext(); }
            public Map<String, Object> next() { return presentCall(entries.next()); }
        };
        Object items;
        if (streamed) items = presented;
        else {
            List<Map<String, Object>> eager = new ArrayList<>();
            presented.forEach(eager::add);
            items = eager;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        if (admin) {
            body.put("items", items);
            body.put("total", page.total());
            body.put("limit", limit);
            body.put("offset", offset);
        } else {
            body.put("total", page.total());
            body.put("items", items);
        }
        body.put("persistence", callLogs.status());
        return body;
    }

    private Map<String, Object> presentCall(Map<String, Object> row) {
        Map<String, Object> copy = new LinkedHashMap<>();
        boolean sawParams = false;
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            if ("requestParams".equals(entry.getKey())) {
                sawParams = true;
                copy.put("requestParams", maskValue(entry.getValue() == null ? Map.of() : entry.getValue()));
            } else if ("responseBody".equals(entry.getKey())) {
                copy.put("responseBody", maskValue(entry.getValue()));
            } else {
                copy.put(entry.getKey(), entry.getValue());
            }
        }
        if (!sawParams) copy.put("requestParams", Map.of());
        return copy;
    }

    private static boolean confirmableCall(Map<String, Object> row) {
        if (row == null || truthy(row.get("test"))) return false;
        if (blankText(row.get("appId")) || blankText(row.get("endpointId")) || blankText(row.get("revisionId"))) return false;
        Object source = row.get("source");
        if (source == null || String.valueOf(source).isBlank()) return true;
        if (!"published".equals(String.valueOf(source))) return false;
        return !blankText(row.get("appCode")) && !blankText(row.get("appName")) && !blankText(row.get("endpointName"))
                && !blankText(row.get("method")) && !blankText(row.get("path")) && !blankText(row.get("outcome"));
    }

    private static boolean truthy(Object value) {
        if (value instanceof Boolean flag) return flag;
        if (value instanceof String text) return "true".equalsIgnoreCase(text.trim());
        if (value instanceof Number number) return number.intValue() != 0;
        return false;
    }

    private static boolean blankText(Object value) {
        return value == null || String.valueOf(value).isBlank();
    }

    private static String filterText(String value) {
        return value == null ? "" : value.trim();
    }

    private static int queryBound(String raw, String field, int fallback, boolean limit) {
        if (raw == null || raw.isBlank()) return fallback;
        String text = raw.trim();
        if (!text.matches("-?[0-9]+")) throw RuleException.bad("必须是整数", field);
        int value;
        try {
            value = Integer.parseInt(text);
        } catch (NumberFormatException error) {
            throw RuleException.bad("必须是整数", field);
        }
        if (limit) return value < 1 ? fallback : Math.min(value, 200);
        return Math.max(0, value);
    }

    static Map<String, Object> maskParams(Map<String, Object> payload) {
        Object masked = maskValue(payload == null ? Map.of() : payload);
        if (!(masked instanceof Map<?, ?> map)) return new LinkedHashMap<>();
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) out.put(String.valueOf(entry.getKey()), entry.getValue());
        return out;
    }

    private static Object maskValue(Object value) {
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


    private static int countOf(ExecutionReport report, List<Map<String, Object>> rows) {
        if (rows != null && !rows.isEmpty()) return rows.size();
        int affected = 0;
        boolean any = false;
        for (ExecutionReport.Step step : report.steps()) {
            if (step.affected() != null) {
                any = true;
                affected += step.affected();
            }
        }
        return any ? affected : 0;
    }

    private static String codeOf(Object presented, String fallback) {
        if (presented instanceof ObjectNode object && object.has("code") && !object.path("code").isNull()) return object.path("code").asString();
        if (presented instanceof Map<?, ?> map && map.get("code") != null) return String.valueOf(map.get("code"));
        return fallback;
    }

    private void note(String action, String name, String status) {
        String line = action + " " + name + " " + status;
        audit.add(line);
        try {
            Files.writeString(file.getParent().resolve("audit.log"), line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ignored) {
            // 审计写失败不影响本次请求，也不把口令补进去
        }
    }

    private List<Map<String, Object>> listAppsLocal() { return apps.stream().map(this::appView).toList(); }
    private Map<String, Object> getAppLocal(String id) { return appView(requireApp(id)); }

    private Map<String, Object> createAppLocal(JsonNode body) {
        String name = requiredName(body, "应用名称");
        String code = requiredCode(body, null);
        App app = new App(id(), name, code, now());
        apps.add(app);
        note("app.create", name, "created");
        save();
        return appView(app);
    }

    private synchronized Map<String, Object> updateAppLocal(String id, JsonNode body) {
        App app = requireApp(id);
        List<String> oldPublishedPaths = endpoints.stream().filter(endpoint -> endpoint.appId.equals(id)).map(this::publishedRoutePath).filter(Objects::nonNull).toList();
        requireCurrentRowVersion(body, app.rowVersion);
        long updatedVersion = nextRowVersion(app.rowVersion);
        String name = requiredName(body, "应用名称");
        String code = requiredCode(body, id);
        String oldName = app.name;
        String oldCode = app.code;
        String oldUpdated = app.updatedAt;
        long oldVersion = app.rowVersion;
        app.name = name;
        app.code = code;
        app.updatedAt = now();
        app.rowVersion = updatedVersion;
        try {
            ensureRoutesUnique();
            save();
        } catch (RuntimeException e) {
            app.name = oldName;
            app.code = oldCode;
            app.updatedAt = oldUpdated;
            app.rowVersion = oldVersion;
            throw e;
        }
        oldPublishedPaths.forEach(this::markCacheInvalidate);
        endpoints.stream().filter(endpoint -> endpoint.appId.equals(id)).map(this::publishedRoutePath).filter(Objects::nonNull).forEach(this::markCacheRefresh);
        note("app.update", app.name, "updated");
        return appView(app);
    }

    private synchronized void deleteAppLocal(String id) {
        App app = requireApp(id);
        long endpointCount = endpoints.stream().filter(endpoint -> endpoint.appId.equals(id)).count();
        if (endpointCount > 0) {
            throw RuleException.conflict("应用下仍有接口，请先删除所有接口后再删除应用",
                    Map.of("deleted", false, "endpointCount", endpointCount));
        }
        int appIndex = apps.indexOf(app);
        List<Endpoint> previousEndpoints = new ArrayList<>(endpoints);
        ObjectNode previousExtras = catalogExtras == null ? null : catalogExtras.deepCopy();
        endpoints.removeIf(endpoint -> endpoint.appId.equals(id));
        ArrayNode assets=sqlAssets(); for(int i=assets.size()-1;i>=0;i--)if(assets.get(i).path("appId").asString().equals(id))assets.remove(i);
        apps.remove(app);
        try { save(); }
        catch (RuntimeException error) {
            apps.add(appIndex, app);
            endpoints.clear();
            endpoints.addAll(previousEndpoints);
            catalogExtras = previousExtras;
            throw error;
        }
        note("app.delete", app.name, "deleted");
    }

    private List<Map<String, Object>> listSourcesLocal() { return sources.stream().map(this::sourceView).toList(); }
    private Map<String, Object> getSourceLocal(String id) { return sourceView(requireSource(id)); }
    private List<Map<String, Object>> referencesLocal(String id) { return referenceViews(requireSource(id)); }

    private Map<String, Object> testConnectionLocal(JsonNode body) {
        String existingId = body.path("id").asString("").trim();
        Instant started = Instant.now();
        ProbeCandidate candidate = catalogRead(current -> {
            Source source = existingId.isBlank() ? null : current.requireSource(existingId);
            return new ProbeCandidate(current.draft(body, source), source == null ? null : source.configVersion);
        });
        Draft draft = candidate.draft;
        String label = draft.name.isBlank() ? draft.host : draft.name;
        ConnectionTester.Probe probe;
        String admissionId = existingId.isBlank() ? "probe:" + fingerprint(draft) : existingId;
        try (var lease = sourceAdmission.acquire(admissionId, SourceAdmission.Kind.TEST, System.nanoTime() + 5_000_000_000L)) {
            probe = connections.test(new ConnectionTester.Request(draft.host, draft.port, draft.database, draft.schema, draft.username, draft.password, parseOptions(draft.options)));
        }
        if (!probe.ok() || !probe.live()) {
            note("datasource.test", label, "failed");
            String reason = probe.error() == null || probe.error().isBlank() ? "连接失败" : probe.error();
            return Map.of("ok", false, "reason", reason);
        }
        versions.recordLive(probe.major());
        if (candidate.revision != null && !catalogRead(current -> current.sources.stream()
                .anyMatch(source -> source.id.equals(existingId) && source.configVersion == candidate.revision))) {
            return Map.of("ok", false, "reason", "连接测试期间数据源配置已变化，请重新测试");
        }
        synchronized (this) {
            // Proofs that began before an explicit invalidation cannot reactivate that configuration.
            proofs.add(new Proof(fingerprint(draft), started));
            while (proofs.size() > 256) proofs.remove(0);
        }
        note("datasource.test", label, "connected");
        return Map.of("ok", true);
    }

    private record ProbeCandidate(Draft draft, Long revision) {}

    private synchronized Map<String, Object> createSourceLocal(JsonNode body) {
        Draft draft = draft(body, null);
        Source source = new Source(id(), draft, now());
        source.passwordCipher = secrets.encrypt(draft.password);
        applyProof(source, draft);
        sources.add(source);
        note("datasource.create", source.name, source.status);
        save();
        return sourceView(source);
    }

    private synchronized Map<String, Object> updateSourceLocal(String id, JsonNode body) {
        Source previous = requireSource(id);
        Source source = sourceSnapshot(id);
        requireCurrentRowVersion(body, source.rowVersion);
        long updatedVersion = nextRowVersion(source.rowVersion);
        Draft draft = draft(body, source);
        boolean materialChanged = changed(source, draft);
        if (materialChanged) source.configVersion++;
        source.rowVersion = updatedVersion;
        source.name = draft.name;
        source.dbType = draft.dbType;
        source.host = draft.host;
        source.port = draft.port;
        source.database = draft.database;
        source.schema = draft.schema;
        source.username = draft.username;
        source.options = draft.options;
        source.passwordCipher = secrets.encrypt(draft.password);
        source.updatedAt = now();
        if (!materialChanged) {
            Proof proof = proofAfter(draft, source.invalidatedAt);
            if (proof != null) {
                source.status = "connected";
                source.connectedAt = now();
                source.forceStale = false;
            } else if (source.forceStale) source.status = "stale";
        } else {
            Proof proof = proofAfter(draft, source.invalidatedAt);
            if (proof == null) {
                boolean hadSuccess = source.connectedAt != null || "connected".equals(source.status) || source.forceStale;
                source.status = hadSuccess ? "stale" : "untested";
            } else {
                source.status = "connected";
                source.connectedAt = now();
                source.forceStale = false;
            }
        }
        List<Endpoint> previousEndpoints = new ArrayList<>(endpoints);
        sources.set(sources.indexOf(previous), source);
        try {
            if (materialChanged) detachPublishedDrafts(id);
            save();
        } catch (RuntimeException error) {
            sources.set(sources.indexOf(source), previous);
            endpoints.clear(); endpoints.addAll(previousEndpoints);
            throw error;
        }
        note("datasource.update", source.name, source.status);
        return sourceView(source);
    }

    /** A changed source must not give an already archived logical revision a different frozen configuration. */
    private void detachPublishedDrafts(String sourceId) {
        for (int index = 0; index < endpoints.size(); index++) {
            Endpoint previous = endpoints.get(index);
            if (!Objects.equals(sourceId, previous.datasourceId)
                    || findRevisionSnapshot(previous, previous.revisionId) == null) continue;
            Endpoint endpoint = endpointNode(mapper.valueToTree(endpointRecord(previous)));
            endpoint.rowVersion = nextRowVersion(previous.rowVersion);
            endpoint.revisionId = id();
            endpoint.revisionNumber = null;
            endpoint.updatedAt = now();
            endpoint.testStatus = "untested";
            endpoint.testedStamp = null;
            endpoint.testedAt = null;
            endpoint.testedRevisionId = null;
            endpoint.testedRevisionNumber = null;
            endpoint.testedSourceVersion = null;
            endpoint.outputFields = List.of();
            endpoint.lastTest = null;
            endpoints.set(index, endpoint);
        }
    }

    /**
     * 兼容旧前端「输入即 invalidate」。S02：不再改生效连接状态；线上继续用已保存配置。
     * 显式作废生效证明请调 {@link #invalidateActive(String)}。
     */
    private Map<String, Object> invalidateLocal(String id) {
        Source source = requireSource(id);
        long previousVersion = source.rowVersion;
        source.rowVersion = nextRowVersion(source.rowVersion);
        try { save(); } catch (RuntimeException error) { source.rowVersion = previousVersion; throw error; }
        note("datasource.invalidate", source.name, "ignored-active-preserved");
        Map<String, Object> view = sourceView(source);
        view.put("invalidateApplied", false);
        view.put("message", "编辑草稿不应失效线上配置；生效状态未改动");
        return view;
    }

    /** 显式作废生效连接证明（保存新配置或运维操作）。 */
    private synchronized Map<String, Object> invalidateActiveLocal(String id) {
        Source previous = requireSource(id);
        Source source = sourceSnapshot(id);
        source.rowVersion = nextRowVersion(source.rowVersion);
        source.configVersion++;
        source.forceStale = true;
        source.status = "stale";
        source.invalidatedAt = Instant.now();
        source.updatedAt = now();
        List<Endpoint> previousEndpoints = new ArrayList<>(endpoints);
        sources.set(sources.indexOf(previous), source);
        try {
            detachPublishedDrafts(id);
            save();
        } catch (RuntimeException error) {
            sources.set(sources.indexOf(source), previous);
            endpoints.clear(); endpoints.addAll(previousEndpoints);
            throw error;
        }
        note("datasource.invalidateActive", source.name, "stale");
        return sourceView(source);
    }

    /** 正式调用与选源门禁使用的生效状态。 */
    static String activeStatus(Source source) {
        return source.status;
    }

    private synchronized Map<String, Object> deleteSourceLocal(String id, boolean force) {
        Source source = requireSource(id);
        List<Map<String, Object>> refs = referenceViews(source);
        if(refs.stream().anyMatch(ref->"sqlAsset".equals(ref.get("kind"))||"workflow".equals(ref.get("mode"))))
            throw RuleException.conflict("SQL 资产或流程修订仍引用此数据源",Map.of("deleted",false,"references",refs));
        if (!refs.isEmpty() && !force) throw RuleException.conflict("还有接口在用这个数据源", Map.of("deleted", false, "references", refs));
        if (force) {
            for (Endpoint endpoint : endpoints) {
                if (id.equals(endpoint.datasourceId)) {
                    endpoint.datasourceId = null;
                    endpoint.agentContext = null;
                    endpoint.testStatus = "untested";
                    endpoint.testedStamp = null;
                    endpoint.outputFields = List.of();
                    endpoint.lastTest = null;
                    clearPublished(endpoint);
                }
            }
        }
        sources.remove(source);
        note("datasource.delete", source.name, force ? "forced" : "deleted");
        save();
        return Map.of("deleted", true, "references", refs);
    }

    private List<Map<String, Object>> listEndpointsLocal(String appId) {
        requireApp(appId);
        return endpoints.stream().filter(endpoint -> endpoint.appId.equals(appId)).map(this::endpointSummary).toList();
    }

    private Map<String, Object> getEndpointLocal(String appId, String id) { return endpointView(requireEndpoint(appId, id)); }

    private synchronized Map<String, Object> createEndpointLocal(String appId, JsonNode body) {
        requireApp(appId);
        Endpoint endpoint = endpointFrom(appId, id(), body, null);
        endpoint.revisionId = id();
        endpoint.revisionNumber = null;
        endpoint.revisionSeq = 0L;
        endpoints.add(endpoint);
        note("endpoint.create", endpoint.name, endpoint.testStatus);
        save();
        return endpointView(endpoint);
    }

    private synchronized Map<String, Object> updateEndpointLocal(String appId, String id, JsonNode body) {
        Endpoint current = requireEndpoint(appId, id);
        requireCurrentRowVersion(body, current.rowVersion);
        long updatedVersion = nextRowVersion(current.rowVersion);
        Endpoint next = endpointFrom(appId, id, body, current);
        boolean changed = !Objects.equals(configStamp(current), configStamp(next));
        next.createdAt = current.createdAt;
        // 发布快照独立保存：改草稿不影响线上（修 S04）
        copyPublished(current, next);
        next.revisionHistory = copyHistory(current.revisionHistory);
        next.revisionSeq = current.revisionSeq;
        if (changed) {
            // 保存只换当前草稿。不可变快照只在发布成功时写入。
            next.revisionId = id();
            next.revisionNumber = null;
            next.testStatus = "untested";
            next.testedStamp = null;
            next.testedAt = null;
            next.testedRevisionId = null;
            next.testedRevisionNumber = null;
            next.outputFields = List.of();
            next.lastTest = null;
        } else {
            next.revisionId = current.revisionId == null ? id() : current.revisionId;
            next.revisionNumber = current.revisionNumber;
            next.testStatus = current.testStatus;
            next.testedStamp = current.testedStamp;
            next.testedAt = current.testedAt;
            next.testedRevisionId = current.testedRevisionId;
            next.testedRevisionNumber = current.testedRevisionNumber;
            next.testedSourceVersion = current.testedSourceVersion;
            next.outputFields = current.outputFields;
            next.lastTest = current.lastTest;
        }
        next.rowVersion = updatedVersion;
        int currentIndex = endpoints.indexOf(current);
        endpoints.set(currentIndex, next);
        try { save(); } catch (RuntimeException error) { endpoints.set(currentIndex, current); throw error; }
        note("endpoint.update", next.name, next.testStatus);
        Map<String, Object> view = endpointView(next);
        boolean draftDiffers = next.published && next.publishedStamp != null && !publishedConfigMatches(next);
        view.put("willUnpublish", false); // 兼容旧前端字段：保存草稿不再下线
        view.put("draftDiffersFromPublished", draftDiffers);
        view.put("revisionId", next.revisionId);
        return view;
    }

    private synchronized void deleteEndpointLocal(String appId, String id) {
        Endpoint endpoint = requireEndpoint(appId, id);
        String publishedPath = publishedRoutePath(endpoint);
        int index = endpoints.indexOf(endpoint);
        endpoints.remove(endpoint);
        try { save(); }
        catch (RuntimeException error) { endpoints.add(index, endpoint); throw error; }
        markCacheInvalidate(publishedPath);
        note("endpoint.delete", endpoint.name, "deleted");
    }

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

    private Map<String,Object> testEndpointLocal(String appId,String id,JsonNode body) {return testEndpointLocal(appId,id,body,null);}
    private Map<String, Object> testEndpointLocal(String appId, String id, JsonNode body,String requestId) {
        Endpoint endpoint = testConfiguration(appId, id);
        String routeMode = EndpointRoutePolicy.mode(body, endpoint.pathMode);
        int routeStatus = EndpointRoutePolicy.status(body, endpoint.successHttpStatus);
        String routeTransport = com.lingye.server.http.EndpointTransport.fromBody(body, endpoint.transport);
        if (body != null && (body.has("path") || body.has("pathMode"))) {
            String checkedPath = body.has("path") && !body.path("path").isNull() ? body.path("path").asString(endpoint.path) : endpoint.path;
            EndpointRoutePolicy.validatePath(routeMode, checkedPath);
        }
        if("workflow".equals(text(body,"mode",endpoint.mode))) {
            validateBusinessMode("workflow", text(body, "sql", endpoint.sql), responseScript(body, endpoint));
            return testWorkflow(appId,id,body,endpoint,requestId);
        }
        String sql = text(body, "sql", endpoint.sql);
        String method = text(body, "method", endpoint.method).toUpperCase();
        List<Param> params = body.path("params").isArray() ? params(body.path("params")) : endpoint.params;
        int timeout = number(body, "timeoutSec", endpoint.timeoutSec, 1, 3600, "超时秒数");
        int maxReturn = number(body, "maxReturnRows", endpoint.maxReturnRows, 1, 100_000, "返回条数");
        int maxAffected = number(body, "maxAffectedRows", endpoint.maxAffectedRows, 1, 100_000, "影响行数");
        Map<String, Object> payload = payload(body.path("payload"));
        // 与保存共用规范化：空白串和 JSON null 都是未选数据源。留着 "" 会和已保存的 null 指纹不同，试跑被当成草稿。
        String datasourceId = normalizedDatasourceId(body, endpoint.datasourceId);
        ResponseRenderer.Config response = responseConfig(body, endpoint);
        long sourceVersion = -1;
        Map<String, Object> result;
        try {
            validateBusinessMode("script", sql, response.responseScript());
            if (pureScript("script", sql, response.responseScript())) {
                result = execute(null, sql, method, params, payload, timeout, maxReturn, maxAffected, response, routeStatus,
                        null, testRequest(method, payload, body), body.path("allowExternalCalls").asBoolean(false));
            } else {
            if (datasourceId == null || datasourceId.isBlank()) throw RuleException.bad("请先选择数据源");
            Source source = sourceSnapshot(datasourceId);
            sourceVersion = source.configVersion;
            if (!"connected".equals(source.status)) throw RuleException.bad("数据源还没连接成功，不能测");
            result = execute(source, sql, method, params, payload, timeout, maxReturn, maxAffected, response, routeStatus,
                    null, testRequest(method, payload, body), body.path("allowExternalCalls").asBoolean(false));
            }
        } catch (RuleException e) {
            if (sourceBusy(e)) throw e;
            result = failedBody(sql, method, e.getMessage());
            result.put("responsePreview", failurePreview(response, e));
            result.put("code", e.resolvedCode()); result.put("limitExceeded", "超时".equals(e.limit) ? "timeout" : e.limit);
            if (e.field != null) result.put("field", e.field);
        }
        // 试跑只用请求里的临时配置；绝不改已保存的 sql/params/method/limits/datasourceId/published。
        // 仅当试跑指纹与已保存版本一致时，才把 testStatus 等写回已保存版本（发布门禁只认已保存版本）。
        result.put("externalCallsPossible", usesHttp(response));
        long testedSourceVersion = sourceVersion;
        final Map<String, Object> completed = result;
        return catalogOperation(() -> {
        synchronized (this) {
        String draftStamp = configStamp(method, endpoint.path, sql, timeout, maxReturn, maxAffected, endpoint.jsonExample, datasourceId, params) + "\n" + response + workflowStamp("script", null, null) + EndpointRoutePolicy.routeStamp(routeMode, routeStatus, routeTransport);
        Endpoint current = requireEndpoint(appId, id);
        boolean matchesSaved = Objects.equals(current.revisionId, endpoint.revisionId)
                && (pureScript("script", sql, response.responseScript()) || sources.stream().anyMatch(item -> item.id.equals(datasourceId) && item.configVersion == testedSourceVersion && "connected".equals(item.status)))
                && draftStamp.equals(configStamp(current))
                && response.equals(responseConfig(endpoint))
                && !body.path("draft").asBoolean(false)
                && (!body.has("revisionId") || Objects.equals(body.path("revisionId").asString(), endpoint.revisionId))
                && (!body.has("path") || Objects.equals(body.path("path").asString(), endpoint.path))
                && (!body.has("jsonExample") || Objects.equals(body.path("jsonExample").asString(), endpoint.jsonExample));
        completed.put("draft", !matchesSaved);
        completed.put("revisionId", endpoint.revisionId);
        completed.put("revisionNumber", endpoint.revisionNumber);
        if (matchesSaved) {
            current.testStatus = String.valueOf(completed.get("outcome"));
            current.testedAt = String.valueOf(completed.get("testedAt"));
            current.testedRevisionId = current.revisionId;
            current.testedRevisionNumber = current.revisionNumber;
            current.testedSourceVersion = testedSourceVersion;
            // testedStamp = 配置指纹/修订 ID，禁止再写时间（修 S03）
            current.testedStamp = current.revisionId;
            current.outputFields = "passed".equals(completed.get("outcome")) ? strings(completed.get("outputFields")) : List.of();
            Map<String, Object> summary = new LinkedHashMap<>(completed);
            summary.remove("result");
            summary.remove("responsePreview");
            if (usesHttp(response)) summary.put("httpRuntimeId", groovyRuntimeId);
            current.lastTest = mapper.writeValueAsString(summary);
            current.updatedAt = now();
            completed.put("testedRevisionId", current.testedRevisionId);
            completed.put("testedRevisionNumber", current.testedRevisionNumber);
            note("current.test", current.name, current.testStatus);
            save();
        } else {
            completed.put("testedRevisionId", null);
            completed.put("testedRevisionNumber", null);
            note("endpoint.test", endpoint.name, "draft:" + completed.get("outcome"));
        }
        return completed;
        }
        });
    }

    private synchronized Map<String, Object> publishLocal(String appId, String id) {
        Endpoint endpoint = requireEndpoint(appId, id);
        String message;
        boolean ok = false;
        List<Map<String, Object>> blockReasons = new ArrayList<>();
        if (!"passed".equals(endpoint.testStatus)) {
            message = switch (endpoint.testStatus) {
                case "failed" -> "整份脚本没有测试通过，不能发布。";
                case "unknown" -> "上次测试结果未知，不能发布。";
                default -> "整份脚本还没测过，不能发布。";
            };
            blockReasons.add(Map.of("code", switch (endpoint.testStatus) {
                case "failed" -> "TEST_FAILED";
                case "unknown" -> "TEST_UNKNOWN";
                default -> "TEST_REQUIRED";
            }, "message", message));
        } else if (endpoint.testedRevisionId == null || !endpoint.testedRevisionId.equals(endpoint.revisionId)) {
            message = "测试结果不属于当前修订，不能发布。";
            blockReasons.add(Map.of("code", "TEST_REVISION_MISMATCH", "message", message));
        } else if (!hasCurrentTest(endpoint)) {
            message = "数据源配置已变化，请重新测试后发布。";
            blockReasons.add(Map.of("code", "TEST_DATASOURCE_CHANGED", "message", message));
        } else {
            ok = true;
            message = "发布成功。";
        }
        String callUrl = null;
        if (ok) {
            PublishedMemory before = PublishedMemory.capture(endpoint);
            try {
                // Only a successful publication owns a public version number.
                // Retrying an already published revision reuses its existing number.
                if (endpoint.revisionNumber == null) endpoint.revisionNumber = allocateNext(endpoint);
                endpoint.testedRevisionNumber = endpoint.revisionNumber;
                rememberRevision(endpoint, endpoint); // 发布瞬间归档当前修订
                endpoint.published = true;
                endpoint.publishedAt = now();
                endpoint.publishedStamp = configStamp(endpoint);
                endpoint.publishedRevisionId = endpoint.revisionId;
                endpoint.publishedRevisionNumber = endpoint.revisionNumber;
                endpoint.publishedSnapshot = snapshotOf(endpoint);
                endpoint.updatedAt = endpoint.publishedAt;
                ensureRoutesUnique();
                callUrl = buildCallUrl(endpoint);
                markCacheRefresh(publishedRoutePath(endpoint));
                message = "发布成功。正式调用地址：" + callUrl;
                save();
            } catch (RuntimeException e) {
                before.restore(endpoint);
                throw e;
            }
        }
        note("endpoint.publish", endpoint.name, ok ? "opened" : "blocked");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", ok);
        body.put("blocked", !ok);
        body.put("message", message);
        body.put("revisionId", endpoint.revisionId);
        body.put("revisionNumber", endpoint.revisionNumber);
        if (!ok) body.put("blockReasons", blockReasons);
        if (ok) {
            body.put("callUrl", callUrl);
            body.put("callUrls", callAddresses(endpoint));
            body.put("method", endpoint.method);
            body.put("path", endpoint.path);
            body.put("publishedRevisionId", endpoint.publishedRevisionId);
            body.put("publishedRevisionNumber", endpoint.publishedRevisionNumber);
            body.put("publishedAt", endpoint.publishedAt);
            body.put("publishedContract", publishedContract(endpoint));
        }
        return body;
    }

    /** 下线：移除生效路由/快照；草稿保留。在途已取快照的请求仍可跑完。 */
    private synchronized Map<String, Object> offlineLocal(String appId, String id) {
        Endpoint endpoint = requireEndpoint(appId, id);
        boolean was = endpoint.published;
        String publishedPath = publishedRoutePath(endpoint);
        PublishedMemory before = PublishedMemory.capture(endpoint);
        clearPublished(endpoint);
        endpoint.updatedAt = now();
        try {
            save();
        } catch (RuntimeException e) {
            before.restore(endpoint);
            throw e;
        }
        markCacheInvalidate(publishedPath);
        note("endpoint.offline", endpoint.name, was ? "off" : "noop");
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
    private synchronized Map<String, Object> rollbackLocal(String appId, String id, JsonNode body) {
        Endpoint endpoint = requireEndpoint(appId, id);
        requireCurrentRowVersion(body, endpoint.rowVersion);
        long updatedVersion = nextRowVersion(endpoint.rowVersion);
        String targetRev = body == null ? "" : body.path("revisionId").asString("").trim();
        if (targetRev.isEmpty() && body != null && body.has("releaseId")) {
            targetRev = body.path("releaseId").asString("").trim();
        }
        if (targetRev.isEmpty()) {
            throw RuleException.bad("请选择要恢复的历史修订；发布请使用 publish 并提供 expectedRevisionId", "revisionId");
        }
        PublishedSnapshot snap = findRevisionSnapshot(endpoint, targetRev);
        if (snap == null) {
            throw RuleException.notFound("找不到修订 " + targetRev);
        }
        Endpoint previous = endpoint;
        endpoint = endpointNode(mapper.valueToTree(endpointRecord(previous)));
        // 被覆盖的未发布草稿不归档。只有已保留的历史或已发布快照能成为回退来源。
        Long fromNumber = snap.revisionNumber;
        applySnapshotAsNewDraft(endpoint, snap);
        endpoint.revisionNumber = null;
        endpoint.testedRevisionNumber = null;
        endpoint.rowVersion = updatedVersion;
        endpoint.updatedAt = now();
        int currentIndex = endpoints.indexOf(previous);
        endpoints.set(currentIndex, endpoint);
        try { save(); } catch (RuntimeException error) { endpoints.set(currentIndex, previous); throw error; }
        note("endpoint.rollback", endpoint.name, "from:" + targetRev + "->draft:" + endpoint.revisionId);
        Map<String, Object> view = endpointView(endpoint);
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
    private synchronized Map<String, Object> rollbackAndPublishLocal(String appId, String id, JsonNode body) {
        Endpoint current = requireEndpoint(appId, id);
        requireCurrentRowVersion(body, current.rowVersion);
        long updatedVersion = nextRowVersion(current.rowVersion);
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
        PublishedSnapshot target = findRevisionSnapshot(current, targetRev);
        if (target == null) throw RuleException.notFound("找不到修订 " + targetRev);

        Endpoint previous = current;
        Endpoint next = endpointNode(mapper.valueToTree(endpointRecord(previous)));
        applySnapshotAsNewDraft(next, target);
        next.revisionNumber = allocateNext(next);
        next.testStatus = "passed";
        next.testedRevisionId = next.revisionId;
        next.testedRevisionNumber = next.revisionNumber;
        next.testedStamp = configStamp(next);
        next.testedAt = now();
        next.testedSourceVersion = null;
        next.outputFields = List.of();
        next.published = true;
        next.publishedAt = now();
        next.publishedStamp = configStamp(next);
        next.publishedRevisionId = next.revisionId;
        next.publishedRevisionNumber = next.revisionNumber;
        next.publishedSnapshot = snapshotOf(next);
        next.updatedAt = next.publishedAt;
        next.rowVersion = updatedVersion;
        rememberRevision(next, next);
        ensureRoutesUnique();
        String callUrl = buildCallUrl(next);
        String requestPath = publishedRoutePath(next);
        int currentIndex = endpoints.indexOf(previous);
        endpoints.set(currentIndex, next);
        try {
            markCacheRefresh(requestPath);
            save();
        } catch (RuntimeException error) {
            endpoints.set(currentIndex, previous);
            throw error;
        }
        note("endpoint.rollback-publish", next.name, "from:" + targetRev + "->" + next.revisionId);
        Map<String, Object> view = endpointView(next);
        view.put("ok", true);
        view.put("published", true);
        view.put("rolledBackFromRevisionId", targetRev);
        view.put("rolledBackFromRevisionNumber", target.revisionNumber);
        view.put("callUrl", callUrl);
        view.put("callUrls", callAddresses(next));
        view.put("message", "已回退并发布 v" + next.revisionNumber + "，接口缓存将在提交后刷新");
        return view;
    }

    /** 修订历史列表（含当前草稿与已归档快照）。 */
    private List<Map<String, Object>> listRevisionsLocal(String appId, String id) {
        Endpoint endpoint = requireEndpoint(appId, id);
        List<Map<String, Object>> rows = new ArrayList<>();
        Set<String> seen = new java.util.HashSet<>();
        String appCode = requireApp(endpoint.appId).code;
        for (PublishedSnapshot snap : endpoint.revisionHistory) {
            if (snap == null || snap.revisionId == null || !seen.add(snap.revisionId)) continue;
            rows.add(revisionSummary(snap, snap.revisionId.equals(endpoint.publishedRevisionId), false, appCode));
        }
        if (endpoint.publishedSnapshot != null && endpoint.publishedSnapshot.revisionId != null
                && seen.add(endpoint.publishedSnapshot.revisionId)) {
            rows.add(revisionSummary(endpoint.publishedSnapshot, true, false, appCode));
        }
        if (endpoint.revisionId != null && seen.add(endpoint.revisionId)) {
            rows.add(revisionSummary(snapshotOf(endpoint), endpoint.revisionId.equals(endpoint.publishedRevisionId), true, appCode));
        }
        return rows;
    }

    private Map<String, Object> getRevisionLocal(String appId, String endpointId, String revisionId) {
        synchronized (this) {
            return revisionView(captureRevision(appId, endpointId, revisionId, false));
        }
    }

    private Map<String, Object> testRevisionLocal(String appId, String endpointId, String revisionId, JsonNode body, String requestId) {
        TrialRequest input = trialRequest(body);
        RevisionTrial trial;
        synchronized (this) {
            trial = captureRevision(appId, endpointId, revisionId, true);
        }
        long started = System.nanoTime();
        Map<String, Object> result = runRevisionTrial(trial, input, requestId);
        result.put("durationMs", Math.max(0L, (System.nanoTime() - started) / 1_000_000L));
        stampRevisionResult(result, trial, requestId);
        return result;
    }

    private RevisionTrial captureRevision(String appId, String endpointId, String revisionId, boolean prepareWorkflow) {
        Endpoint endpoint = requireEndpoint(appId, endpointId);
        if (revisionId == null || revisionId.isBlank()) throw RuleException.notFound("找不到修订");
        PublishedSnapshot snap = findRevisionSnapshot(endpoint, revisionId);
        if (snap == null) throw RuleException.notFound("找不到修订 " + revisionId);
        String mode = snap.mode == null || snap.mode.isBlank() ? "script" : snap.mode;
        String pathMode = snap.pathMode == null || snap.pathMode.isBlank() ? EndpointRoutePolicy.PREFIXED : snap.pathMode;
        int successStatus = snap.successHttpStatus == 0 ? 200 : snap.successHttpStatus;
        String transport = com.lingye.server.http.EndpointTransport.stored(snap.transport);
        String appCode = requireApp(endpoint.appId).code;
        String frozenName = snap.frozenSource != null && snap.frozenSource.path("name").isString() ? snap.frozenSource.path("name").asString().trim() : "";
        String liveName = "";
        if (snap.datasourceId != null) {
            liveName = sources.stream().filter(source -> source.id.equals(snap.datasourceId)).map(source -> source.name).findFirst().orElse("");
        }
        String datasourceName = !frozenName.isEmpty() ? frozenName : liveName;
        Source source = null;
        String sourceProblem = null;
        try {
            if (snap.frozenSource != null && snap.frozenSource.isObject()) source = sourceNode(snap.frozenSource.deepCopy());
            else if (snap.datasourceId != null && !snap.datasourceId.isBlank()) source = sourceSnapshot(snap.datasourceId);
            else sourceProblem = "请先选择数据源";
        } catch (RuleException error) {
            sourceProblem = error.getMessage();
        }
        JsonNode plan = null;
        String planProblem = null;
        if (prepareWorkflow && "workflow".equals(mode)) {
            try {
                if (snap.frozenWorkflow != null && snap.frozenWorkflow.isObject()) plan = snap.frozenWorkflow.deepCopy();
                else if (snap.workflow != null && snap.workflow.isObject()) {
                    JsonNode mapping = snap.responseMapping == null || snap.responseMapping.isNull() ? mapper.createObjectNode() : snap.responseMapping.deepCopy();
                    plan = WorkflowEngine.prepare(snap.workflow.deepCopy(), mapping, snap.method, snap.datasourceId,
                            (code, rev) -> SqlAssetLibrary.resolve(sqlAssets(), endpoint.appId, code, rev));
                }
            } catch (RuleException error) {
                planProblem = error.getMessage();
            }
        }
        boolean published = endpoint.published && endpoint.publishedSnapshot != null && revisionId.equals(endpoint.publishedSnapshot.revisionId);
        return new RevisionTrial(snap.revisionId, snap.revisionNumber, published, revisionId.equals(endpoint.revisionId), mode, snap.method, snap.path,
                pathMode, successStatus, transport, EndpointRoutePolicy.requestPath(appCode, pathMode, snap.path),
                snap.contentType == null || snap.contentType.isBlank() ? "application/json" : snap.contentType,
                snap.datasourceId, datasourceName.isEmpty() ? null : datasourceName, snap.jsonExample == null ? "" : snap.jsonExample,
                snap.params == null ? List.of() : List.copyOf(snap.params),
                snap.responseEncoding, snap.responseShape, snap.responseTemplate == null ? "" : snap.responseTemplate, snap.responseScript,
                snap.successCode, snap.successMessage, snap.failureCode, snap.failureMessage,
                storedStamp(snap.extensions, "createdAt"), storedStamp(snap.extensions, "publishedAt"),
                snap.sql == null ? "" : snap.sql, snap.timeoutSec, snap.maxReturnRows, snap.maxAffectedRows, plan, planProblem, source, sourceProblem);
    }

    private static String storedStamp(ObjectNode extensions, String field) {
        if (extensions == null || !extensions.path(field).isString()) return null;
        String value = extensions.path(field).asString().trim();
        return value.isEmpty() ? null : value;
    }

    private Map<String, Object> revisionView(RevisionTrial trial) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("revisionId", trial.revisionId);
        row.put("revisionNumber", trial.revisionNumber);
        row.put("timeoutSec", trial.timeoutSec);
        row.put("published", trial.published);
        row.put("currentDraft", trial.currentDraft);
        row.put("mode", trial.mode);
        row.put("method", trial.method);
        row.put("path", trial.path);
        row.put("pathMode", trial.pathMode);
        row.put("successHttpStatus", trial.successHttpStatus);
        row.put("transport", trial.transport);
        row.put("requestPath", trial.requestPath);
        row.put("contentType", trial.contentType);
        row.put("datasourceId", trial.datasourceId);
        row.put("datasourceName", trial.datasourceName);
        row.put("jsonExample", trial.jsonExample);
        row.put("params", trial.params);
        row.put("responseEncoding", trial.responseEncoding);
        row.put("responseShape", trial.responseShape);
        row.put("responseTemplate", trial.responseTemplate);
        row.put("responseScript", trial.responseScript);
        row.put("successCode", trial.successCode);
        row.put("successMessage", trial.successMessage);
        row.put("failureCode", trial.failureCode);
        row.put("failureMessage", trial.failureMessage);
        if (trial.createdAt != null) row.put("createdAt", trial.createdAt);
        if (trial.publishedAt != null) row.put("publishedAt", trial.publishedAt);
        return row;
    }

    private TrialRequest trialRequest(JsonNode body) {
        if (body == null || body.isNull() || body.isMissingNode()) body = mapper.createObjectNode();
        if (!body.isObject()) throw RuleException.bad("版本试运行请求必须是 JSON 对象");
        for (var entry : body.properties()) {
            String key = entry.getKey();
            if (!key.equals("payload") && !key.equals("headers") && !key.equals("query") && !key.equals("allowExternalCalls")) {
                throw RuleException.bad("版本试运行不能覆盖配置：" + key, key);
            }
        }
        if (body.has("allowExternalCalls") && !body.path("allowExternalCalls").isBoolean())
            throw RuleException.bad("allowExternalCalls 必须是布尔值", "allowExternalCalls");
        return new TrialRequest(objectField(body, "payload"), headerField(body), objectField(body, "query"), body.path("allowExternalCalls").asBoolean(false));
    }

    private Map<String, Object> objectField(JsonNode body, String field) {
        if (!body.has(field)) return Map.of();
        JsonNode node = body.get(field);
        if (node == null || node.isNull() || !node.isObject()) throw RuleException.bad(field + " 必须是 JSON 对象", field);
        return payload(node);
    }

    private Map<String, Object> headerField(JsonNode body) {
        if (!body.has("headers")) return Map.of();
        JsonNode node = body.get("headers");
        if (node == null || node.isNull() || !node.isObject()) throw RuleException.bad("headers 必须是 JSON 对象", "headers");
        Map<String, Object> values = new LinkedHashMap<>();
        node.properties().forEach(entry -> {
            if (!entry.getValue().isString()) throw RuleException.bad("请求头的值必须是字符串", "headers." + entry.getKey());
            values.put(entry.getKey(), entry.getValue().asString());
        });
        return values;
    }

    private Map<String, Object> runRevisionTrial(RevisionTrial trial, TrialRequest input, String requestId) {
        try { validateBusinessMode(trial.mode, trial.sql, trial.response.responseScript()); }
        catch (RuleException error) { return failedTrial(trial, error.getMessage()); }
        if (pureScript(trial.mode, trial.sql, trial.response.responseScript())) {
            Map<String, Object> bound = "GET".equalsIgnoreCase(trial.method) ? input.query : input.payload;
            return execute(null, trial.sql, trial.method, trial.params, bound, trial.timeoutSec, trial.maxReturnRows,
                    trial.maxAffectedRows, trial.response, trial.successHttpStatus, null,
                    requestContext(input.payload, input.query, input.headers), input.allowExternalCalls);
        }
        if (trial.sourceProblem != null) return failedTrial(trial, trial.sourceProblem);
        if (trial.planProblem != null) return failedTrial(trial, trial.planProblem);
        if (trial.source == null || !"connected".equals(activeStatus(trial.source))) return failedTrial(trial, "数据源还没连接成功，不能测");
        if ("workflow".equals(trial.mode)) return runWorkflowTrial(trial, input, requestId);
        Map<String, Object> bound = "GET".equalsIgnoreCase(trial.method) ? input.query : input.payload;
        RollbackProbe[] holder = new RollbackProbe[1];
        Map<String, Object> result = execute(trial.source, trial.sql, trial.method, trial.params, bound, trial.timeoutSec, trial.maxReturnRows, trial.maxAffectedRows, trial.response, trial.successHttpStatus, holder,
                requestContext(input.payload, input.query, input.headers), input.allowExternalCalls);
        honorRollback(result, holder[0]);
        return result;
    }

    private Map<String, Object> runWorkflowTrial(RevisionTrial trial, TrialRequest input, String requestId) {
        if (trial.plan == null || !trial.plan.isObject()) return failedTrial(trial, "这个版本没有可执行的流程快照");
        long deadline = operationDeadline(trial.timeoutSec);
        RollbackProbe probe;
        try { probe = new RollbackProbe(openSession(trial.source, trial.timeoutSec, deadline)); }
        catch (RuleException error) {
            if (sourceBusy(error)) throw error;
            var result = failedTrial(trial, error.getMessage());
            result.put("code", error.resolvedCode()); result.put("limitExceeded", "超时".equals(error.limit) ? "timeout" : error.limit);
            result.put("responsePreview", failurePreview(trial.response, error));
            return result;
        }
        Map<String, Object> result = workflowTestResult(WorkflowEngine.execute(trial.plan, new WorkflowEngine.Request(input.payload, input.query, input.headers, workflowContext(requestId, trial.method, trial.requestPath)), new ScriptExecutor.Limits(trial.timeoutSec, trial.maxReturnRows, trial.maxAffectedRows), probe, false, trial.responseEncoding, deadline), trial.successHttpStatus);
        honorRollback(result, probe);
        return result;
    }

    private Map<String, Object> failedTrial(RevisionTrial trial, String message) {
        Map<String, Object> result = failedBody(trial.sql, trial.method, message);
        result.put("responsePreview", failurePreview(trial.response, RuleException.bad(message)));
        return result;
    }

    private void stampRevisionResult(Map<String, Object> result, RevisionTrial trial, String requestId) {
        result.put("draft", true);
        result.put("revisionId", trial.revisionId);
        result.put("revisionNumber", trial.revisionNumber);
        result.put("source", "revision_test");
        result.put("testedRevisionId", null);
        result.put("testedRevisionNumber", null);
        result.put("requestId", com.lingye.server.support.RequestIds.resolve(requestId));
    }

    private static SqlSession trackRollback(SqlSession session, RollbackProbe[] rollbackProbe) {
        if (rollbackProbe == null) return session;
        RollbackProbe probe = new RollbackProbe(session);
        rollbackProbe[0] = probe;
        return probe;
    }

    private void honorRollback(Map<String, Object> result, RollbackProbe probe) {
        if (probe == null || !probe.attempted || probe.ok) return;
        result.put("outcome", "unknown");
        result.put("committed", false);
        result.put("rolledBack", false);
        result.put("transactionStatus", TransactionStatus.UNKNOWN);
        result.put("message", "结果未知，没有自动重试。");
        if (!(result.get("responsePreview") instanceof Map<?, ?> preview)) return;
        Object status = preview.get("status");
        int code = status instanceof Number number ? number.intValue() : 500;
        if (code >= 400) return;
        Map<String, Object> copy = new LinkedHashMap<>();
        preview.forEach((key, value) -> copy.put(String.valueOf(key), value));
        copy.put("status", 500);
        copy.put("body", Map.of("message", "结果未知，没有自动重试。"));
        copy.put("omitted", false);
        result.put("responsePreview", copy);
    }

    /** 已发布接口的正式调用。请求体就是业务 JSON，不是测试用的 payload 包裹。成功才提交。外形只影响成功时的正文。 */
    private Object openInvokeLocal(String httpMethod, String appCodeAndPath, JsonNode body) {
        return openInvokeLocal(httpMethod, appCodeAndPath, body, null, null);
    }

    private Object openInvokeLocal(String httpMethod, String appCodeAndPath, JsonNode body, String clientAddress) {
        return openInvokeLocal(httpMethod, appCodeAndPath, body, clientAddress, null);
    }

    /**
     * @param queryString GET 时从 query 绑定同名参数（契约 03 §3）；POST 等仍用 body。
     */
    private Object openInvokeLocal(String httpMethod, String appCodeAndPath, JsonNode body, String clientAddress, String queryString) {
        return openInvokeLocal(httpMethod,appCodeAndPath,body,clientAddress,queryString,Map.of());
    }
    private Object openInvokeLocal(String httpMethod,String appCodeAndPath,JsonNode body,String clientAddress,String queryString,Map<String,Object> headers) {
        return openInvokeLocal(httpMethod,appCodeAndPath,body,clientAddress,queryString,headers,null);
    }
    private Object openInvokeLocal(String httpMethod,String appCodeAndPath,JsonNode body,String clientAddress,String queryString,Map<String,Object> headers,String requestId) {
        return dispatch(httpMethod, "/api/open/" + appCodeAndPath, body, null, clientAddress, queryString, headers, requestId, com.lingye.server.http.InvocationChannel.LOCAL, null).body();
    }

    private InvocationResponse openHttpLocal(String httpMethod, String rawPath, String rawBody, String clientAddress, String queryString, Map<String, Object> headers, String requestId, com.lingye.server.http.InvocationChannel channel, ExecutionAttempt attempt) {
        try {
            return dispatch(httpMethod, rawPath, null, rawBody, clientAddress, queryString, headers, requestId, channel, attempt);
        } catch (RuleException e) {
            RuleException err = e.errorId == null ? e.withErrorId() : e;
            Object shell = err.responseShell != null ? err.responseShell : failureShell(null, err);
            return new InvocationResponse(err.status, shell);
        } catch (RuntimeException e) {
            RuleException mapped = classifyUnexpected(e);
            logError(mapped.errorId, e);
            return new InvocationResponse(mapped.status, failureShell(null, mapped));
        }
    }

    /** 同一次目录快照里按 method + 完整 requestPath 解析，成功和错误都只用这份发布快照。 */
    private InvocationResponse dispatch(String httpMethod, String requestPath, JsonNode parsed, String rawBody, String clientAddress, String queryString, Map<String, Object> headers, String requestId, com.lingye.server.http.InvocationChannel channel, ExecutionAttempt attempt) {
        requestId = com.lingye.server.support.RequestIds.resolve(requestId);
        long started = System.currentTimeMillis();
        CallHit hit = new CallHit();
        hit.requestPath = requestPath;
        Map<String, Object> requestParams = Map.of();
        com.lingye.server.store.DurableCallLogStore.Reservation logReservation = null;
        InvocationEffects effects = new InvocationEffects(attempt);
        try {
            resolveCall(hit, httpMethod, requestPath, channel);
            PublishedSnapshot snap = hit.snap;
            validateBusinessMode(snap.mode, snap.sql, snap.responseScript);
            if (rawBody != null && rawBody.getBytes(StandardCharsets.UTF_8).length > 1_000_000) {
                throw RuleException.bad("请求过大");
            }
            JsonNode node = parsed != null ? parsed : parseCallBody(rawBody);
            if ("workflow".equals(snap.mode)) {
                // 数据源和执行失败前记下 body 与 query。引擎仍接收原始 payload 与 query，不记录 headers。
                Map<String, Object> captured = new LinkedHashMap<>();
                captured.put("body", payload(node));
                captured.put("query", rawQuery(queryString));
                requestParams = maskParams(captured);
            }
            boolean pure = pureScript(snap.mode, snap.sql, snap.responseScript);
            Source source = null;
            if (!pure) {
                if (snap.datasourceId == null || snap.datasourceId.isBlank()) throw RuleException.coded(400, "请先选择数据源");
                source = snap.frozenSource != null ? sourceNode(snap.frozenSource) : sourceSnapshot(snap.datasourceId);
                if (!"connected".equals(activeStatus(source))) throw RuleException.coded(503, "数据库不可用：数据源还没连接成功");
            }
            Map<String, Object> safeHeaders = headers == null ? Map.of() : headers;
            if ("workflow".equals(snap.mode)) {
                logReservation = reserveOpenCall(hit, clientAddress, requestParams, requestId);
                long deadline = operationDeadline(snap.timeoutSec);
                var result = WorkflowEngine.execute(snap.frozenWorkflow, new WorkflowEngine.Request(payload(node), rawQuery(queryString), safeHeaders, workflowContext(requestId, httpMethod, hit.requestPath)), new ScriptExecutor.Limits(snap.timeoutSec, snap.maxReturnRows, snap.maxAffectedRows), publishedSession(source, snap.timeoutSec, deadline, attempt), true, snap.responseEncoding, deadline);
                if (!result.ok()) throw new RuleException("TIMEOUT".equals(result.code()) ? 504 : "unknown".equals(result.transactionStatus()) ? 500 : 400, result.error(), result.failedStep(), null, "unknown".equals(result.transactionStatus()) ? "未知" : null, null, result.code());
                recordOpenCall(hit, clientAddress, requestParams, "success", codeOf(result.body(), shown(snap.successCode, "0000")), snap.successHttpStatus, System.currentTimeMillis() - started, null, null, null, requestId, result.body(), logReservation);
                return new InvocationResponse(snap.successHttpStatus, result.body());
            }
            Map<String, Object> payload;
            if ("GET".equalsIgnoreCase(httpMethod)) payload = ParamBinder.payloadFromQuery(snap.params, queryString);
            else payload = payload(node);
            requestParams = maskParams(payload);
            Map<String, Object> values = ParamBinder.bind(snap.params, payload);
            logReservation = reserveOpenCall(hit, clientAddress, requestParams, requestId);
            long deadline = operationDeadline(snap.timeoutSec);
            var runtime = effects.observe(scriptRuntime(requestContext("GET".equalsIgnoreCase(httpMethod) ? Map.of() : payload(node), rawQuery(queryString), safeHeaders), values, deadline, true, httpMethod));
            if (com.lingye.server.transform.BusinessGroovy.supports(snap.responseScript)) {
                var business = businessExecution(source, snap.method, snap.timeoutSec, snap.maxReturnRows,
                        snap.maxAffectedRows, deadline, true, attempt);
                effects.database = business;
                Object presented = renderBusiness(snap.responseScript, runtime, business, snap.method, attempt);
                recordOpenCall(hit, clientAddress, requestParams, "success", codeOf(presented, shown(snap.successCode, "0000")),
                        snap.successHttpStatus, System.currentTimeMillis() - started, business.affectedRows(), null, null,
                        requestId, presented, logReservation);
                return new InvocationResponse(snap.successHttpStatus, presented);
            }
            if (pure) {
                ParameterPolicy.validate(snap.sql, snap.method, snap.params);
                Object presented = renderer.render(responseConfig(snap), List.of(), runtime);
                recordOpenCall(hit, clientAddress, requestParams, "success", codeOf(presented, shown(snap.successCode, "0000")), snap.successHttpStatus, System.currentTimeMillis() - started, null, null, null, requestId, presented, logReservation);
                return new InvocationResponse(snap.successHttpStatus, presented);
            }
            try {
                ScriptPolicy.Prepared prepared = ScriptPolicy.prepare(snap.sql, snap.method, secrets.decrypt(source.passwordCipher));
                requireReliableAffectedCount(prepared);
                ParameterPolicy.validate(snap.sql, snap.method, snap.params);
                try (SqlSession session = publishedSession(source, snap.timeoutSec, deadline, attempt)) {
                    session.setResponseEncoding(snap.responseEncoding);
                    Object[] rendered = new Object[1];
                    ExecutionReport report = ScriptExecutor.execute(prepared, values, new ScriptExecutor.Limits(snap.timeoutSec, snap.maxReturnRows, snap.maxAffectedRows), session, true, r -> rendered[0] = renderer.render(responseConfig(snap), ResultSelector.select(r).rows(), runtime), deadline);
                    if (!report.ok() || !"成功".equals(report.outcome()) || !report.committed()) throw openFault(report);
                    List<Map<String, Object>> rows = ResultSelector.select(report).rows();
                    Object presented = rendered[0];
                    recordOpenCall(hit, clientAddress, requestParams, "success", codeOf(presented, shown(snap.successCode, "0000")), snap.successHttpStatus, System.currentTimeMillis() - started, countOf(report, rows), null, null, requestId, presented, logReservation);
                    note("endpoint.invoke", hit.endpoint.name, "ok");
                    return new InvocationResponse(snap.successHttpStatus, presented);
                }
            } catch (RuleException e) {
                throw e.errorId == null ? e.withErrorId() : e;
            } catch (RuntimeException e) {
                RuleException mapped = classifyUnexpected(e);
                logError(mapped.errorId, e);
                throw mapped;
            }
        } catch (RuntimeException error) {
            RuleException mapped = error instanceof RuleException rule ? rule : classifyUnexpected(error);
            if (!(error instanceof RuleException)) logError(mapped.errorId, error);
            RuleException err = mapped.errorId == null ? mapped.withErrorId() : mapped;
            Map<String, Object> executionEffects = effects.snapshot();
            if (!executionEffects.isEmpty()) err.details.put("executionEffects", executionEffects);
            if ("CALL_LOG_BUSY".equals(err.resolvedCode())) err.responseShell = failureShell(null, err);
            else if (err.responseShell == null) err.responseShell = failureShell(hit.snap, err);
            if (!executionEffects.isEmpty() && mapper.valueToTree(err.responseShell) instanceof ObjectNode errorBody) {
                errorBody.set("executionEffects", mapper.valueToTree(executionEffects));
                err.responseShell = errorBody;
            }
            err.responseShell = com.lingye.server.support.RequestIds.attach(err.responseShell, requestId);
            // No transaction began. As with HTTP-lane refusals, do not make overload
            // rejection wait for durable business-journal I/O while holding an HTTP slot.
            if (sourceBusy(err) || "CALL_LOG_BUSY".equals(err.resolvedCode())) throw err;
            String outcome = effects.unknown() || "unknown".equals(err.outcome) || "未知".equals(err.outcome) || (err.getMessage() != null && err.getMessage().contains("结果未知")) ? "unknown" : "failed";
            if (hit.recordable) {
                recordOpenCall(hit, clientAddress, requestParams, outcome, codeOf(err.responseShell, hit.snap == null ? null : shown(hit.snap.failureCode, "9999")), err.status, System.currentTimeMillis() - started, null, err.getMessage(), err.errorId, requestId, err.responseShell, logReservation);
            }
            if (hit.endpoint != null) note("endpoint.invoke", hit.endpoint.name, outcome);
            throw err;
        } finally {
            if (logReservation != null) logReservation.close();
        }
    }

    private synchronized void resolveCall(CallHit hit, String httpMethod, String requestPath, com.lingye.server.http.InvocationChannel channel) {
        RouteChoice choice = choose(channel, httpMethod, requestPath);
        if (choice.key == null || choice.denied) throw RuleException.coded(400, "没有这个接口");
        hit.requestPath = choice.key;
        List<Endpoint> methodHits = choice.methodHits;
        Endpoint wrongMethod = choice.wrongMethod;
        String key = choice.key;
        if (methodHits.size() > 1) throw RuleException.coded(400, "有多条已发布接口，不能确定调用哪一条。");
        if (methodHits.size() == 1) {
            Endpoint endpoint = methodHits.get(0);
            PublishedSnapshot snap = endpoint.publishedSnapshot;
            hit.app = callApp(requireApp(endpoint.appId));
            hit.endpoint = endpoint;
            hit.snap = snap;
            String fullPath = EndpointRoutePolicy.requestPath(hit.app.code, snap.pathMode, snap.path);
            hit.requestPath = fullPath;
            if (snap.stamp == null || !snap.stamp.equals(endpoint.publishedStamp)) {
                throw RuleException.coded(400, "接口发布快照不一致，请重新发布。");
            }
            hit.recordable = true;
            hit.appId = hit.app.id;
            hit.appCode = hit.app.code;
            hit.appName = hit.app.name;
            hit.endpointId = endpoint.id;
            hit.endpointName = endpoint.name;
            hit.method = snap.method;
            hit.path = fullPath;
            hit.revisionId = snap.revisionId;
            hit.revisionNumber = snap.revisionNumber;
            return;
        }
        if (wrongMethod != null) {
            PublishedSnapshot snap = wrongMethod.publishedSnapshot;
            hit.app = callApp(requireApp(wrongMethod.appId));
            hit.endpoint = wrongMethod;
            hit.snap = snap;
            hit.requestPath = EndpointRoutePolicy.requestPath(hit.app.code, snap.pathMode, snap.path);
            throw RuleException.coded(400, "这个接口要用 " + snap.method + " 调用。");
        }
        boolean missingSnap = false;
        Endpoint unpublished = null;
        for (Endpoint item : endpoints) {
            App app = requireApp(item.appId);
            String draftPath = EndpointRoutePolicy.requestPath(app.code, item.pathMode, item.path);
            String publishedPath = item.publishedSnapshot == null ? null : EndpointRoutePolicy.requestPath(app.code, item.publishedSnapshot.pathMode, item.publishedSnapshot.path);
            if (!key.equals(draftPath) && !key.equals(publishedPath)) continue;
            if (item.published && item.publishedSnapshot == null) missingSnap = true;
            else if (!item.published && unpublished == null) unpublished = item;
        }
        if (missingSnap) throw RuleException.coded(400, "接口发布快照缺失，请重新发布。");
        if (unpublished != null) {
            hit.app = callApp(requireApp(unpublished.appId));
            hit.endpoint = unpublished;
            throw RuleException.coded(400, "接口还没发布，不能调用。");
        }
        throw RuleException.coded(400, "没有这个接口");
    }

    /** 对外端口协议不符时，表现必须与“没有这个接口”相同，且不能先领取幂等键。 */
    private synchronized boolean transportDenied(com.lingye.server.http.InvocationChannel channel, String httpMethod, String requestPath) {
        return choose(channel, httpMethod, requestPath).denied;
    }

    private RouteChoice choose(com.lingye.server.http.InvocationChannel channel, String httpMethod, String requestPath) {
        RouteChoice choice = new RouteChoice();
        choice.key = EndpointRoutePolicy.routingKey(requestPath);
        if (choice.key == null || httpMethod == null) return choice;
        com.lingye.server.http.InvocationChannel lane = channel == null ? com.lingye.server.http.InvocationChannel.LOCAL : channel;
        boolean methodDenied = false;
        boolean hidden = false;
        for (Endpoint item : endpoints) {
            if (!item.published || item.publishedSnapshot == null) continue;
            PublishedSnapshot snap = item.publishedSnapshot;
            String path = EndpointRoutePolicy.requestPath(requireApp(item.appId).code, snap.pathMode, snap.path);
            if (!choice.key.equals(path)) continue;
            boolean allowed = lane.allows(snap.transport);
            if (snap.method.equalsIgnoreCase(httpMethod)) {
                if (allowed) choice.methodHits.add(item);
                else methodDenied = true;
            } else if (allowed) {
                if (choice.wrongMethod == null) choice.wrongMethod = item;
            } else hidden = true;
        }
        if (!choice.methodHits.isEmpty()) choice.denied = false;
        else if (methodDenied) {
            choice.denied = true;
            choice.wrongMethod = null;
        } else if (choice.wrongMethod != null) choice.denied = false;
        else choice.denied = hidden;
        return choice;
    }

    private InvocationResponse missingInterface() {
        RuleException err = RuleException.coded(400, "没有这个接口");
        return new InvocationResponse(err.status, failureShell(null, err));
    }

    private static App callApp(App app) {
        App copy = new App(app.id, app.name, app.code, app.createdAt, app.updatedAt);
        copy.rowVersion = app.rowVersion;
        return copy;
    }

    private JsonNode parseCallBody(String raw) {
        if (raw == null || raw.isBlank()) return mapper.createObjectNode();
        try {
            JsonNode node = mapper.readTree(raw);
            if (!node.isObject()) throw RuleException.coded(400, "无法按 JSON 解析");
            return node;
        } catch (RuleException e) {
            throw e;
        } catch (RuntimeException e) {
            throw RuleException.coded(400, "无法按 JSON 解析");
        }
    }

    private Object failureShell(PublishedSnapshot snap, RuleException error) {
        if (snap != null) {
            try {
                Object wrapped = renderer.failure(responseConfig(snap), error.getMessage(), error.errorId);
                if (wrapped != null) return wrapped;
            } catch (RuntimeException ignored) {
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", error.resolvedCode());
        body.put("message", error.getMessage());
        if (error.field != null) body.put("field", error.field);
        if (error.errorId != null) body.put("errorId", error.errorId);
        body.putAll(error.details);
        return body;
    }

    private synchronized boolean publishedHit(String httpMethod, String rawPath) {
        String key = EndpointRoutePolicy.routingKey(rawPath);
        if (key == null || httpMethod == null) return false;
        for (Endpoint item : endpoints) {
            if (!item.published || item.publishedSnapshot == null) continue;
            PublishedSnapshot snap = item.publishedSnapshot;
            if (!snap.method.equalsIgnoreCase(httpMethod)) continue;
            String path = EndpointRoutePolicy.requestPath(requireApp(item.appId).code, snap.pathMode, snap.path);
            if (key.equals(path)) return true;
        }
        return false;
    }

    private void ensureRoutesUnique() {
        Map<String, String> seen = new LinkedHashMap<>();
        for (Endpoint endpoint : endpoints) {
            if (!endpoint.published || endpoint.publishedSnapshot == null) continue;
            PublishedSnapshot snap = endpoint.publishedSnapshot;
            String key = snap.method.toUpperCase(java.util.Locale.ROOT) + " " + EndpointRoutePolicy.requestPath(requireApp(endpoint.appId).code, snap.pathMode, snap.path);
            String previous = seen.put(key, endpoint.id);
            if (previous != null) throw RuleException.conflict("已有接口占用 " + key);
        }
    }

    private static RuleException openFault(ExecutionReport report) {
        if ("未知".equals(report.outcome())) return RuleException.coded(500, "结果未知，没有自动重试。");
        if (resultBudgetLimit(report.limit()))
            return RuleException.limit(report.limit(), sanitizeClientMessage(report.error())).withErrorId();
        if (report.limit() != null) {
            return switch (report.limit()) {
                case "超时" -> executionTimeout();
                case "返回条数" -> RuleException.coded(400, report.error());
                case "影响行数" -> RuleException.coded(400, "超过的是写入影响行数");
                default -> RuleException.coded(500, report.error() == null || report.error().isBlank() ? "调用失败，已回滚" : sanitizeClientMessage(report.error()));
            };
        }
        String err = report.error() == null ? "" : report.error();
        if (err.contains("连接中断") || err.contains("连接失败") || err.contains("数据库连接")) {
            return RuleException.coded(503, "数据库连接失败");
        }
        if (looksLikeSyntax(err)) return RuleException.coded(500, "SQL 语法错误");
        if (err.isBlank()) return RuleException.coded(500, "SQL 执行失败");
        return RuleException.coded(500, sanitizeClientMessage(err));
    }

    private static boolean resultBudgetLimit(String limit) {
        return switch (limit == null ? "" : limit) {
            case "maxFieldBytes", "maxResultBytes", "maxRequestBytes", "maxResultNodes",
                    "maxRequestNodes", "maxDepth", "maxResponseBytes" -> true;
            default -> false;
        };
    }

    private static boolean looksLikeSyntax(String err) {
        String lower = err.toLowerCase();
        return lower.contains("syntax") || err.contains("语法") || lower.contains("42601");
    }

    private static String sanitizeClientMessage(String message) {
        if (message == null) return "调用失败";
        String cleaned = message.replace('\r', ' ').replace('\n', ' ').replaceAll(" +", " ").trim();
        if (cleaned.length() > 180) cleaned = cleaned.substring(0, 180).trim();
        return cleaned.isBlank() ? "调用失败" : cleaned;
    }

    public RuleException classifyUnexpected(Throwable error) {
        Throwable cur = error;
        while (cur != null) {
            String name = cur.getClass().getName();
            String msg = cur.getMessage() == null ? "" : cur.getMessage().toLowerCase();
            if (cur instanceof java.sql.SQLTimeoutException || cur instanceof com.lingye.server.sql.SqlFault fault && fault.kind == com.lingye.server.sql.SqlFault.Kind.TIMEOUT) return executionTimeout();
            if (cur instanceof java.sql.SQLException || name.contains("SQLException") || msg.contains("connection") || msg.contains("连接")) {
                return RuleException.coded(503, "数据库连接失败");
            }
            if (msg.contains("timeout") || msg.contains("timed out") || msg.contains("超时")) {
                return executionTimeout();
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
            Files.writeString(errorLog, sb.toString(), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ignored) {
        }
    }

    private Object openFailureLocal(String appCodeAndPath, String reason) {
        return openFailure(appCodeAndPath, reason, null);
    }

    private Object openFailureLocal(String appCodeAndPath, String reason, String errorId) {
        Endpoint endpoint = publishedEndpoint(appCodeAndPath);
        if (endpoint == null || endpoint.publishedSnapshot == null) return null;
        ResponseRenderer.Config config = responseConfig(endpoint.publishedSnapshot);
        try { return renderer.failure(config, reason, errorId); }
        catch (RuntimeException e) { return null; }
    }

    private Endpoint publishedEndpoint(String appCodeAndPath) {
        int slash = appCodeAndPath.indexOf('/');
        if (slash <= 0 || slash == appCodeAndPath.length() - 1) return null;
        String code = appCodeAndPath.substring(0, slash);
        String endpointPath = appCodeAndPath.substring(slash);
        App app = apps.stream().filter(item -> item.code.equals(code)).findFirst().orElse(null);
        if (app == null) return null;
        List<Endpoint> live = endpoints.stream().filter(item -> item.appId.equals(app.id) && item.published && item.publishedSnapshot != null && item.publishedSnapshot.path.equals(endpointPath)).toList();
        return live.size() == 1 ? live.get(0) : null;
    }

    private static String shown(String value, String fallback) { return value == null || value.isBlank() ? fallback : value; }

    private static ResponseRenderer.Config responseConfig(Endpoint endpoint) {
        return new ResponseRenderer.Config(endpoint.responseShape, endpoint.responseTemplate, endpoint.successCode,
                endpoint.successMessage, endpoint.failureCode, endpoint.failureMessage, endpoint.responseEncoding, endpoint.responseScript);
    }

    private static ResponseRenderer.Config responseConfig(PublishedSnapshot snap) {
        return new ResponseRenderer.Config(snap.responseShape, snap.responseTemplate, snap.successCode,
                snap.successMessage, snap.failureCode, snap.failureMessage, snap.responseEncoding, snap.responseScript);
    }

    private ResponseRenderer.Config responseConfig(JsonNode body, Endpoint endpoint) {
        return new ResponseRenderer.Config(responseShape(body, endpoint), responseTemplate(body, endpoint),
                resultText(body, "successCode", endpoint.successCode, "0000", 40, "成功码"),
                resultText(body, "successMessage", endpoint.successMessage, "成功", 80, "成功说明"),
                resultText(body, "failureCode", endpoint.failureCode, "9999", 40, "失败码"),
                resultText(body, "failureMessage", endpoint.failureMessage, "失败", 80, "失败说明"), responseEncoding(body, endpoint), responseScript(body, endpoint));
    }

    private static void clearPublished(Endpoint endpoint) {
        endpoint.published = false;
        endpoint.publishedAt = null;
        endpoint.publishedStamp = null;
        endpoint.publishedRevisionId = null;
        endpoint.publishedRevisionNumber = null;
        endpoint.publishedSnapshot = null;
    }

    private static void copyPublished(Endpoint from, Endpoint to) {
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

    private static List<PublishedSnapshot> copyHistory(List<PublishedSnapshot> history) {
        if (history == null || history.isEmpty()) return new ArrayList<>();
        return new ArrayList<>(history);
    }

    private static final int REVISION_HISTORY_CAP = 50;

    /** 仅发布成功时归档。同 revisionId 不重复，也不改写已有快照。保存和回退不能调用。 */
    private void rememberRevision(Endpoint owner, Endpoint source) {
        if (owner.revisionHistory == null) owner.revisionHistory = new ArrayList<>();
        if (source == null || source.revisionId == null || source.revisionId.isBlank()) return;
        for (PublishedSnapshot existing : owner.revisionHistory) {
            if (source.revisionId.equals(existing.revisionId)) return;
        }
        owner.revisionHistory.add(snapshotOf(source));
        while (owner.revisionHistory.size() > REVISION_HISTORY_CAP) {
            owner.revisionHistory.remove(0);
        }
    }

    private PublishedSnapshot findRevisionSnapshot(Endpoint endpoint, String revisionId) {
        if (revisionId == null || revisionId.isBlank()) return null;
        if (endpoint.revisionHistory != null) {
            for (PublishedSnapshot snap : endpoint.revisionHistory) {
                if (revisionId.equals(snap.revisionId)) return snap;
            }
        }
        if (endpoint.publishedSnapshot != null && revisionId.equals(endpoint.publishedSnapshot.revisionId)) {
            return endpoint.publishedSnapshot;
        }
        return null;
    }

    /** 历史快照 → 新草稿；不改 published*；测试状态重置。 */
    private void applySnapshotAsNewDraft(Endpoint endpoint, PublishedSnapshot snap) {
        if (!Objects.equals(endpoint.datasourceId, snap.datasourceId)) {
            endpoint.selectedTables = mapper.createArrayNode();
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
        endpoint.revisionId = id();
        endpoint.testStatus = "untested";
        endpoint.testedStamp = null;
        endpoint.testedAt = null;
        endpoint.testedRevisionId = null;
        endpoint.outputFields = List.of();
        endpoint.lastTest = null;
    }

    private Map<String, Object> revisionSummary(PublishedSnapshot snap, boolean published, boolean currentDraft, String appCode) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("revisionId", snap.revisionId);
        row.put("revisionNumber", snap.revisionNumber);
        row.put("mode",snap.mode); row.put("workflow",snap.workflow); row.put("responseMapping",snap.responseMapping); row.put("frozenWorkflow",snap.frozenWorkflow);
        row.put("stamp", snap.stamp);
        row.put("method", snap.method);
        row.put("path", snap.path);
        row.put("pathMode", snap.pathMode == null || snap.pathMode.isBlank() ? EndpointRoutePolicy.PREFIXED : snap.pathMode);
        row.put("successHttpStatus", snap.successHttpStatus == 0 ? 200 : snap.successHttpStatus);
        row.put("transport", com.lingye.server.http.EndpointTransport.stored(snap.transport));
        row.put("requestPath", EndpointRoutePolicy.requestPath(appCode, snap.pathMode, snap.path));
        row.put("sqlPreview", snap.sql == null ? "" : (snap.sql.length() > 120 ? snap.sql.substring(0, 120) + "…" : snap.sql));
        row.put("published", published);
        row.put("currentDraft", currentDraft);
        return row;
    }

    /** All configuration writers must use the editing version they originally loaded. */
    private static void requireCurrentRowVersion(JsonNode body, long currentVersion) {
        JsonNode primary = body == null ? null : body.get("rowVersion");
        JsonNode alias = body == null ? null : body.get("row_version");
        long expected = validRowVersion(primary == null ? alias : primary);
        if (primary != null && alias != null && validRowVersion(alias) != expected)
            throw RuleException.bad("rowVersion 与 row_version 不一致", "rowVersion");
        if (expected != currentVersion)
            throw RuleException.versionConflict("配置已被他人更新，请刷新后重试（rowVersion=" + currentVersion + "）", currentVersion);
    }

    private static long validRowVersion(JsonNode node) {
        if (node == null || !node.isIntegralNumber() || node.bigIntegerValue().signum() <= 0
                || node.bigIntegerValue().compareTo(java.math.BigInteger.valueOf(MAX_SAFE_REVISION)) > 0)
            throw RuleException.bad("rowVersion 必须是 1 到 9007199254740991 的整数", "rowVersion");
        return node.asLong();
    }

    private static long nextRowVersion(long current) {
        if (current >= MAX_SAFE_REVISION) throw RuleException.bad("rowVersion 已达到最大值", "rowVersion");
        return current + 1;
    }

    /** JSON catalogs written before editing versions existed inherit their previous stable version. */
    private static long storedRowVersion(JsonNode node, long fallback) {
        JsonNode value = node.get("rowVersion");
        return value == null || value.isNull() ? Math.max(1L, fallback) : validRowVersion(value);
    }

    private static final long MAX_SAFE_REVISION = 9007199254740991L;

    private static Long validRevisionNumber(Long value) {
        if (value == null || value < 1 || value > MAX_SAFE_REVISION) return null;
        return value;
    }

    private static Long validRevisionNumber(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull() || !node.isIntegralNumber()) return null;
        return validRevisionNumber(node.asLong());
    }

    private static void rememberExistingNumber(Map<String, Long> byId, Set<Long> used, String revisionId, Long number) {
        if (revisionId == null || revisionId.isBlank() || byId.containsKey(revisionId)) return;
        Long n = validRevisionNumber(number);
        if (n == null || used.contains(n)) return;
        byId.put(revisionId, n);
        used.add(n);
    }

    private static void addRevisionOrder(List<String> order, String revisionId) {
        if (revisionId == null || revisionId.isBlank() || order.contains(revisionId)) return;
        order.add(revisionId);
    }

    private void assignRevisionNumbers(Endpoint endpoint) {
        Map<String, Long> byId = new LinkedHashMap<>();
        Set<Long> used = new HashSet<>();
        List<String> order = new ArrayList<>();
        if (endpoint.revisionHistory != null) {
            for (PublishedSnapshot snap : endpoint.revisionHistory) {
                if (snap == null) continue;
                rememberExistingNumber(byId, used, snap.revisionId, snap.revisionNumber);
                addRevisionOrder(order, snap.revisionId);
            }
        }
        if (endpoint.publishedSnapshot != null) {
            rememberExistingNumber(byId, used, endpoint.publishedSnapshot.revisionId, endpoint.publishedSnapshot.revisionNumber);
            rememberExistingNumber(byId, used, endpoint.publishedSnapshot.revisionId, endpoint.publishedRevisionNumber);
            addRevisionOrder(order, endpoint.publishedSnapshot.revisionId);
        } else {
            rememberExistingNumber(byId, used, endpoint.publishedRevisionId, endpoint.publishedRevisionNumber);
            addRevisionOrder(order, endpoint.publishedRevisionId);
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
            for (PublishedSnapshot snap : endpoint.revisionHistory) {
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
        if (endpoint.lastTest != null && mapper.readTree(endpoint.lastTest) instanceof ObjectNode summary) {
            summary.set("revisionNumber", mapper.valueToTree(byId.get(summary.path("revisionId").asString(""))));
            summary.set("testedRevisionNumber", mapper.valueToTree(byId.get(summary.path("testedRevisionId").asString(""))));
            endpoint.lastTest = mapper.writeValueAsString(summary);
        }
    }

    private static long allocateNext(Endpoint endpoint) {
        long max = Math.max(0L, endpoint.revisionSeq);
        if (endpoint.revisionNumber != null) max = Math.max(max, endpoint.revisionNumber);
        if (endpoint.testedRevisionNumber != null) max = Math.max(max, endpoint.testedRevisionNumber);
        if (endpoint.publishedRevisionNumber != null) max = Math.max(max, endpoint.publishedRevisionNumber);
        if (endpoint.publishedSnapshot != null && endpoint.publishedSnapshot.revisionNumber != null) {
            max = Math.max(max, endpoint.publishedSnapshot.revisionNumber);
        }
        if (endpoint.revisionHistory != null) {
            for (PublishedSnapshot snap : endpoint.revisionHistory) {
                if (snap != null && snap.revisionNumber != null) max = Math.max(max, snap.revisionNumber);
            }
        }
        long next = max + 1;
        if (next > MAX_SAFE_REVISION) throw RuleException.bad("发布版本号已达上限");
        endpoint.revisionSeq = next;
        return next;
    }

    private PublishedSnapshot snapshotOf(Endpoint endpoint) { return snapshotOf(endpoint, configStamp(endpoint)); }

    private PublishedSnapshot snapshotOf(Endpoint endpoint, String stamp) {
        PublishedSnapshot snapshot = new PublishedSnapshot(
                endpoint.revisionId,
                stamp,
                endpoint.method,
                endpoint.path,
                endpoint.contentType,
                endpoint.datasourceId,
                endpoint.sql,
                List.copyOf(endpoint.params),
                endpoint.timeoutSec,
                endpoint.maxReturnRows,
                endpoint.maxAffectedRows,
                endpoint.responseShape,
                endpoint.responseTemplate == null ? "" : endpoint.responseTemplate,
                endpoint.successCode,
                endpoint.successMessage,
                endpoint.failureCode,
                endpoint.failureMessage,
                endpoint.jsonExample == null ? "" : endpoint.jsonExample,
                endpoint.responseEncoding
        );
        snapshot.responseScript=endpoint.responseScript;
        snapshot.mode=endpoint.mode; snapshot.workflow=endpoint.workflow; snapshot.responseMapping=endpoint.responseMapping; snapshot.frozenWorkflow=endpoint.frozenWorkflow;
        snapshot.pathMode = endpoint.pathMode == null || endpoint.pathMode.isBlank() ? EndpointRoutePolicy.PREFIXED : endpoint.pathMode;
        snapshot.successHttpStatus = endpoint.successHttpStatus == 0 ? 200 : endpoint.successHttpStatus;
        snapshot.transport = com.lingye.server.http.EndpointTransport.stored(endpoint.transport);
        snapshot.revisionNumber = endpoint.revisionNumber;
        if (endpoint.datasourceId != null && !pureScript(endpoint.mode, endpoint.sql, endpoint.responseScript)) snapshot.frozenSource = mapper.valueToTree(sourceSnapshot(endpoint.datasourceId));
        return snapshot;
    }

    private static void requireReliableAffectedCount(ScriptPolicy.Prepared prepared) {
        for (ScriptPolicy.Stmt statement : prepared.statements()) {
            if (statement.affectedCountMode() == ScriptPolicy.AffectedCountMode.UNRELIABLE) {
                throw RuleException.bad("写入 CTE 等结构无法可靠统计影响行数，已在执行前拒绝");
            }
        }
    }

    private Map<String, Object> execute(Source source, String sql, String method, List<Param> params, Map<String, Object> payload, int timeout, int maxReturn, int maxAffected, ResponseRenderer.Config response) {
        return execute(source, sql, method, params, payload, timeout, maxReturn, maxAffected, response, 200);
    }

    private Map<String, Object> execute(Source source, String sql, String method, List<Param> params, Map<String, Object> payload, int timeout, int maxReturn, int maxAffected, ResponseRenderer.Config response, int successStatus) {
        return execute(source, sql, method, params, payload, timeout, maxReturn, maxAffected, response, successStatus, null);
    }

    private Map<String, Object> execute(Source source, String sql, String method, List<Param> params, Map<String, Object> payload, int timeout, int maxReturn, int maxAffected, ResponseRenderer.Config response, int successStatus, RollbackProbe[] rollbackProbe) {
        return execute(source, sql, method, params, payload, timeout, maxReturn, maxAffected, response, successStatus,
                rollbackProbe, requestContext("GET".equals(method) ? Map.of() : payload, "GET".equals(method) ? payload : Map.of(), Map.of()), false);
    }

    private Map<String, Object> execute(Source source, String sql, String method, List<Param> params, Map<String, Object> payload,
                                        int timeout, int maxReturn, int maxAffected, ResponseRenderer.Config response, int successStatus,
                                        RollbackProbe[] rollbackProbe, Map<String, Object> request, boolean allowExternalCalls) {
        long deadline = operationDeadline(timeout);
        boolean pure = pureScript("script", sql, response.responseScript());
        com.lingye.server.transform.BusinessScriptDatabase business = null;
        try {
            validateBusinessMode("script", sql, response.responseScript());
            requireHttpConsent(response, allowExternalCalls);
            ParameterPolicy.validate(sql, method, params);
            if ("GET".equalsIgnoreCase(method)) for (var entry : payload.entrySet()) {
                if (entry.getValue() == null) throw RuleException.bad("GET 查询参数无法表达 null：" + entry.getKey(), entry.getKey());
            }
            Map<String, Object> values = ParamBinder.bind(params, payload);
            var runtime = scriptRuntime(request, values, deadline, allowExternalCalls, method);
            if (com.lingye.server.transform.BusinessGroovy.supports(response.responseScript())) {
                business = businessExecution(source, method, timeout, maxReturn, maxAffected, deadline, false);
                Object rendered = renderBusiness(response.responseScript(), runtime, business, method);
                Map<String, Object> result = failedBody(sql, method, "");
                result.put("outcome", "passed");
                result.put("statements", List.of());
                businessTransactionState(result, business);
                result.put("externalCallsPossible", usesHttp(response));
                result.put("responsePreview", renderer.preview(successStatus, rendered));
                return result;
            }
            if (pure) {
                Object rendered = renderer.render(response, List.of(), runtime);
                Map<String, Object> result = failedBody(sql, method, "");
                result.put("outcome", "passed"); result.put("statements", List.of());
                result.put("transactionStatus", "not_applicable"); result.put("externalCallsPossible", usesHttp(response));
                result.put("responsePreview", renderer.preview(successStatus, rendered));
                return result;
            }
            ScriptPolicy.Prepared prepared = ScriptPolicy.prepare(sql, method, secrets.decrypt(source.passwordCipher));
            requireReliableAffectedCount(prepared);
            try (SqlSession session = trackRollback(openSession(source, timeout, deadline), rollbackProbe)) {
                session.setResponseEncoding(response.responseEncoding());
                Object[] rendered = new Object[1];
                ExecutionReport report = ScriptExecutor.execute(prepared, values, new ScriptExecutor.Limits(timeout, maxReturn, maxAffected), session, false, r -> rendered[0] = renderer.render(response,ResultSelector.select(r).rows(), runtime), deadline);
                Map<String, Object> result = toTestResponse(prepared, report);
                result.put("externalCallsPossible", usesHttp(response));
                Object previewBody;
                int status;
                if (report.ok()) {
                    status = successStatus;
                    previewBody = rendered[0];
                } else {
                    RuleException error = openFault(report);
                    status = error.status;
                    previewBody = renderer.failure(response, error.getMessage(), null);
                    if (previewBody == null) previewBody = Map.of("code", error.resolvedCode(), "message", error.getMessage());
                }
                result.put("responsePreview", renderer.preview(status, previewBody));
                return result;
            }
        } catch (RuleException e) {
            if (sourceBusy(e)) throw e;
            Map<String, Object> result = failedBody(sql, method, e.getMessage());
            result.put("externalCallsPossible", usesHttp(response));
            if (business != null) { result.put("statements", List.of()); businessTransactionState(result, business); }
            else if (pure) { result.put("transactionStatus", "not_applicable"); result.put("statements", List.of()); }
            if ("unknown".equals(e.outcome) || "未知".equals(e.outcome)) {
                result.put("outcome", "unknown"); result.put("transactionStatus", "unknown"); result.put("rolledBack", false);
            }
            result.put("responsePreview", failurePreview(response, e));
            result.put("code", e.resolvedCode()); result.put("limitExceeded", "超时".equals(e.limit) ? "timeout" : e.limit);
            if (e.field != null) result.put("field", e.field);
            return result;
        }
    }

    private static void validateBusinessMode(String mode, String sql, String script) {
        if (com.lingye.server.transform.BusinessGroovy.supports(script)
                && ("workflow".equals(mode) || sql != null && !sql.isBlank()))
            throw RuleException.field("responseScript", "含 import 或 class 的业务脚本请使用仅 Groovy，SQL 编辑框保持为空");
    }

    private static void businessTransactionState(Map<String,Object> result,
            com.lingye.server.transform.BusinessScriptDatabase business) {
        result.put("transactionStatus", business.transactionStatus());
        result.put("rolledBack", "rolled_back".equals(business.transactionStatus()));
        result.put("committed", business.committedCount() > 0);
        result.put("transactionCount", business.transactionCount());
        result.put("sequenceEffectsPossible", business.sequenceEffectsPossible());
    }

    private static boolean pureScript(String mode, String sql, String script) {
        return !"workflow".equals(mode) && (sql == null || sql.isBlank()) && script != null && !script.isBlank()
                && !(com.lingye.server.transform.BusinessGroovy.supports(script)
                    && com.lingye.server.transform.BusinessGroovy.usesDatabase(script));
    }

    private com.lingye.server.transform.BusinessScriptDatabase businessExecution(Source source, String method,
            int timeout, int maxReturn, int maxAffected, long deadline, boolean published) {
        return businessExecution(source, method, timeout, maxReturn, maxAffected, deadline, published, null);
    }

    private com.lingye.server.transform.BusinessScriptDatabase businessExecution(Source source, String method,
            int timeout, int maxReturn, int maxAffected, long deadline, boolean published, ExecutionAttempt attempt) {
        return new com.lingye.server.transform.BusinessScriptDatabase(() -> {
            if (source == null) throw RuleException.field("datasourceId", "Groovy JDBC 脚本需要绑定 default 数据源");
            SqlSession session = openSession(source, timeout, deadline, published ? SourceAdmission.Kind.PUBLISHED : SourceAdmission.Kind.TEST);
            return attempt == null ? session : marking(session, attempt);
        }, published, method, timeout, maxReturn, maxAffected, deadline);
    }

    private Object renderBusiness(String script,
            com.lingye.server.transform.GroovyResponseTransform.RuntimeContext runtime,
            com.lingye.server.transform.BusinessScriptDatabase database, String method) {
        return renderBusiness(script, runtime, database, method, null);
    }

    private Object renderBusiness(String script,
            com.lingye.server.transform.GroovyResponseTransform.RuntimeContext runtime,
            com.lingye.server.transform.BusinessScriptDatabase database, String method, ExecutionAttempt attempt) {
        if (attempt != null) attempt.markStarted();
        Map<String,Object> request = new LinkedHashMap<>(runtime.request());
        request.put("method", method);
        Object result;
        try {
            result = com.lingye.server.transform.BusinessGroovy.evaluate(script,
                    new com.lingye.server.transform.BusinessGroovy.Context(request, runtime.params(), List.of(),
                            System.getenv().getOrDefault("LINGYE_GROOVY_CURRENT_ENV", "local"),
                            runtime.deadlineNanos(), database, runtime.http()));
        } catch (RuleException error) { throw error; }
        catch (IllegalArgumentException | IllegalStateException error) {
            throw RuleException.bad(error.getMessage() == null ? "业务脚本执行失败" : error.getMessage(), "responseScript");
        }
        ResponseBudget.configured().check(mapper, result);
        return result;
    }

    private static boolean usesHttp(ResponseRenderer.Config config) {
        return config.responseScript() != null && !config.responseScript().isBlank()
                && com.lingye.server.transform.GroovyResponseTransform.requiresHttp(config.responseScript());
    }

    private static void requireHttpConsent(ResponseRenderer.Config config, boolean allowed) {
        if (!allowed && usesHttp(config)) throw new RuleException(400,
                "该脚本包含外部 HTTP 调用，请明确允许本次测试；外部操作无法随 SQL 回滚", null, "responseScript", null, null, "EXTERNAL_CALL_CONFIRMATION_REQUIRED");
    }

    private boolean currentHttpProof(Endpoint endpoint) {
        if (endpoint.lastTest == null) return false;
        try { return groovyRuntimeId.equals(mapper.readTree(endpoint.lastTest).path("httpRuntimeId").asString()); }
        catch (RuntimeException error) { return false; }
    }

    private static Map<String, Object> requestContext(Map<String, Object> body, Map<String, Object> query, Map<String, Object> headers) {
        return Map.of("body", body, "query", query, "headers", headers == null ? Map.of() : headers);
    }

    private Map<String, Object> testRequest(String method, Map<String, Object> payload, JsonNode input) {
        if (input.has("allowExternalCalls") && !input.path("allowExternalCalls").isBoolean())
            throw RuleException.bad("allowExternalCalls 必须是布尔值", "allowExternalCalls");
        return requestContext("GET".equals(method) ? Map.of() : payload,
                "GET".equals(method) ? payload : objectField(input, "query"), headerField(input));
    }

    private com.lingye.server.transform.GroovyResponseTransform.RuntimeContext scriptRuntime(
            Map<String, Object> request, Map<String, Object> values, long deadline, boolean allowCalls, String method) {
        Map<String, Object> params = new LinkedHashMap<>();
        values.forEach((name, value) -> params.put(name, value instanceof ParamBinder.TypedValue typed ? typed.value() : value));
        return new com.lingye.server.transform.GroovyResponseTransform.RuntimeContext(request, params,
                groovyHttp.invoker(deadline, allowCalls, "GET".equalsIgnoreCase(method)), deadline);
    }

    private Map<String, Object> failurePreview(ResponseRenderer.Config response, RuleException error) {
        Object body = renderer.failure(response, error.getMessage(), error.errorId);
        if (body == null) {
            Map<String,Object> failure = new LinkedHashMap<>();
            failure.put("code", error.resolvedCode());
            failure.put("message", error.getMessage());
            if (error.field != null) failure.put("field", error.field);
            body = failure;
        }
        return renderer.preview(error.status, body);
    }

    private static boolean sourceBusy(RuleException error) {
        return error.status == 429 && "SOURCE_BUSY".equals(error.resolvedCode());
    }

    private Map<String, Object> toTestResponse(ScriptPolicy.Prepared prepared, ExecutionReport report) {
        String outcome = switch (report.outcome()) {
            case "成功" -> "passed";
            case "未知" -> "unknown";
            default -> "failed";
        };
        Integer unknownAt = "unknown".equals(outcome) ? report.failedStep() : null;
        if ("unknown".equals(outcome) && unknownAt == null && !prepared.statements().isEmpty()) unknownAt = prepared.statements().get(0).index();
        boolean seenStop = false;
        List<Map<String, Object>> statements = new ArrayList<>();
        ResultSelector.Result selected = ResultSelector.select(report);
        for (ScriptPolicy.Stmt stmt : prepared.statements()) {
            ExecutionReport.Step step = report.steps().stream().filter(item -> item.index() == stmt.index()).findFirst().orElse(null);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("index", stmt.index());
            row.put("kind", stmt.write() ? "write" : "read");
            String status;
            if (seenStop) status = "skipped";
            else if ("unknown".equals(outcome) && Objects.equals(unknownAt, stmt.index())) { status = "unknown"; seenStop = true; }
            else if (step != null && step.ok()) status = "success";
            else { status = "failed"; seenStop = true; }
            row.put("status", status);
            row.put("affectedRows", step == null || step.affected() == null ? ("success".equals(status) ? 0 : null) : step.affected());
            List<String> fields = step == null ? List.of() : step.columns();
            row.put("returnedFields", fields);
            row.put("message", "success".equals(status) ? "" : step == null || step.error() == null ? (report.error() == null ? "" : report.error()) : step.error());
            statements.add(row);
        }
        String limit = switch (report.limit() == null ? "" : report.limit()) {
            case "超时" -> "timeout";
            case "返回条数" -> "maxReturnRows";
            case "影响行数" -> "maxAffectedRows";
            default -> resultBudgetLimit(report.limit()) ? report.limit() : null;
        };
        String message = switch (outcome) {
            case "passed" -> "";
            case "unknown" -> "结果未知，没有自动重试。";
            default -> (limit == null || "maxReturnRows".equals(limit) || resultBudgetLimit(limit)) ? (report.error() == null ? "语句执行失败，已回滚" : report.error()) : "超过的是" + switch (limit) {
                case "timeout" -> "执行超时";
                case "maxReturnRows" -> "返回条数";
                default -> "写入影响行数";
            };
        };
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("outcome", outcome);
        body.put("committed", report.committed());
        body.put("rolledBack", report.rolledBack());
        body.put("transactionStatus", TransactionStatus.from(report));
        body.put("limitExceeded", limit);
        body.put("message", message);
        body.put("statements", statements);
        body.put("outputFields", selected.names());
        body.put("result", selected.preview());
        body.put("testedAt", now());
        return body;
    }

    private static Map<String, Object> failedBody(String sql, String method, String message) {
        List<String> statements;
        try { statements = SqlText.split(sql); }
        catch (RuleException e) { statements = List.of(); }
        List<Map<String, Object>> rows = new ArrayList<>();
        if (statements.isEmpty()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("index", 1); row.put("kind", "read"); row.put("status", "failed"); row.put("affectedRows", null); row.put("returnedFields", List.of()); row.put("message", message);
            rows.add(row);
        } else {
            for (int i = 0; i < statements.size(); i++) {
                String keyword = SqlText.firstKeyword(statements.get(i));
                boolean write = keyword.equals("INSERT") || keyword.equals("UPDATE") || keyword.equals("DELETE");
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("index", i + 1);
                row.put("kind", write ? "write" : "read");
                row.put("status", i == 0 ? "failed" : "skipped");
                row.put("affectedRows", null);
                row.put("returnedFields", List.of());
                row.put("message", i == 0 ? message : "前面的语句失败，本句未执行");
                rows.add(row);
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("outcome", "failed");
        body.put("committed", false);
        body.put("rolledBack", false);
        body.put("transactionStatus", TransactionStatus.notStarted());
        body.put("limitExceeded", null);
        body.put("message", message);
        body.put("statements", rows);
        body.put("outputFields", List.of());
        body.put("result", ResultSelector.empty().preview());
        body.put("responsePreview", Map.of("status", 400, "body", Map.of("message", message), "omitted", false));
        body.put("testedAt", now());
        body.put("method", method);
        return body;
    }

    // 参数绑定见 ParamBinder（测试/正式共用，修 S05）

    private static Map<String, Object> payload(JsonNode node) {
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

    private Endpoint endpointFrom(String appId, String id, JsonNode body, Endpoint current) {
        String name = requiredName(body, "接口名称");
        String path = body.path("path").asString(current == null ? "" : current.path).trim();
        String pathMode = EndpointRoutePolicy.mode(body, current == null ? EndpointRoutePolicy.PREFIXED : current.pathMode);
        int successHttpStatus = EndpointRoutePolicy.status(body, current == null ? 200 : current.successHttpStatus);
        String transport = com.lingye.server.http.EndpointTransport.fromBody(body, current == null ? com.lingye.server.http.EndpointTransport.HTTPS : current.transport);
        EndpointRoutePolicy.validatePath(pathMode, path);
        String method = body.path("method").asString(current == null ? "POST" : current.method).trim().toUpperCase();
        if (!Set.of("GET", "POST", "PUT", "DELETE").contains(method)) throw RuleException.bad("方法只能是 GET、POST、PUT 或 DELETE", "method");
        String contentType = body.path("contentType").asString("application/json").trim();
        if (!contentType.equals("application/json")) throw RuleException.bad("内容类型只接受 application/json", "contentType");
        String datasourceId = normalizedDatasourceId(body, current == null ? null : current.datasourceId);
        String sql = body.path("sql").asString(current == null ? "" : current.sql);
        if (!sql.isBlank()) ScriptPolicy.prepare(sql, method, null);
        List<Param> params = body.path("params").isArray() ? params(body.path("params")) : current == null ? List.of() : current.params;
        String jsonExample = body.path("jsonExample").asString(current == null ? "" : current.jsonExample);
        int timeout = number(body, "timeoutSec", current == null ? 5 : current.timeoutSec, 1, 3600, "超时秒数");
        int maxReturn = number(body, "maxReturnRows", current == null ? 1000 : current.maxReturnRows, 1, 100_000, "返回条数");
        int maxAffected = number(body, "maxAffectedRows", current == null ? 1 : current.maxAffectedRows, 1, 100_000, "影响行数");
        String now = now();
        Endpoint endpoint = new Endpoint(id, appId, name, path, method, contentType, datasourceId, jsonExample, params, sql, timeout, maxReturn, maxAffected, now);
        endpoint.selectedTables = body.has("selectedTables") ? selectedTables(body.get("selectedTables"))
                : current != null && Objects.equals(current.datasourceId, datasourceId) ? current.selectedTables.deepCopy() : mapper.createArrayNode();
        if (datasourceId == null) endpoint.selectedTables = mapper.createArrayNode();
        endpoint.agentContext = body.has("agentContext") ? agentContext(body.get("agentContext"), datasourceId)
                : current != null && Objects.equals(current.datasourceId, datasourceId) && current.agentContext != null ? current.agentContext.deepCopy() : null;
        endpoint.testInput = body.has("testInput") ? testInput(body.get("testInput"))
                : current == null || current.testInput == null ? null : current.testInput.deepCopy();
        endpoint.mode=text(body,"mode",current==null?"script":current.mode);
        if (!Set.of("script","workflow").contains(endpoint.mode)) throw RuleException.bad("mode 必须是 script 或 workflow");
        endpoint.workflow=body.has("workflow")?body.get("workflow"):current==null?null:current.workflow;
        endpoint.responseMapping=body.has("responseMapping")?body.get("responseMapping"):current==null?null:current.responseMapping;
        if ("workflow".equals(endpoint.mode)) {
            if(datasourceId==null)throw RuleException.bad("流程必须选择数据源");
            endpoint.frozenWorkflow=WorkflowEngine.prepare(endpoint.workflow,endpoint.responseMapping,method,datasourceId,(code,rev)->SqlAssetLibrary.resolve(sqlAssets(),appId,code,rev));
        }
        endpoint.pathMode = pathMode;
        endpoint.successHttpStatus = successHttpStatus;
        endpoint.transport = transport;
        endpoint.responseScript = responseScript(body, current);
        if (com.lingye.server.transform.BusinessGroovy.supports(endpoint.responseScript)) {
            validateBusinessMode(endpoint.mode, sql, endpoint.responseScript);
            if (com.lingye.server.transform.BusinessGroovy.usesDatabase(endpoint.responseScript) && datasourceId == null)
                throw RuleException.field("datasourceId", "Groovy JDBC 脚本需要绑定 default 数据源");
        }
        endpoint.responseEncoding = responseEncoding(body, current);
        endpoint.responseShape = responseShape(body, current);
        endpoint.responseTemplate = responseTemplate(body, current);
        endpoint.successCode = resultText(body, "successCode", current == null ? null : current.successCode, "0000", 40, "成功码");
        endpoint.successMessage = resultText(body, "successMessage", current == null ? null : current.successMessage, "成功", 80, "成功说明");
        endpoint.failureCode = resultText(body, "failureCode", current == null ? null : current.failureCode, "9999", 40, "失败码");
        endpoint.failureMessage = resultText(body, "failureMessage", current == null ? null : current.failureMessage, "失败", 80, "失败说明");
        ParameterPolicy.validate(sql, method, params);
        endpoint.updatedAt = now;
        return endpoint;
    }

    /** Selected table identifiers are editor-only context, not executable configuration. */
    private ArrayNode selectedTables(JsonNode input) {
        ArrayNode normalized = mapper.createArrayNode();
        if (input == null || input.isNull()) return normalized;
        if (!input.isArray() || input.size() > 100) throw RuleException.field("selectedTables", "数据表选择必须是数组，最多 100 张表");
        Set<String> seen = new HashSet<>();
        for (JsonNode table : input) {
            if (!table.isObject() || !table.path("schema").isString() || !table.path("name").isString())
                throw RuleException.field("selectedTables", "每张表需要 schema 和 name");
            String schema = table.path("schema").asString(), name = table.path("name").asString();
            if (schema.isEmpty() || name.isEmpty() || schema.length() > 256 || name.length() > 256 || schema.indexOf('\0') >= 0 || name.indexOf('\0') >= 0)
                throw RuleException.field("selectedTables", "数据表标识不合法");
            if (seen.add(schema + "\0" + name)) normalized.addObject().put("schema", schema).put("name", name);
        }
        return normalized;
    }

    /** Bounded editor-only requirements; never part of a runtime revision or published contract. */
    private ObjectNode agentContext(JsonNode input, String datasourceId) {
        if (input == null || input.isNull() || datasourceId == null) return null;
        if (!input.isObject() || mapper.writeValueAsBytes(input).length > 65536)
            throw RuleException.field("agentContext", "Agent 需求必须为不超过 64 KiB 的对象");
        for (var entry : input.properties()) if (!Set.of("schemaVersion", "datasourceId", "requirements", "relations").contains(entry.getKey()))
            throw RuleException.field("agentContext", "Agent 需求包含不支持的字段");
        if (!input.path("schemaVersion").isIntegralNumber() || input.path("schemaVersion").asInt() != 1 || !input.path("datasourceId").isString())
            throw RuleException.field("agentContext", "Agent 需求版本或数据源不合法");
        if (!datasourceId.equals(input.path("datasourceId").asString())) return null;
        JsonNode requirements = input.path("requirements");
        if (!requirements.isObject()) throw RuleException.field("agentContext", "Agent 需求摘要必须为对象");
        for (var entry : requirements.properties()) if (!Set.of("businessLogic", "inputs", "outputs").contains(entry.getKey()))
            throw RuleException.field("agentContext", "Agent 需求摘要包含不支持的字段");
        if (!requirements.path("businessLogic").isString() || requirements.path("businessLogic").asString().getBytes(StandardCharsets.UTF_8).length > 16384)
            throw RuleException.field("agentContext", "业务逻辑说明不能超过 16 KiB");
        for (JsonNode list : List.of(input.path("relations"), requirements.path("inputs"), requirements.path("outputs"))) {
            if (!list.isArray() || list.size() > 100) throw RuleException.field("agentContext", "需求列表必须是最多 100 项的文本数组");
            for (JsonNode item : list) if (!item.isString() || item.asString().getBytes(StandardCharsets.UTF_8).length > 4096)
                throw RuleException.field("agentContext", "每条需求说明不能超过 4 KiB");
        }
        return ((ObjectNode) input).deepCopy();
    }

    /** Editor input is saved independently of executable configuration and public request examples. */
    private ObjectNode testInput(JsonNode input) {
        if (input == null || input.isNull()) return null;
        if (!input.isObject()) throw RuleException.field("testInput", "测试输入必须是 JSON 对象");
        ObjectNode normalized = mapper.createObjectNode();
        for (String key : List.of("payload", "headers", "query")) {
            JsonNode value = input.get(key);
            if (value == null) value = mapper.createObjectNode();
            if (!value.isObject()) throw RuleException.field("testInput." + key, "测试输入的 " + key + " 必须是 JSON 对象");
            if ("headers".equals(key)) for (var header : value.properties()) {
                if (!header.getValue().isString())
                    throw RuleException.field("testInput.headers." + header.getKey(), "测试请求头的值必须是字符串");
            }
            normalized.set(key, value.deepCopy());
        }
        return normalized;
    }

    private static String responseScript(JsonNode body, Endpoint current) {
        String value = current == null ? "" : current.responseScript;
        if(body.has("responseScript")) {
            if(!body.path("responseScript").isString()) throw RuleException.bad("返回脚本必须是文本", "responseScript");
            value=body.path("responseScript").asString();
        }
        com.lingye.server.transform.GroovyResponseTransform.validate(value);
        return value==null?"":value;
    }

    private static String responseEncoding(JsonNode body, Endpoint current) {
        String value = text(body, "responseEncoding", current == null ? "legacy" : current.responseEncoding);
        if (!Set.of("legacy", "structured").contains(value)) throw RuleException.bad("响应编码只能是 legacy 或 structured", "responseEncoding");
        return value;
    }

    private static String responseShape(JsonNode body, Endpoint current) {
        String fallback = current == null || current.responseShape == null || current.responseShape.isBlank() ? "rows" : current.responseShape;
        if (!body.has("responseShape") || body.path("responseShape").isNull()) return knownShape(fallback);
        JsonNode node = body.path("responseShape");
        if (!node.isString()) throw RuleException.bad("返回外形只能是 rows、array、object", "responseShape");
        return knownShape(node.asString());
    }

    private static String knownShape(String value) {
        String shape = value == null ? "" : value.trim();
        if (shape.equals("rows") || shape.equals("array") || shape.equals("object")) return shape;
        throw RuleException.bad("返回外形只能是 rows、array、object", "responseShape");
    }

    /** 不填或空白用默认。结果码参与草稿修订；发布快照保持原值直到重新测试并发布。 */
    private static String resultText(JsonNode body, String field, String current, String fallback, int max, String label) {
        String kept = current == null || current.isBlank() ? fallback : current;
        if (!body.has(field) || body.path(field).isNull()) return kept;
        JsonNode node = body.path(field);
        if (!node.isString()) throw RuleException.bad(label + "必须是文本", field);
        String value = node.asString().trim();
        if (value.isEmpty()) return fallback;
        if (value.length() > max) throw RuleException.bad(label + "超出允许长度", field);
        return value;
    }

    /** 缺省或 null 沿用已保存的（新建当成空）。空白存成空字符串，调用时仍走 responseShape。非空原样保存，不改写。 */
    private String responseTemplate(JsonNode body, Endpoint current) {
        String fallback = current == null || current.responseTemplate == null ? "" : current.responseTemplate;
        if (!body.has("responseTemplate") || body.path("responseTemplate").isNull()) return fallback;
        JsonNode node = body.path("responseTemplate");
        if (!node.isString()) throw RuleException.bad("返回外壳必须是文本", "responseTemplate");
        String raw = node.asString();
        if (raw.isBlank()) return "";
        renderer.validateTemplate(raw);
        return raw;
    }

    private static String storedShape(JsonNode node) {
        if (!node.has("responseShape") || node.path("responseShape").isNull() || !node.path("responseShape").isString()) return "rows";
        String shape = node.path("responseShape").asString("").trim();
        if (shape.equals("rows") || shape.equals("array") || shape.equals("object")) return shape;
        return "rows";
    }

    private static String storedResult(JsonNode node, String field, String fallback) {
        JsonNode value = node.path(field);
        if (!value.isString() || value.asString().isBlank()) return fallback;
        return value.asString().trim();
    }

    private static String storedMode(JsonNode node) {
        if (node == null || !node.has("pathMode") || node.path("pathMode").isNull()) return EndpointRoutePolicy.PREFIXED;
        return EndpointRoutePolicy.requireMode(node.get("pathMode"));
    }

    private static int storedStatus(JsonNode node) {
        if (node == null || !node.has("successHttpStatus") || node.path("successHttpStatus").isNull()) return 200;
        return EndpointRoutePolicy.requireStatus(node.get("successHttpStatus"));
    }

    private void putRoute(Map<String, Object> view, Endpoint endpoint) {
        String mode = endpoint.pathMode == null || endpoint.pathMode.isBlank() ? EndpointRoutePolicy.PREFIXED : endpoint.pathMode;
        int status = endpoint.successHttpStatus == 0 ? 200 : endpoint.successHttpStatus;
        view.put("pathMode", mode);
        view.put("successHttpStatus", status);
        view.put("transport", com.lingye.server.http.EndpointTransport.stored(endpoint.transport));
        view.put("requestPath", EndpointRoutePolicy.requestPath(requireApp(endpoint.appId).code, mode, endpoint.path));
    }

    private static Object scalarOrNull(JsonNode value, String name) {
        return value.isMissingNode() ? null : scalar(value, name);
    }

    private static List<Param> params(JsonNode node) { return params(node, true); }

    private static List<Param> params(JsonNode node, boolean validate) {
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

    private void applyProof(Source source, Draft draft) {
        Proof proof = proofAfter(draft, source.invalidatedAt);
        if (proof == null) source.status = "untested";
        else {
            source.status = "connected";
            source.connectedAt = STAMP.format(proof.at.atZone(TAIPEI));
            source.forceStale = false;
        }
    }

    private Proof proofAfter(Draft draft, Instant after) {
        String fingerprint = fingerprint(draft);
        Proof found = null;
        for (Proof proof : proofs) {
            if (!proof.fingerprint.equals(fingerprint)) continue;
            if (after != null && !proof.at.isAfter(after)) continue;
            found = proof;
        }
        return found;
    }

    private boolean changed(Source source, Draft draft) {
        boolean passwordSame = draft.password.equals(secrets.decrypt(source.passwordCipher));
        return !source.host.equals(draft.host) || source.port != draft.port || !source.database.equals(draft.database) || !source.schema.equals(draft.schema) || !source.username.equals(draft.username) || !source.options.equals(draft.options) || !source.dbType.equals(draft.dbType) || !passwordSame;
    }

    private Draft draft(JsonNode body, Source current) {
        String name = requiredName(body, "数据源名称");
        String dbType = body.path("dbType").asString("postgresql").trim().toLowerCase();
        if (!dbType.equals("postgresql")) throw RuleException.bad("这一版只接 PostgreSQL", "dbType");
        String host = body.path("host").asString(current == null ? "" : current.host).trim();
        int port = body.path("port").isNumber() ? body.path("port").asInt() : current == null ? 5432 : current.port;
        String database = body.path("database").asString(current == null ? "" : current.database).trim();
        String schema = body.path("schema").asString(current == null ? "public" : current.schema).trim();
        String username = body.path("username").asString(current == null ? "" : current.username).trim();
        boolean passwordGiven = body.path("password").isString() && !body.path("password").asString().isEmpty();
        String password = passwordGiven ? body.path("password").asString() : current == null ? "" : secrets.decrypt(current.passwordCipher);
        if (password.isBlank()) throw RuleException.bad("口令不能为空", "password");
        String options = body.path("options").isString() || body.path("options").isMissingNode() || body.path("options").isNull() ? body.path("options").asString("") : throwOptions();
        PgConnections.requireSafe(host, port, database, schema, username);
        parseOptions(options);
        return new Draft(name, dbType, host, port, database, schema, username, password, options.trim());
    }

    private static String throwOptions() { throw RuleException.bad("选项要写成 key=value", "options"); }

    private static Map<String, String> parseOptions(String raw) {
        Map<String, String> options = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) return options;
        for (String part : raw.split("[,;\\n]")) {
            String item = part.trim();
            if (item.isEmpty()) continue;
            int eq = item.indexOf('=');
            if (eq <= 0) throw RuleException.bad("选项要写成 key=value", "options");
            String key = item.substring(0, eq).trim();
            String value = item.substring(eq + 1).trim();
            if (!Set.of("sslmode", "connectTimeout", "socketTimeout", "ApplicationName", "tcpKeepAlive").contains(key)) {
                throw RuleException.bad("不接受这个连接选项", "options");
            }
            options.put(key, value);
        }
        return options;
    }

    private static String fingerprint(Draft draft) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            String material = String.join("\n", draft.dbType, draft.host, String.valueOf(draft.port), draft.database, draft.schema, draft.username, draft.password, draft.options);
            return Base64.getEncoder().encodeToString(digest.digest(material.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean publishedConfigMatches(Endpoint endpoint) {
        PublishedSnapshot snap = endpoint.publishedSnapshot;
        return snap != null && configStamp(endpoint).equals(configStamp(snap.method, snap.path, snap.sql, snap.timeoutSec,
                snap.maxReturnRows, snap.maxAffectedRows, snap.jsonExample, snap.datasourceId, snap.params) + "\n" + responseConfig(snap) + workflowStamp(snap.mode,snap.workflow,snap.responseMapping) + EndpointRoutePolicy.routeStamp(snap.pathMode, snap.successHttpStatus, snap.transport));
    }

    private static final ObjectMapper FINGERPRINT_JSON = new ObjectMapper();
    private static String workflowStamp(String mode, JsonNode workflow, JsonNode mapping) {
        return "script".equals(mode) ? "" : "\n" + mode + "\n" + canonicalWorkflow(workflow) + "\n" + canonicalWorkflow(mapping);
    }
    /** PostgreSQL JSONB reorders object keys; configuration identity must not depend on that order. */
    private static JsonNode canonicalWorkflow(JsonNode value) {
        if (value == null) return FINGERPRINT_JSON.nullNode();
        if (value.isObject()) {
            ObjectNode result = FINGERPRINT_JSON.createObjectNode();
            value.properties().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> result.set(entry.getKey(), canonicalWorkflow(entry.getValue())));
            return result;
        }
        if (value.isArray()) {
            ArrayNode result = FINGERPRINT_JSON.createArrayNode();
            for (JsonNode item : value) result.add(canonicalWorkflow(item));
            return result;
        }
        return value;
    }

    private static String configStamp(Endpoint endpoint) {
        return configStamp(endpoint.method, endpoint.path, endpoint.sql, endpoint.timeoutSec, endpoint.maxReturnRows, endpoint.maxAffectedRows, endpoint.jsonExample, endpoint.datasourceId, endpoint.params) + "\n" + responseConfig(endpoint) + workflowStamp(endpoint.mode,endpoint.workflow,endpoint.responseMapping) + EndpointRoutePolicy.routeStamp(endpoint.pathMode, endpoint.successHttpStatus, endpoint.transport);
    }

    private static String configStamp(String method, String path, String sql, int timeoutSec, int maxReturnRows, int maxAffectedRows, String jsonExample, String datasourceId, List<Param> params) {
        String blob = String.join("\n", method, path, sql, String.valueOf(timeoutSec), String.valueOf(maxReturnRows), String.valueOf(maxAffectedRows), jsonExample, String.valueOf(datasourceId), String.valueOf(params));
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return Base64.getEncoder().encodeToString(digest.digest(blob.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean routePathMatches(Endpoint item, String endpointPath) {
        if (item.path.equals(endpointPath)) return true;
        return item.publishedSnapshot != null && item.publishedSnapshot.path.equals(endpointPath);
    }

    private String buildCallUrl(Endpoint endpoint) {
        return callAddresses(endpoint).get(0);
    }

    private List<String> callAddresses(Endpoint endpoint) {
        App app = requireApp(endpoint.appId);
        boolean live = endpoint.publishedSnapshot != null;
        PublishedSnapshot snap = endpoint.publishedSnapshot;
        String method = live ? snap.method : endpoint.method;
        String mode = live ? snap.pathMode : endpoint.pathMode;
        String path = live ? snap.path : endpoint.path;
        String transport = com.lingye.server.http.EndpointTransport.stored(live ? snap.transport : endpoint.transport);
        String requestPath = EndpointRoutePolicy.requestPath(app.code, mode, path);
        String https = protocolBase(true) + requestPath;
        String http = protocolBase(false) + requestPath;
        List<String> urls = new ArrayList<>();
        if (com.lingye.server.http.EndpointTransport.HTTP.equals(transport)) urls.add(method + " " + http);
        else {
            urls.add(method + " " + https);
            if (com.lingye.server.http.EndpointTransport.BOTH.equals(transport) && !https.equals(http)) urls.add(method + " " + http);
        }
        return urls;
    }

    private String protocolBase(boolean https) {
        if (https) {
            if (publicAccess.httpsBaseUrl != null && !publicAccess.httpsBaseUrl.isBlank()) return publicAccess.httpsBaseUrl;
            if (publicAccess.httpsEnabled) return "https://127.0.0.1:" + positivePort(publicAccess.httpsPort);
            return localBase();
        }
        if (publicAccess.httpEnabled) {
            if (publicAccess.httpBaseUrl != null && !publicAccess.httpBaseUrl.isBlank()) return publicAccess.httpBaseUrl;
            return "http://127.0.0.1:" + positivePort(publicAccess.httpPort);
        }
        return localBase();
    }

    private String advertisedBase(boolean https) {
        if (https) {
            if (publicAccess.httpsBaseUrl != null && !publicAccess.httpsBaseUrl.isBlank()) return publicAccess.httpsBaseUrl;
            if (!publicAccess.httpsEnabled) return null;
            Integer port = advertisedPort(true, publicAccess.httpsPort);
            return port == null ? null : "https://127.0.0.1:" + port;
        }
        if (!publicAccess.httpEnabled) return null;
        if (publicAccess.httpBaseUrl != null && !publicAccess.httpBaseUrl.isBlank()) return publicAccess.httpBaseUrl;
        Integer port = advertisedPort(true, publicAccess.httpPort);
        return port == null ? null : "http://127.0.0.1:" + port;
    }

    private static Integer advertisedPort(boolean enabled, java.util.function.IntSupplier supplier) {
        if (!enabled) return null;
        try {
            int port = supplier == null ? -1 : supplier.getAsInt();
            return port > 0 ? port : null;
        } catch (RuntimeException error) {
            return null;
        }
    }

    private int positivePort(java.util.function.IntSupplier supplier) {
        Integer port = advertisedPort(true, supplier);
        return port == null ? listenPort : port;
    }

    private String localBase() { return "http://127.0.0.1:" + listenPort; }

    private String publishedRoutePath(Endpoint endpoint) {
        if (endpoint == null || !endpoint.published || endpoint.publishedSnapshot == null) return null;
        App app = requireApp(endpoint.appId);
        PublishedSnapshot snapshot = endpoint.publishedSnapshot;
        return EndpointRoutePolicy.requestPath(app.code, snapshot.pathMode, snapshot.path);
    }

    private Map<String, Object> appView(App app) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("rowVersion", app.rowVersion);
        view.put("id", app.id); view.put("name", app.name); view.put("code", app.code); view.put("endpointCount", endpoints.stream().filter(endpoint -> endpoint.appId.equals(app.id)).count()); view.put("createdAt", app.createdAt); view.put("updatedAt", app.updatedAt);
        return view;
    }

    private Map<String, Object> sourceView(Source source) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("rowVersion", source.rowVersion);
        view.put("id", source.id); view.put("name", source.name); view.put("dbType", source.dbType);
        view.put("host", source.host); view.put("port", source.port); view.put("database", source.database);
        view.put("schema", source.schema); view.put("username", source.username); view.put("options", source.options);
        view.put("status", source.status); view.put("connectedAt", source.connectedAt); view.put("references", referenceViews(source));
        view.put("createdAt", source.createdAt); view.put("updatedAt", source.updatedAt);
        return view;
    }

    private List<Map<String, Object>> referenceViews(Source source) {
        List<Map<String, Object>> refs = new ArrayList<>();
        for (Endpoint endpoint : endpoints) {
            App app = requireApp(endpoint.appId);
            if(source.id.equals(endpoint.datasourceId))refs.add(Map.of("appId",app.id,"appName",app.name,"endpointId",endpoint.id,"endpointName",endpoint.name,"path",endpoint.path,"mode",endpoint.mode,"kind","draft"));
            List<PublishedSnapshot> snapshots=new ArrayList<>(endpoint.revisionHistory);
            if(endpoint.publishedSnapshot!=null)snapshots.add(endpoint.publishedSnapshot);
            for(PublishedSnapshot revision:snapshots)if("workflow".equals(revision.mode)&&source.id.equals(revision.datasourceId))
                refs.add(Map.of("appId",app.id,"appName",app.name,"endpointId",endpoint.id,"endpointName",endpoint.name,"path",revision.path,"mode","workflow","kind","revision","revisionId",revision.revisionId));
        }
        for(JsonNode asset:sqlAssets())for(JsonNode revision:asset.path("revisions"))if(source.id.equals(revision.path("datasourceId").asString())) {
            String appId=asset.path("appId").asString();App app=requireApp(appId);
            refs.add(Map.of("appId",appId,"appName",app.name,"sqlAssetId",asset.path("id").asString(),"sqlAssetCode",asset.path("code").asString(),"sqlRevision",revision.path("revision").asInt(),"endpointName",asset.path("name").asString(),"path","","kind","sqlAsset"));
        }
        return refs;
    }

    private boolean hasCurrentTest(Endpoint endpoint) {
        return "passed".equals(endpoint.testStatus) && endpoint.testedRevisionId != null
                && endpoint.testedRevisionId.equals(endpoint.revisionId) && endpoint.testedSourceVersion != null
                && (pureScript(endpoint.mode, endpoint.sql, endpoint.responseScript) || sources.stream().anyMatch(source -> source.id.equals(endpoint.datasourceId)
                    && "connected".equals(source.status) && source.configVersion == endpoint.testedSourceVersion))
                && (!usesHttp(responseConfig(endpoint)) || currentHttpProof(endpoint));
    }

    private Map<String, Object> endpointSummary(Endpoint endpoint) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", endpoint.id); view.put("appId", endpoint.appId); view.put("name", endpoint.name);
        view.put("path", endpoint.path); view.put("method", endpoint.method); view.put("datasourceId", endpoint.datasourceId);
        putRoute(view, endpoint);
        String datasourceName = "";
        if (endpoint.datasourceId != null) {
            datasourceName = sources.stream().filter(source -> source.id.equals(endpoint.datasourceId)).map(source -> source.name).findFirst().orElse("");
        }
        view.put("datasourceName", datasourceName);
        view.put("testStatus", endpoint.testStatus);
        view.put("testCurrent", hasCurrentTest(endpoint));
        view.put("published", endpoint.published);
        view.put("publishedAt", endpoint.publishedAt);
        PublishedRouteCache.CacheMetadata cacheMetadata = cacheMetadata(endpoint);
        view.put("cacheRefreshedAt", cacheMetadata == null ? null : cacheMetadata.loadedAt());
        view.put("cacheRevisionNumber", cacheMetadata == null ? null : cacheMetadata.revisionNumber());
        view.put("responseScript", endpoint.responseScript);
        view.put("responseEncoding", endpoint.responseEncoding);
        view.put("responseShape", endpoint.responseShape == null || endpoint.responseShape.isBlank() ? "rows" : endpoint.responseShape);
        view.put("hasTemplate", endpoint.responseTemplate != null && !endpoint.responseTemplate.isBlank());
        view.put("rowVersion", endpoint.rowVersion);
        view.put("revisionId", endpoint.revisionId);
        view.put("revisionNumber", endpoint.revisionNumber);
        view.put("testedRevisionId", endpoint.testedRevisionId);
        view.put("testedRevisionNumber", endpoint.testedRevisionNumber);
        view.put("publishedRevisionId", endpoint.publishedRevisionId);
        view.put("publishedRevisionNumber", endpoint.publishedRevisionNumber);
        return view;
    }

    private Map<String, Object> endpointView(Endpoint endpoint) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", endpoint.id); view.put("appId", endpoint.appId); view.put("name", endpoint.name);
        view.put("path", endpoint.path); view.put("method", endpoint.method); view.put("contentType", endpoint.contentType);
        putRoute(view, endpoint);
        view.put("datasourceId", endpoint.datasourceId); view.put("jsonExample", endpoint.jsonExample);
        view.put("testInput", endpoint.testInput == null ? null : endpoint.testInput.deepCopy());
        view.put("selectedTables", endpoint.selectedTables.deepCopy());
        view.put("agentContext", endpoint.agentContext == null ? null : endpoint.agentContext.deepCopy());
        view.put("mode",endpoint.mode); view.put("workflow",endpoint.workflow); view.put("responseMapping",endpoint.responseMapping);
        view.put("params", endpoint.params);
        view.put("sql", endpoint.sql); view.put("timeoutSec", endpoint.timeoutSec); view.put("maxReturnRows", endpoint.maxReturnRows); view.put("maxAffectedRows", endpoint.maxAffectedRows);
        view.put("responseScript", endpoint.responseScript);
        view.put("responseEncoding", endpoint.responseEncoding);
        view.put("responseShape", endpoint.responseShape == null || endpoint.responseShape.isBlank() ? "rows" : endpoint.responseShape);
        view.put("responseTemplate", endpoint.responseTemplate == null ? "" : endpoint.responseTemplate);
        view.put("successCode", shown(endpoint.successCode, "0000"));
        view.put("successMessage", shown(endpoint.successMessage, "成功"));
        view.put("failureCode", shown(endpoint.failureCode, "9999"));
        view.put("failureMessage", shown(endpoint.failureMessage, "失败"));
        view.put("testStatus", endpoint.testStatus);
        view.put("testCurrent", hasCurrentTest(endpoint));
        view.put("testedStamp", endpoint.testedStamp);
        view.put("testedAt", endpoint.testedAt);
        view.put("testedRevisionId", endpoint.testedRevisionId);
        view.put("testedRevisionNumber", endpoint.testedRevisionNumber);
        view.put("revisionId", endpoint.revisionId);
        view.put("revisionNumber", endpoint.revisionNumber);
        view.put("outputFields", endpoint.outputFields);
        view.put("published", endpoint.published);
        view.put("publishedAt", endpoint.publishedAt);
        PublishedRouteCache.CacheMetadata cacheMetadata = cacheMetadata(endpoint);
        view.put("cacheRefreshedAt", cacheMetadata == null ? null : cacheMetadata.loadedAt());
        view.put("cacheRevisionNumber", cacheMetadata == null ? null : cacheMetadata.revisionNumber());
        view.put("publishedRevisionId", endpoint.publishedRevisionId);
        view.put("publishedRevisionNumber", endpoint.publishedRevisionNumber);
        view.put("publishedContract", publishedContract(endpoint));
        view.put("draftDiffersFromPublished", endpoint.published && endpoint.publishedStamp != null && !publishedConfigMatches(endpoint));
        view.put("callUrl", endpoint.published ? buildCallUrl(endpoint) : null);
        view.put("callUrls", endpoint.published ? callAddresses(endpoint) : null);
        view.put("rowVersion", endpoint.rowVersion);
        view.put("lastTest", endpoint.lastTest == null ? null : mapper.readTree(endpoint.lastTest));
        view.put("createdAt", endpoint.createdAt); view.put("updatedAt", endpoint.updatedAt);
        return view;
    }

    private PublishedRouteCache.CacheMetadata cacheMetadata(Endpoint endpoint) {
        if (!endpoint.published || !routeCache.enabled()) return null;
        return routeCache.metadata(publishedRoutePath(endpoint), endpoint.id).orElse(null);
    }

    /** Public request/response configuration of the active immutable revision, without execution details. */
    private Map<String, Object> publishedContract(Endpoint endpoint) {
        PublishedSnapshot snapshot = endpoint.publishedSnapshot;
        if (!endpoint.published || snapshot == null) return null;
        Map<String, Object> contract = new LinkedHashMap<>();
        contract.put("revisionId", snapshot.revisionId);
        contract.put("revisionNumber", snapshot.revisionNumber);
        if("workflow".equals(snapshot.mode)) {contract.put("mode",snapshot.mode); contract.put("workflow",snapshot.workflow); contract.put("responseMapping",snapshot.responseMapping);}
        contract.put("method", snapshot.method);
        contract.put("path", snapshot.path);
        contract.put("pathMode", snapshot.pathMode == null || snapshot.pathMode.isBlank() ? EndpointRoutePolicy.PREFIXED : snapshot.pathMode);
        contract.put("successHttpStatus", snapshot.successHttpStatus == 0 ? 200 : snapshot.successHttpStatus);
        contract.put("transport", com.lingye.server.http.EndpointTransport.stored(snapshot.transport));
        contract.put("requestPath", EndpointRoutePolicy.requestPath(requireApp(endpoint.appId).code, snapshot.pathMode, snapshot.path));
        contract.put("contentType", snapshot.contentType);
        contract.put("jsonExample", snapshot.jsonExample);
        contract.put("params", mapper.valueToTree(snapshot.params));
        contract.put("responseScript", snapshot.responseScript);
        contract.put("responseEncoding", snapshot.responseEncoding);
        contract.put("responseShape", snapshot.responseShape);
        contract.put("responseTemplate", snapshot.responseTemplate);
        contract.put("successCode", snapshot.successCode);
        contract.put("successMessage", snapshot.successMessage);
        contract.put("failureCode", snapshot.failureCode);
        contract.put("failureMessage", snapshot.failureMessage);
        return contract;
    }

    private App requireApp(String id) { return apps.stream().filter(app -> app.id.equals(id)).findFirst().orElseThrow(() -> RuleException.notFound("应用不存在")); }
    private synchronized Endpoint testConfiguration(String appId, String id) {
        Endpoint current = requireEndpoint(appId, id);
        Endpoint copy = new Endpoint(current.id,current.appId,current.name,current.path,current.method,current.contentType,
                current.datasourceId,current.jsonExample,List.copyOf(current.params),current.sql,current.timeoutSec,
                current.maxReturnRows,current.maxAffectedRows,current.createdAt);
        copy.mode=current.mode; copy.workflow=current.workflow; copy.responseMapping=current.responseMapping; copy.frozenWorkflow=current.frozenWorkflow;
        copy.revisionId=current.revisionId;
        copy.revisionNumber=current.revisionNumber;
        copy.responseShape=current.responseShape; copy.responseTemplate=current.responseTemplate;
        copy.responseScript=current.responseScript;
        copy.responseEncoding=current.responseEncoding;
        copy.successCode=current.successCode; copy.successMessage=current.successMessage;
        copy.failureCode=current.failureCode; copy.failureMessage=current.failureMessage;
        copy.pathMode=current.pathMode; copy.successHttpStatus=current.successHttpStatus; copy.transport=current.transport;
        return copy;
    }

    private synchronized Source sourceSnapshot(String id) {
        Source current = requireSource(id);
        Source copy = new Source(current.id,current.name,current.dbType,current.host,current.port,current.database,current.schema,
                current.username,current.options,current.status,current.connectedAt,current.createdAt,current.updatedAt);
        copy.passwordCipher = current.passwordCipher;
        copy.configVersion = current.configVersion;
        copy.rowVersion = current.rowVersion;
        copy.forceStale = current.forceStale;
        copy.invalidatedAt = current.invalidatedAt;
        return copy;
    }

    /** Detached authoritative credentials; auxiliary reads never hold the full catalog transaction or monitor. */
    public com.lingye.server.metadata.MetadataSource metadataSource(String id) {
        Source source = repository == null ? sourceSnapshot(id) : sourceNode(repository.readSource(id));
        if (!"PostgreSQL".equalsIgnoreCase(source.dbType)) throw RuleException.bad("表结构读取只支持 PostgreSQL");
        return new com.lingye.server.metadata.MetadataSource(source.id, source.configVersion,
                source.host, source.port, source.database, source.schema, source.username,
                secrets.decrypt(source.passwordCipher), parseOptions(source.options));
    }

    private Source requireSource(String id) { return sources.stream().filter(source -> source.id.equals(id)).findFirst().orElseThrow(() -> RuleException.notFound("数据源不存在")); }
    private Endpoint requireEndpoint(String appId, String id) { requireApp(appId); return endpoints.stream().filter(endpoint -> endpoint.appId.equals(appId) && endpoint.id.equals(id)).findFirst().orElseThrow(() -> RuleException.notFound("接口不存在")); }
        private String requiredCode(JsonNode body, String ignoreId) {
        String code = body.path("code").asString("").trim();
        if (!code.matches("[A-Za-z][A-Za-z0-9_-]*")) throw RuleException.bad("标识要用字母开头，只能含字母、数字、下划线和中划线", "code");
        if (apps.stream().anyMatch(app -> app.code.equals(code) && (ignoreId == null || !app.id.equals(ignoreId)))) throw RuleException.bad("标识已存在", "code");
        return code;
    }

    private static String requiredName(JsonNode body, String label) { String name = body.path("name").asString("").trim(); if (!NAME.matcher(name).matches()) throw RuleException.bad(label + "只接受 1 到 40 个字母、数字、_、-", "name"); return name; }
    private static String text(JsonNode body, String field, String fallback) { return body.has(field) && !body.path(field).isNull() ? body.path(field).asString(fallback == null ? "" : fallback) : fallback; }
    /** 缺省沿用当前值；JSON null 与空白串都视为未选数据源。保存和试跑必须共用，否则配置指纹对不上。 */
    private static String normalizedDatasourceId(JsonNode body, String current) {
        return body.path("datasourceId").isNull() ? null : blankToNull(body.path("datasourceId").asString(current));
    }
    private static String blankToNull(String value) { return value == null || value.isBlank() ? null : value; }
    private static int number(JsonNode body, String field, int fallback, int min, int max, String label) { if (!body.has(field) || body.path(field).isNull()) return fallback; if (!body.path(field).isNumber()) throw RuleException.bad(label + "必须是整数", field); int value = body.path(field).asInt(); if (value < min || value > max) throw RuleException.bad(label + "超出允许范围", field); return value; }
    private static List<String> strings(Object value) { if (!(value instanceof List<?> list)) return List.of(); return list.stream().map(String::valueOf).toList(); }
    private static String now() { return STAMP.format(Instant.now().atZone(TAIPEI)); }
    private static String id() { return java.util.UUID.randomUUID().toString(); }

    private void load() throws Exception {
        if (!Files.exists(file)) return;
        loadRoot((ObjectNode) mapper.readTree(Files.readString(file)));
    }

    private void loadRoot(ObjectNode root) {
        catalogExtras = root.deepCopy();
        apps.clear(); sources.clear(); endpoints.clear();
        for (JsonNode node : root.path("apps")) {
            App app = new App(node.path("id").asString(), node.path("name").asString(), node.path("code").asString(), node.path("createdAt").asString(), node.path("updatedAt").asString());
            app.rowVersion = storedRowVersion(node, 1);
            apps.add(app);
        }
        for (JsonNode node : root.path("sources")) {
            Source source = sourceNode(node);
            sources.add(source);
        }
        for (JsonNode node : root.path("endpoints")) {
            Endpoint endpoint = endpointNode(node);
            if (root.path("schemaVersion").asInt(1) < 2 && endpoint.published && endpoint.publishedSnapshot != null) {
                PublishedSnapshot snap = endpoint.publishedSnapshot;
                // Legacy live codes overrode the old snapshot. Freeze that effective behavior once; history is untouched.
                endpoint.publishedSnapshot = new PublishedSnapshot(snap.revisionId, snap.stamp, snap.method, snap.path, snap.contentType,
                        snap.datasourceId, snap.sql, snap.params, snap.timeoutSec, snap.maxReturnRows, snap.maxAffectedRows,
                        snap.responseShape, snap.responseTemplate, endpoint.successCode, endpoint.successMessage,
                        endpoint.failureCode, endpoint.failureMessage, snap.jsonExample, snap.responseEncoding);
                endpoint.publishedSnapshot.responseScript = snap.responseScript;
                endpoint.publishedSnapshot.revisionNumber = snap.revisionNumber;
                endpoint.publishedSnapshot.mode = snap.mode;
                endpoint.publishedSnapshot.workflow = snap.workflow;
                endpoint.publishedSnapshot.responseMapping = snap.responseMapping;
                endpoint.publishedSnapshot.frozenWorkflow = snap.frozenWorkflow;
                endpoint.publishedSnapshot.frozenSource = snap.frozenSource;
                endpoint.publishedSnapshot.extensions = snap.extensions;
                endpoint.publishedSnapshot.pathMode = snap.pathMode;
                endpoint.publishedSnapshot.successHttpStatus = snap.successHttpStatus;
                endpoint.publishedSnapshot.transport = snap.transport;
            }
            assignRevisionNumbers(endpoint);
            endpoints.add(endpoint);
        }
    }

    private Source sourceNode(JsonNode node) {
            Source source = new Source(node.path("id").asString(), node.path("name").asString(), node.path("dbType").asString(), node.path("host").asString(), node.path("port").asInt(), node.path("database").asString(), node.path("schema").asString(), node.path("username").asString(), node.path("options").asString(""), node.path("status").asString(), node.path("connectedAt").isNull() ? null : node.path("connectedAt").asString(), node.path("createdAt").asString(), node.path("updatedAt").asString());
            source.passwordCipher = node.path("passwordCipher").asString();
            source.forceStale = node.path("forceStale").asBoolean(false);
            source.configVersion = node.path("configVersion").asLong(1);
            source.rowVersion = storedRowVersion(node, source.configVersion);
            source.invalidatedAt = node.path("invalidatedAt").isNull() || node.path("invalidatedAt").asString().isBlank() ? null : Instant.parse(node.path("invalidatedAt").asString());
        return source;
    }

    private Endpoint endpointNode(JsonNode node) {
        List<Param> params = params(node.path("params"), false);
        List<String> fields = new ArrayList<>();
        for (JsonNode item : node.path("outputFields")) fields.add(item.asString());
        Endpoint endpoint = new Endpoint(node.path("id").asString(), node.path("appId").asString(), node.path("name").asString(), node.path("path").asString(), node.path("method").asString(), node.path("contentType").asString(), node.path("datasourceId").isNull() ? null : node.path("datasourceId").asString(), node.path("jsonExample").asString(""), params, node.path("sql").asString(""), node.path("timeoutSec").asInt(), node.path("maxReturnRows").asInt(), node.path("maxAffectedRows").asInt(), node.path("createdAt").asString());
        endpoint.testInput = testInput(node.get("testInput"));
        endpoint.selectedTables = selectedTables(node.get("selectedTables"));
        endpoint.agentContext = agentContext(node.get("agentContext"), endpoint.datasourceId);
        endpoint.mode=node.path("mode").asString("script"); endpoint.workflow=node.get("workflow"); endpoint.responseMapping=node.get("responseMapping"); endpoint.frozenWorkflow=node.get("frozenWorkflow");
        endpoint.extensions = node.isObject() ? ((ObjectNode)node).deepCopy() : null;
        endpoint.updatedAt = node.path("updatedAt").asString();
        endpoint.testedSourceVersion = node.path("testedSourceVersion").isNumber() ? node.path("testedSourceVersion").asLong() : null;
        endpoint.testStatus = node.path("testStatus").asString("untested");
        endpoint.testedStamp = node.path("testedStamp").isNull() || node.path("testedStamp").asString().isBlank() ? null : node.path("testedStamp").asString();
        endpoint.testedAt = node.path("testedAt").isNull() || node.path("testedAt").asString().isBlank() ? null : node.path("testedAt").asString();
        endpoint.testedRevisionId = node.path("testedRevisionId").isNull() || node.path("testedRevisionId").asString().isBlank() ? null : node.path("testedRevisionId").asString();
        endpoint.testedRevisionNumber = validRevisionNumber(node.get("testedRevisionNumber"));
        endpoint.revisionId = node.path("revisionId").isNull() || node.path("revisionId").asString().isBlank() ? id() : node.path("revisionId").asString();
        endpoint.revisionNumber = validRevisionNumber(node.get("revisionNumber"));
        endpoint.revisionSeq = node.path("revisionSeq").isIntegralNumber() ? Math.max(0L, node.path("revisionSeq").asLong()) : 0L;
        endpoint.outputFields = fields;
        endpoint.lastTest = node.path("lastTest").isNull() ? null : node.path("lastTest").asString();
        endpoint.published = node.path("published").asBoolean(false);
        JsonNode publishedAt = node.path("publishedAt");
        endpoint.publishedAt = publishedAt.isMissingNode() || publishedAt.isNull() || publishedAt.asString().isBlank() ? null : publishedAt.asString();
        JsonNode publishedStamp = node.path("publishedStamp");
        endpoint.publishedStamp = publishedStamp.isMissingNode() || publishedStamp.isNull() || publishedStamp.asString().isBlank() ? null : publishedStamp.asString();
        endpoint.publishedRevisionId = node.path("publishedRevisionId").isNull() || node.path("publishedRevisionId").asString().isBlank() ? null : node.path("publishedRevisionId").asString();
        endpoint.publishedRevisionNumber = validRevisionNumber(node.get("publishedRevisionNumber"));
        endpoint.responseScript = node.path("responseScript").asString("");
        endpoint.responseEncoding = node.path("responseEncoding").asString("legacy");
        endpoint.responseShape = storedShape(node);
        JsonNode template = node.path("responseTemplate");
        endpoint.responseTemplate = template.isString() ? template.asString() : "";
        endpoint.successCode = storedResult(node, "successCode", "0000");
        endpoint.successMessage = storedResult(node, "successMessage", "成功");
        endpoint.failureCode = storedResult(node, "failureCode", "9999");
        endpoint.failureMessage = storedResult(node, "failureMessage", "失败");
        endpoint.pathMode = storedMode(node);
        endpoint.successHttpStatus = storedStatus(node);
        endpoint.transport = com.lingye.server.http.EndpointTransport.stored(node);
        if (node.path("publishedSnapshot").isObject()) {
            endpoint.publishedSnapshot = readSnapshot(node.path("publishedSnapshot"));
        } else if (endpoint.published && endpoint.publishedStamp != null) {
            // 旧目录无 snapshot：用当前字段重建，保证演示已发布接口仍可调
            endpoint.publishedSnapshot = snapshotOf(endpoint, endpoint.publishedStamp);
        }
        endpoint.rowVersion = storedRowVersion(node, 1);
        endpoint.revisionHistory = new ArrayList<>();
        if (node.path("revisionHistory").isArray()) {
            for (JsonNode item : node.path("revisionHistory")) {
                if (item.isObject()) endpoint.revisionHistory.add(readSnapshot(item));
            }
        } else if (endpoint.publishedSnapshot != null && endpoint.publishedSnapshot.revisionId != null) {
            // 旧目录无历史：用已发布快照作为可回退起点
            endpoint.revisionHistory.add(endpoint.publishedSnapshot);
        }
        return endpoint;
    }

    private synchronized Set<String> livePoolKeys() {
        Set<String> keys = new java.util.HashSet<>();
        for (Source source : sources) keys.add(source.id + "@" + source.configVersion);
        for (Endpoint endpoint : endpoints) if (endpoint.published && endpoint.publishedSnapshot != null && endpoint.publishedSnapshot.frozenSource != null) {
            JsonNode frozen = endpoint.publishedSnapshot.frozenSource;
            keys.add(frozen.path("id").asString() + "@" + frozen.path("configVersion").asLong(1));
        }
        for (String key : List.copyOf(keys)) keys.add(key + "#test");
        return keys;
    }

    private void save() {
        try {
            ObjectNode root = catalogExtras == null ? mapper.createObjectNode() : catalogExtras.deepCopy();
            root.put("schemaVersion", 2);
            ArrayNode appNodes = root.putArray("apps");
            for (App app : apps) appNodes.addObject().put("id", app.id).put("name", app.name).put("code", app.code).put("createdAt", app.createdAt).put("updatedAt", app.updatedAt).put("rowVersion", app.rowVersion);
            ArrayNode sourceNodes = root.putArray("sources");
            for (Source source : sources) {
                ObjectNode node = sourceNodes.addObject();
                node.put("id", source.id).put("name", source.name).put("dbType", source.dbType).put("host", source.host).put("port", source.port).put("database", source.database).put("schema", source.schema).put("username", source.username).put("options", source.options).put("passwordCipher", source.passwordCipher).put("status", source.status).put("forceStale", source.forceStale);
                if (source.connectedAt == null) node.putNull("connectedAt"); else node.put("connectedAt", source.connectedAt);
                if (source.invalidatedAt == null) node.putNull("invalidatedAt"); else node.put("invalidatedAt", source.invalidatedAt.toString());
                node.put("configVersion", source.configVersion);
                node.put("rowVersion", source.rowVersion);
                node.put("createdAt", source.createdAt).put("updatedAt", source.updatedAt);
            }
            ArrayNode endpointNodes = root.putArray("endpoints");
            for (Endpoint endpoint : endpoints) endpointNodes.add(mapper.valueToTree(endpointRecord(endpoint)));
            (callOwner == null ? this : callOwner).pools.retainKeys(livePoolKeys());
            if (catalogSession != null) catalogSession.save(root);
            else Files.writeString(file, mapper.writeValueAsString(root));
        } catch (RuleException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("无法保存目录", e);
        }
    }

    private Map<String, Object> endpointRecord(Endpoint endpoint) {
        Map<String, Object> row = endpoint.extensions == null ? new LinkedHashMap<>() : mapper.convertValue(endpoint.extensions, OBJECT_MAP);
        row.putAll(endpointView(endpoint));
        row.remove("testCurrent");
        row.remove("publishedContract");
        row.put("lastTest", endpoint.lastTest);
        row.put("publishedStamp", endpoint.publishedStamp);
        row.put("publishedRevisionId", endpoint.publishedRevisionId);
        row.put("revisionId", endpoint.revisionId);
        row.put("revisionNumber", endpoint.revisionNumber);
        row.put("revisionSeq", endpoint.revisionSeq);
        row.put("testedAt", endpoint.testedAt);
        row.put("testedRevisionId", endpoint.testedRevisionId);
        row.put("testedRevisionNumber", endpoint.testedRevisionNumber);
        row.put("publishedRevisionNumber", endpoint.publishedRevisionNumber);
        row.put("frozenWorkflow",endpoint.frozenWorkflow);
        row.put("testedSourceVersion", endpoint.testedSourceVersion);
        row.put("rowVersion", endpoint.rowVersion);
        if (endpoint.publishedSnapshot != null) row.put("publishedSnapshot", snapshotMap(endpoint.publishedSnapshot));
        else row.remove("publishedSnapshot");
        row.remove("revisionHistory");
        if (endpoint.revisionHistory != null && !endpoint.revisionHistory.isEmpty()) {
            List<Map<String, Object>> hist = new ArrayList<>();
            for (PublishedSnapshot snap : endpoint.revisionHistory) hist.add(snapshotMap(snap));
            row.put("revisionHistory", hist);
        }
        return row;
    }

    private Map<String, Object> snapshotMap(PublishedSnapshot snap) {
        Map<String, Object> row = snap.extensions == null ? new LinkedHashMap<>() : mapper.convertValue(snap.extensions, OBJECT_MAP);
        if (snap.frozenSource != null) row.put("frozenSource", snap.frozenSource);
        row.put("revisionId", snap.revisionId);
        if (snap.revisionNumber != null) row.put("revisionNumber", snap.revisionNumber);
        row.put("mode",snap.mode); row.put("workflow",snap.workflow); row.put("responseMapping",snap.responseMapping); row.put("frozenWorkflow",snap.frozenWorkflow);
        row.put("stamp", snap.stamp);
        row.put("method", snap.method);
        row.put("path", snap.path);
        row.put("pathMode", snap.pathMode == null || snap.pathMode.isBlank() ? EndpointRoutePolicy.PREFIXED : snap.pathMode);
        row.put("successHttpStatus", snap.successHttpStatus == 0 ? 200 : snap.successHttpStatus);
        row.put("transport", com.lingye.server.http.EndpointTransport.stored(snap.transport));
        row.put("contentType", snap.contentType);
        row.put("datasourceId", snap.datasourceId);
        row.put("sql", snap.sql);
        row.put("params", snap.params);
        row.put("timeoutSec", snap.timeoutSec);
        row.put("maxReturnRows", snap.maxReturnRows);
        row.put("maxAffectedRows", snap.maxAffectedRows);
        row.put("responseScript", snap.responseScript);
        row.put("responseEncoding", snap.responseEncoding);
        row.put("responseShape", snap.responseShape);
        row.put("responseTemplate", snap.responseTemplate);
        row.put("successCode", snap.successCode);
        row.put("successMessage", snap.successMessage);
        row.put("failureCode", snap.failureCode);
        row.put("failureMessage", snap.failureMessage);
        row.put("jsonExample", snap.jsonExample);
        return row;
    }

    private PublishedSnapshot readSnapshot(JsonNode node) {
        List<Param> params = params(node.path("params"), false);
        PublishedSnapshot snapshot = new PublishedSnapshot(
                node.path("revisionId").asString(null),
                node.path("stamp").asString(null),
                node.path("method").asString("POST"),
                node.path("path").asString("/"),
                node.path("contentType").asString("application/json"),
                node.path("datasourceId").isNull() ? null : node.path("datasourceId").asString(null),
                node.path("sql").asString(""),
                List.copyOf(params),
                node.path("timeoutSec").asInt(5),
                node.path("maxReturnRows").asInt(1000),
                node.path("maxAffectedRows").asInt(1),
                storedShape(node),
                node.path("responseTemplate").asString(""),
                storedResult(node, "successCode", "0000"),
                storedResult(node, "successMessage", "成功"),
                storedResult(node, "failureCode", "9999"),
                storedResult(node, "failureMessage", "失败"),
                node.path("jsonExample").asString(""),
                node.path("responseEncoding").asString("legacy")
        );
        snapshot.responseScript=node.path("responseScript").asString("");
        snapshot.mode=node.path("mode").asString("script"); snapshot.workflow=node.get("workflow"); snapshot.responseMapping=node.get("responseMapping"); snapshot.frozenWorkflow=node.get("frozenWorkflow");
        snapshot.pathMode = storedMode(node);
        snapshot.successHttpStatus = storedStatus(node);
        snapshot.transport = com.lingye.server.http.EndpointTransport.stored(node);
        snapshot.revisionNumber = validRevisionNumber(node.get("revisionNumber"));
        snapshot.extensions = ((ObjectNode)node).deepCopy();
        if (node.path("frozenSource").isObject()) snapshot.frozenSource = ((ObjectNode) node.path("frozenSource")).deepCopy();
        return snapshot;
    }

    /** HTTP-only page: serialize its Iterable items directly; do not convert the whole body to a tree first. */
    public Map<String, Object> listCallLogsStreamed(String appId, String endpointId, String outcome,
            String appKeyword, String endpointKeyword, String payloadKeyword, String requestKeyword, String responseKeyword,
            String startTime, String endTime, String limit, String offset) {
        return listCallLogsLocal(appId, endpointId, outcome, appKeyword, endpointKeyword, payloadKeyword, requestKeyword, responseKeyword,
                startTime, endTime, limit, offset, true);
    }

    /** HTTP-only counterpart of listCalls; the direct API retains detached eager List semantics. */
    public Map<String, Object> listCallsStreamed(String appId, String endpointId, int limit, int offset) {
        int safeLimit = limit < 1 ? 50 : Math.min(limit, 200);
        return pageCalls(selectCalls(appId, endpointId, ""), safeLimit, Math.max(0, offset), false, true);
    }

    public Map<String, Object> listCalls(String appId, String endpointId, int limit, int offset) { return listCallsLocal(appId, endpointId, limit, offset); }
    public Map<String, Object> listCallLogs(String appId, String endpointId, String outcome, String limit, String offset) {
        return listCallLogsLocal(appId, endpointId, outcome, limit, offset);
    }
    public Map<String, Object> listCallLogs(String appId, String endpointId, String outcome, String appKeyword, String endpointKeyword, String payloadKeyword, String startTime, String endTime, String limit, String offset) {
        return listCallLogsLocal(appId, endpointId, outcome, appKeyword, endpointKeyword, payloadKeyword, startTime, endTime, limit, offset);
    }
    public Map<String, Object> listCallLogs(String appId, String endpointId, String outcome, String appKeyword, String endpointKeyword, String payloadKeyword, String requestKeyword, String responseKeyword, String startTime, String endTime, String limit, String offset) {
        return listCallLogsLocal(appId, endpointId, outcome, appKeyword, endpointKeyword, payloadKeyword, requestKeyword, responseKeyword, startTime, endTime, limit, offset);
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
        if (!routeCache.enabled()) throw new RuleException(503, "已发布接口缓存未启用", null, null, null, RuleException.newErrorId(), "ROUTE_CACHE_UNAVAILABLE");
        return catalogRead(current -> {
            Endpoint endpoint = current.requireEndpoint(appId, id);
            String path = current.publishedRoutePath(endpoint);
            if (path == null) throw RuleException.bad("接口当前未发布");
            PublishedRouteCache.RefreshResult refreshed = routeRecovery.recoverNow();
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("cacheReady", refreshed.cacheReady()); result.put("requestPath", path);
            result.put("message", refreshed.cacheReady() ? "接口缓存已刷新" : "接口缓存同步未完成，将自动恢复");
            if (refreshed.cacheReady()) routeCache.metadata(path, endpoint.id).ifPresent(metadata -> {
                result.put("cacheRefreshedAt", metadata.loadedAt());
                result.put("cacheRevisionNumber", metadata.revisionNumber());
            });
            return result;
        });
    }
    public Map<String, Object> refreshPublishedRouteCache() {
        if (!routeCache.enabled()) throw new RuleException(503, "已发布接口缓存未启用", null, null, null, RuleException.newErrorId(), "ROUTE_CACHE_UNAVAILABLE");
        PublishedRouteCache.RefreshResult result = routeRecovery.recoverNow();
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("cacheReady", result.cacheReady()); response.put("written", result.written());
        response.put("failed", result.failed()); response.put("namespace", result.namespace());
        response.put("message", result.cacheReady() ? "已完成全部接口缓存刷新" : "全量缓存刷新失败");
        return response;
    }
    public Map<String, Object> publishedRouteCacheStatus() { return routeCache.status(); }
    public Map<String, Object> rollback(String appId, String id, JsonNode body) { return catalogOperation(() -> rollbackLocal(appId, id, body)); }
    public Map<String, Object> rollbackAndPublish(String appId, String id, JsonNode body) {
        Map<String, Object> result = catalogOperation(() -> rollbackAndPublishLocal(appId, id, body));
        if (Boolean.TRUE.equals(result.get("cacheReady")) && routeCache.enabled()) {
            Object path = result.get("requestPath");
            if (path != null) {
                routeCache.metadata(String.valueOf(path), id).ifPresent(metadata -> {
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
    private ArrayNode sqlAssets() {
        if(catalogExtras==null)catalogExtras=mapper.createObjectNode();
        if(!catalogExtras.path("sqlAssets").isArray())catalogExtras.putArray("sqlAssets");
        return (ArrayNode)catalogExtras.get("sqlAssets");
    }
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
        for(Endpoint e:endpoints)if(e.appId.equals(appId)){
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
        return p.execute(source,r.path("sql").asString(),"POST",WorkflowEngine.parameters(r.path("params")),payload(body.path("payload")),5,1000,1000,new ResponseRenderer.Config("rows","","0000","成功","9999","失败","structured"));
    });}
    private static Map<String,Object> rawQuery(String query) {
        Map<String,Object> result=new LinkedHashMap<>();if(query==null||query.isBlank())return result;
        for(String pair:query.split("&")){String[] kv=pair.split("=",2);String key=java.net.URLDecoder.decode(kv[0],StandardCharsets.UTF_8);if(result.containsKey(key))throw RuleException.bad("查询参数不可重复："+key);result.put(key,java.net.URLDecoder.decode(kv.length==2?kv[1]:"",StandardCharsets.UTF_8));}return result;
    }
    private Map<String,Object> workflowTestResult(WorkflowEngine.Result r, int successStatus) {
        Map<String,Object> out=new LinkedHashMap<>();out.put("committed",r.committed());out.put("rolledBack",r.rolledBack());out.put("transactionStatus",r.transactionStatus());out.put("outcome",r.ok()?"passed":"unknown".equals(r.transactionStatus())?"unknown":"failed");out.put("testedAt",now());out.put("limitExceeded","TIMEOUT".equals(r.code())?"timeout":null);out.put("statements",List.of());out.put("outputFields",List.of());out.put("workflowSteps",r.steps());out.put("failedStep",r.failedStep());out.put("code",r.code());out.put("message",r.error());out.put("responsePreview",renderer.preview(r.ok()?successStatus:"TIMEOUT".equals(r.code())?504:"unknown".equals(r.transactionStatus())?500:400,r.ok()?r.body():Map.of("message",r.error()==null?"执行失败":r.error())));return out;
    }
    private static Map<String,Object> workflowContext(String requestId,String method,String path) {
        return Map.of("requestId",com.lingye.server.support.RequestIds.resolve(requestId),"method",method,"path",path,"serverTime",Instant.now().toString());
    }
    private WorkflowEngine.Result executeWorkflowTest(JsonNode plan, WorkflowEngine.Request request, ScriptExecutor.Limits limits, Source source, String encoding, long deadline) {
        SqlSession session;
        try { session = openSession(source, limits.timeoutSeconds(), deadline); }
        catch (RuleException error) { if (sourceBusy(error)) throw error; return new WorkflowEngine.Result(false, false, false, "not_started", null, List.of(), null, error.getMessage(), error.resolvedCode()); }
        return WorkflowEngine.execute(plan, request, limits, session, false, encoding, deadline);
    }
    private Map<String,Object> testWorkflow(String appId,String id,JsonNode body,Endpoint saved,String requestId) {
        ObjectNode merged=mapper.valueToTree(endpointView(saved));for(var entry:body.properties())merged.set(entry.getKey(),entry.getValue());
        Endpoint temporary=endpointFrom(appId,id,merged,saved);Source source=sourceSnapshot(temporary.datasourceId);long version=source.configVersion;
        Map<String,Object> requestBody=payload(body.path("payload"));Map<String,Object> query=body.path("query").isObject()?payload(body.path("query")):"GET".equals(temporary.method)?requestBody:Map.of();
        long deadline=operationDeadline(temporary.timeoutSec);
        String requestPath=EndpointRoutePolicy.requestPath(requireApp(appId).code,temporary.pathMode,temporary.path);
        var result=workflowTestResult(executeWorkflowTest(temporary.frozenWorkflow,new WorkflowEngine.Request(requestBody,query,payload(body.path("headers")),workflowContext(requestId,temporary.method,requestPath)),new ScriptExecutor.Limits(temporary.timeoutSec,temporary.maxReturnRows,temporary.maxAffectedRows),source,temporary.responseEncoding,deadline),temporary.successHttpStatus);
        return catalogOperation(()->{synchronized(this){Endpoint current=requireEndpoint(appId,id);
            boolean matches=Objects.equals(current.revisionId,saved.revisionId)&&configStamp(temporary).equals(configStamp(current))&&!body.path("draft").asBoolean(false)&&(!body.has("revisionId")||saved.revisionId.equals(body.path("revisionId").asString()))&&sources.stream().anyMatch(s->s.id.equals(temporary.datasourceId)&&s.configVersion==version&&"connected".equals(s.status));
            result.put("draft",!matches);result.put("revisionId",saved.revisionId);result.put("revisionNumber",saved.revisionNumber);result.put("testedRevisionId",matches?current.revisionId:null);result.put("testedRevisionNumber",matches?current.revisionNumber:null);
            if(matches){current.testStatus=String.valueOf(result.get("outcome"));current.testedAt=String.valueOf(result.get("testedAt"));current.testedRevisionId=current.revisionId;current.testedRevisionNumber=current.revisionNumber;current.testedStamp=current.revisionId;current.testedSourceVersion=version;
                Map<String,Object> summary=new LinkedHashMap<>(result);summary.remove("responsePreview");summary.remove("workflowSteps");current.lastTest=mapper.writeValueAsString(summary);save();}
            return result;
        }});
    }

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
            return idempotentInvocation(method, rawPath, rawBody, query, headers,
                    attempt -> invocationOperation(method, rawPath, p -> p.openHttpLocal(method, rawPath, rawBody, address, query, headers, requestId, lane, attempt)));
        }
        return invocationOperation(method, rawPath, p -> {
            if (p.transportDenied(lane, method, rawPath)) return p.missingInterface();
            return p.idempotentInvocation(method, rawPath, rawBody, query, headers,
                    attempt -> p.openHttpLocal(method, rawPath, rawBody, address, query, headers, requestId, lane, attempt));
        });
    }
    public InvocationResponse openPrepared(String method, String rawPath, JsonNode body, String query, Map<String, Object> headers, String address, String requestId) {
        return openPrepared(com.lingye.server.http.InvocationChannel.LOCAL, method, rawPath, body, query, headers, address, requestId);
    }
    public InvocationResponse openPrepared(com.lingye.server.http.InvocationChannel channel, String method, String rawPath, JsonNode body, String query, Map<String, Object> headers, String address, String requestId) {
        com.lingye.server.http.InvocationChannel lane = channel == null ? com.lingye.server.http.InvocationChannel.LOCAL : channel;
        java.util.function.Function<ExecutionAttempt, InvocationResponse> invocation = attempt -> invocationOperation(method, rawPath, p -> {
            try {
                return p.dispatch(method, rawPath, body == null ? p.mapper.createObjectNode() : body, null, address, query, headers, requestId, lane, attempt);
            } catch (RuleException e) {
                RuleException err = e.errorId == null ? e.withErrorId() : e;
                Object shell = err.responseShell != null ? err.responseShell : p.failureShell(null, err);
                return new InvocationResponse(err.status, shell);
            }
        });
        if (lane == com.lingye.server.http.InvocationChannel.LOCAL) {
            return idempotentInvocation(method, rawPath, body == null ? "{}" : mapper.writeValueAsString(body), query, headers, invocation);
        }
        return invocationOperation(method, rawPath, p -> {
            if (p.transportDenied(lane, method, rawPath)) return p.missingInterface();
            return p.idempotentInvocation(method, rawPath, body == null ? "{}" : mapper.writeValueAsString(body), query, headers,
                    attempt -> {
                        try {
                            return p.dispatch(method, rawPath, body == null ? p.mapper.createObjectNode() : body, null, address, query, headers, requestId, lane, attempt);
                        } catch (RuleException e) {
                            RuleException err = e.errorId == null ? e.withErrorId() : e;
                            Object shell = err.responseShell != null ? err.responseShell : p.failureShell(null, err);
                            return new InvocationResponse(err.status, shell);
                        }
                    });
        });
    }

    private InvocationResponse idempotentInvocation(String method, String path, String body, String query,
            Map<String, Object> headers, java.util.function.Function<ExecutionAttempt, InvocationResponse> invocation) {
        try {
            var identity = com.lingye.server.http.InvocationRequestIdentity.prepare(method, path, body, query, headers, requireIdempotencyKey);
            if (identity == null) return invocation.apply(null);
            var result = invocationIdempotency().execute(identity.scope(), identity.key(), identity.fingerprint(), attempt -> {
                InvocationResponse response;
                try { response = invocation.apply(attempt); }
                catch (RuleException error) {
                    RuleException numbered = error.withErrorId();
                    response = new InvocationResponse(error.status,
                            numbered.responseShell == null ? failureShell(null, numbered) : numbered.responseShell);
                }
                ResponseBudget.configured().check(mapper, response.body());
                return new com.lingye.server.idempotency.InvocationIdempotency.StoredResponse(
                        response.status(), mapper.writeValueAsString(response.body()));
            });
            return new InvocationResponse(result.status(), mapper.readTree(result.body()));
        } catch (RuleException error) {
            RuleException numbered = error.withErrorId();
            return new InvocationResponse(numbered.status,
                    numbered.responseShell == null ? failureShell(null, numbered) : numbered.responseShell);
        }
    }

    private com.lingye.server.idempotency.InvocationIdempotency invocationIdempotency() {
        var current = invocationIdempotency.get();
        if (current != null) return current;
        synchronized (invocationIdempotency) {
            current = invocationIdempotency.get();
            if (current == null) {
                var limits = com.lingye.server.idempotency.IdempotencyLimits.configured();
                com.lingye.server.idempotency.InvocationIdempotencyStore store =
                        repository instanceof com.lingye.server.store.PostgresCatalogRepository postgres
                        ? new com.lingye.server.idempotency.PostgresInvocationIdempotencyStore(postgres.maintenanceDataSource(), limits)
                        : new com.lingye.server.idempotency.FileInvocationIdempotencyStore(dataDir.resolve("invocation-idempotency"), limits);
                current = new com.lingye.server.idempotency.InvocationIdempotency(store, secrets, limits);
                invocationIdempotency.set(current);
            }
            return current;
        }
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
        result.put("automaticRetryAllowed", false);
        return result;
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

    public static final class App {
        public final String id; public String name; public String code; public long rowVersion = 1L; public final String createdAt; public String updatedAt;
        App(String id, String name, String code, String createdAt) { this(id, name, code, createdAt, createdAt); }
        App(String id, String name, String code, String createdAt, String updatedAt) { this.id = id; this.name = name; this.code = code; this.createdAt = createdAt; this.updatedAt = updatedAt; }
    }

    public static final class Source {
        public final String id; public String name; public String dbType; public String host; public int port; public String database; public String schema; public String username; public String options; public long configVersion = 1; public long rowVersion = 1L; public String passwordCipher = ""; public String status = "untested"; public boolean forceStale; public Instant invalidatedAt; public String connectedAt; public final String createdAt; public String updatedAt;
        Source(String id, Draft draft, String now) { this(id, draft.name, draft.dbType, draft.host, draft.port, draft.database, draft.schema, draft.username, draft.options, "untested", null, now, now); }
        Source(String id, String name, String dbType, String host, int port, String database, String schema, String username, String options, String status, String connectedAt, String createdAt, String updatedAt) { this.id = id; this.name = name; this.dbType = dbType; this.host = host; this.port = port; this.database = database; this.schema = schema; this.username = username; this.options = options; this.status = status; this.connectedAt = connectedAt; this.createdAt = createdAt; this.updatedAt = updatedAt; }
    }

    public record Param(String sourceKey, String name, String type, boolean required, boolean nullable,
                        boolean hasDefault, Object defaultValue, String description, Object exampleValue, String itemType,
                        String requestPath) {
        public Param {
            if (requestPath != null && requestPath.isBlank()) requestPath = null;
        }

        public Param(String sourceKey, String name, String type, boolean required, boolean nullable,
                     boolean hasDefault, Object defaultValue, String description, Object exampleValue, String itemType) {
            this(sourceKey, name, type, required, nullable, hasDefault, defaultValue, description, exampleValue, itemType, null);
        }

        public Param(String sourceKey, String name, String type, boolean required) {
            this(sourceKey, name, type, required, !required, false, null, "", null, null, null);
        }

        /** 未配置路径时与增加该字段之前的文本一致，避免空路径单独制造新修订。 */
        @Override public String toString() {
            String text = "Param[sourceKey=" + sourceKey + ", name=" + name + ", type=" + type
                    + ", required=" + required + ", nullable=" + nullable + ", hasDefault=" + hasDefault
                    + ", defaultValue=" + defaultValue + ", description=" + description
                    + ", exampleValue=" + exampleValue + ", itemType=" + itemType;
            if (requestPath != null) text += ", requestPath=" + requestPath;
            return text + "]";
        }
    }
    private record Draft(String name, String dbType, String host, int port, String database, String schema, String username, String password, String options) {}
    private record Proof(String fingerprint, Instant at) {}
    /** 只在 Java 传输层使用，禁止写进业务响应。 */
    public record InvocationResponse(int status, Object body) {}
    private static final class CallHit {
        boolean recordable;
        String appId;
        String appCode;
        String appName;
        String endpointId;
        String endpointName;
        String method;
        String path;
        String revisionId;
        Long revisionNumber;
        App app; Endpoint endpoint; PublishedSnapshot snap; String requestPath;
    }
    private static final class RouteChoice {
        String key;
        final List<Endpoint> methodHits = new ArrayList<>();
        Endpoint wrongMethod;
        boolean denied;
    }
    private static final class PublicAccess {
        volatile String httpsBaseUrl;
        volatile boolean httpsEnabled;
        volatile java.util.function.IntSupplier httpsPort = () -> -1;
        volatile String httpBaseUrl;
        volatile boolean httpEnabled;
        volatile java.util.function.IntSupplier httpPort = () -> -1;
    }
    private static final class PublishedMemory {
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
            revisionHistory = copyHistory(endpoint.revisionHistory);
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
            endpoint.revisionHistory = copyHistory(revisionHistory);
        }
    }

    public static final class Endpoint {
        public ArrayNode selectedTables = new ObjectMapper().createArrayNode();
        public ObjectNode agentContext;
        public ObjectNode testInput;
        public String mode="script"; public JsonNode workflow, responseMapping, frozenWorkflow;
        private ObjectNode extensions;
        public final String id; public final String appId; public String name; public String path; public String pathMode = EndpointRoutePolicy.PREFIXED; public int successHttpStatus = 200; public String transport = com.lingye.server.http.EndpointTransport.HTTPS; public String method; public String contentType; public String datasourceId; public String jsonExample; public List<Param> params; public String sql; public int timeoutSec; public int maxReturnRows; public int maxAffectedRows; public String testStatus = "untested"; public String testedStamp; public String testedAt; public Long testedSourceVersion; public String testedRevisionId; public Long testedRevisionNumber; public String revisionId; public Long revisionNumber; public long revisionSeq; public List<String> outputFields = List.of(); public String lastTest; public boolean published; public String publishedAt; public String publishedStamp; public String publishedRevisionId; public Long publishedRevisionNumber; public PublishedSnapshot publishedSnapshot; public String responseScript = ""; public String responseEncoding = "legacy"; public String responseShape = "rows"; public String responseTemplate = ""; public String successCode = "0000"; public String successMessage = "成功"; public String failureCode = "9999"; public String failureMessage = "失败"; public String createdAt; public String updatedAt; public long rowVersion = 1L; public List<PublishedSnapshot> revisionHistory = new ArrayList<>();
        Endpoint(String id, String appId, String name, String path, String method, String contentType, String datasourceId, String jsonExample, List<Param> params, String sql, int timeoutSec, int maxReturnRows, int maxAffectedRows, String createdAt) { this.id = id; this.appId = appId; this.name = name; this.path = path; this.method = method; this.contentType = contentType; this.datasourceId = datasourceId; this.jsonExample = jsonExample; this.params = params; this.sql = sql; this.timeoutSec = timeoutSec; this.maxReturnRows = maxReturnRows; this.maxAffectedRows = maxAffectedRows; this.createdAt = createdAt; this.updatedAt = createdAt; this.revisionId = java.util.UUID.randomUUID().toString(); this.rowVersion = 1L; this.revisionHistory = new ArrayList<>(); }
    }

    /** 发布时不可变调用快照（单次调用只用这份）。 */
    public static final class PublishedSnapshot {
        public String mode="script"; public JsonNode workflow, responseMapping, frozenWorkflow;
        private ObjectNode frozenSource;
        private ObjectNode extensions;
        public Long revisionNumber;
        public String pathMode = EndpointRoutePolicy.PREFIXED;
        public int successHttpStatus = 200;
        public String transport = com.lingye.server.http.EndpointTransport.HTTPS;
        public String responseScript = ""; public final String revisionId; public final String stamp; public final String method; public final String path; public final String contentType; public final String datasourceId; public final String sql; public final List<Param> params; public final int timeoutSec; public final int maxReturnRows; public final int maxAffectedRows; public final String responseEncoding; public final String responseShape; public final String responseTemplate; public final String successCode; public final String successMessage; public final String failureCode; public final String failureMessage; public final String jsonExample;
        public PublishedSnapshot(String revisionId, String stamp, String method, String path, String contentType, String datasourceId, String sql, List<Param> params, int timeoutSec, int maxReturnRows, int maxAffectedRows, String responseShape, String responseTemplate, String successCode, String successMessage, String failureCode, String failureMessage, String jsonExample, String responseEncoding) {
            this.revisionId = revisionId; this.stamp = stamp; this.method = method; this.path = path; this.contentType = contentType; this.datasourceId = datasourceId; this.sql = sql; this.params = params; this.timeoutSec = timeoutSec; this.maxReturnRows = maxReturnRows; this.maxAffectedRows = maxAffectedRows; this.responseShape = responseShape; this.responseTemplate = responseTemplate; this.successCode = successCode; this.successMessage = successMessage; this.failureCode = failureCode; this.failureMessage = failureMessage; this.jsonExample = jsonExample; this.responseEncoding = responseEncoding;
        }
    }

    private record TrialRequest(Map<String, Object> payload, Map<String, Object> headers, Map<String, Object> query, boolean allowExternalCalls) {}

    /** 试运行开始前复制的快照。执行期间草稿、发布和路由可以变化，这份副本不变。 */
    private static final class RevisionTrial {
        final String revisionId;
        final Long revisionNumber;
        final boolean published;
        final boolean currentDraft;
        final String mode;
        final String method;
        final String path;
        final String pathMode;
        final int successHttpStatus;
        final String transport;
        final String requestPath;
        final String contentType;
        final String datasourceId;
        final String datasourceName;
        final String jsonExample;
        final List<Param> params;
        final String responseEncoding;
        final String responseShape;
        final String responseTemplate;
        final String responseScript;
        final String successCode;
        final String successMessage;
        final String failureCode;
        final String failureMessage;
        final String createdAt;
        final String publishedAt;
        final String sql;
        final int timeoutSec;
        final int maxReturnRows;
        final int maxAffectedRows;
        final JsonNode plan;
        final String planProblem;
        final Source source;
        final String sourceProblem;
        final ResponseRenderer.Config response;

        RevisionTrial(String revisionId, Long revisionNumber, boolean published, boolean currentDraft, String mode, String method, String path,
                      String pathMode, int successHttpStatus, String transport, String requestPath, String contentType, String datasourceId, String datasourceName,
                      String jsonExample, List<Param> params, String responseEncoding, String responseShape, String responseTemplate, String responseScript,
                      String successCode, String successMessage, String failureCode, String failureMessage, String createdAt, String publishedAt,
                      String sql, int timeoutSec, int maxReturnRows, int maxAffectedRows, JsonNode plan, String planProblem, Source source, String sourceProblem) {
            this.revisionId = revisionId;
            this.revisionNumber = revisionNumber;
            this.published = published;
            this.currentDraft = currentDraft;
            this.mode = mode;
            this.method = method;
            this.path = path;
            this.pathMode = pathMode;
            this.successHttpStatus = successHttpStatus;
            this.transport = transport;
            this.requestPath = requestPath;
            this.contentType = contentType;
            this.datasourceId = datasourceId;
            this.datasourceName = datasourceName;
            this.jsonExample = jsonExample;
            this.params = params;
            this.responseEncoding = responseEncoding;
            this.responseShape = responseShape;
            this.responseTemplate = responseTemplate;
            this.responseScript = responseScript;
            this.successCode = successCode;
            this.successMessage = successMessage;
            this.failureCode = failureCode;
            this.failureMessage = failureMessage;
            this.createdAt = createdAt;
            this.publishedAt = publishedAt;
            this.sql = sql;
            this.timeoutSec = timeoutSec;
            this.maxReturnRows = maxReturnRows;
            this.maxAffectedRows = maxAffectedRows;
            this.plan = plan;
            this.planProblem = planProblem;
            this.source = source;
            this.sourceProblem = sourceProblem;
            String shape = responseShape == null || responseShape.isBlank() ? "rows" : responseShape;
            String encoding = responseEncoding == null || responseEncoding.isBlank() ? "legacy" : responseEncoding;
            this.response = new ResponseRenderer.Config(shape, responseTemplate == null ? "" : responseTemplate, successCode, successMessage, failureCode, failureMessage, encoding, responseScript);
        }
    }

    /** 观察试运行事务有没有真正回滚。commit 被拒绝，避免内部测试留下业务写入。 */
    private static final class RollbackProbe implements SqlSession {
        private final SqlSession delegate;
        private boolean closed;
        boolean attempted;
        boolean ok = true;

        RollbackProbe(SqlSession delegate) { this.delegate = delegate; }

        public void setResponseEncoding(String encoding) { delegate.setResponseEncoding(encoding); }
        public void setDeadlineNanos(long deadline) { delegate.setDeadlineNanos(deadline); }
        public void begin(int timeoutSeconds) { delegate.begin(timeoutSeconds); }
        public SqlSession.QueryResult execute(String sql, List<Object> params, int timeoutSeconds, int maxRows) { return delegate.execute(sql, params, timeoutSeconds, maxRows); }
        public void commit() {
            attempted = true;
            ok = false;
            try { delegate.rollback(); } catch (RuntimeException ignored) {}
            throw new com.lingye.server.sql.SqlFault(com.lingye.server.sql.SqlFault.Kind.COMMIT_UNCONFIRMED, "版本试运行不能提交");
        }
        public boolean rollback() {
            attempted = true;
            try {
                ok = delegate.rollback();
            } catch (RuntimeException error) {
                ok = false;
                throw error;
            }
            return ok;
        }
        public void close() {
            if (closed) return;
            closed = true;
            delegate.close();
        }
    }
}
