package com.lingye.server.cache;

import com.lingye.server.RuleException;
import com.lingye.server.contract.EndpointRoutePolicy;
import com.lingye.server.datasource.SecretBox;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.Clock;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Supplier;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/** Strict Redis-only runtime source for published route snapshots. */
public final class PublishedRouteCache implements AutoCloseable {
    public record RefreshResult(boolean cacheReady, int written, int failed, String namespace) {}
    public record CacheMetadata(String loadedAt, Long revisionNumber) {}
    private static final String ROUTE_CACHE_UNAVAILABLE = "ROUTE_CACHE_UNAVAILABLE";
    private final PublishedRouteCacheConfig config;
    private final SecretBox secrets;
    private final ObjectMapper mapper;
    private final PublishedRouteCacheStore store;
    private final ConcurrentHashMap<String, CompletableFuture<Void>> singleFlights = new ConcurrentHashMap<>();
    private final AtomicLong hits = new AtomicLong(), misses = new AtomicLong(), backfills = new AtomicLong(), waiters = new AtomicLong();
    private final AtomicLong failures = new AtomicLong(), invalidations = new AtomicLong(), epochConflicts = new AtomicLong();
    private final AtomicLong rebuilds = new AtomicLong(), rebuildFailures = new AtomicLong();
    private final RouteCacheNamespaceCollector collector;
    private volatile boolean recoveryRequired;
    private volatile Instant lastFailureAt;
    private volatile Instant lastRebuildAt;
    private volatile long lastRebuildDurationMs = -1;
    private volatile int lastRebuildRouteCount;
    private volatile int lastRebuildWritten;
    private volatile int lastRebuildFailed;

    public PublishedRouteCache(PublishedRouteCacheConfig config, SecretBox secrets, ObjectMapper mapper, PublishedRouteCacheStore store) {
        this(config, secrets, mapper, store, Clock.systemUTC());
    }
    public PublishedRouteCache(PublishedRouteCacheConfig config, SecretBox secrets, ObjectMapper mapper, PublishedRouteCacheStore store, Clock clock) {
        this.config = config == null ? PublishedRouteCacheConfig.disabled() : config;
        this.secrets = secrets;
        this.mapper = mapper == null ? new ObjectMapper() : mapper;
        this.store = store;
        this.collector = new RouteCacheNamespaceCollector(store, this.config, clock);
        if (this.config.enabled() && (this.secrets == null || this.store == null)) throw new IllegalArgumentException("Redis 缓存缺少密钥或存储后端");
    }
    public static PublishedRouteCache disabled() { return new PublishedRouteCache(PublishedRouteCacheConfig.disabled(), null, new ObjectMapper(), null); }
    public boolean enabled() { return config.enabled(); }

    public ObjectNode resolve(String requestPath) {
        if (!enabled()) throw unavailable("已发布接口缓存未启用", null);
        String path = normalize(requestPath);
        try {
            long epoch = catalogEpoch();
            requireUnfenced();
            String namespace = store.get(activeKey()).orElseThrow(() -> unavailable("已发布接口缓存尚未就绪", null));
            String hash = hash(path);
            if (store.get(invalidKey(namespace, hash)).isPresent())
                throw unavailable("已发布接口缓存正在失效，请先刷新缓存", null);
            Optional<String> payload = store.get(routeKey(namespace, hash));
            if (payload.isEmpty()) {
                misses.incrementAndGet();
                if (!store.get(knownKey(namespace, hash)).isPresent()) throw RuleException.notFound("没有这个接口");
                markRecoveryRequired();
                throw unavailable("已发布接口缓存缺失，等待自动恢复", null);
            }
            ObjectNode root = decode(payload.get(), path);
            if (catalogEpoch() != epoch) throw unavailable("接口配置已变化，请稍后重试", null);
            requireUnfenced();
            hits.incrementAndGet();
            return root.deepCopy();
        } catch (RuleException error) { throw error; }
        catch (RuntimeException error) { markRecoveryRequired(); failures.incrementAndGet(); lastFailureAt = Instant.now(); throw unavailable("已发布接口缓存不可用，请稍后刷新缓存", error); }
    }

    public void refreshAfterCommit(String requestPath, Supplier<ObjectNode> authoritativeLoad) {
        if (!enabled()) return;
        String path = normalize(requestPath);
        CompletableFuture<Void> existing = singleFlights.get(path);
        if (existing != null) { waiters.incrementAndGet(); existing.join(); return; }
        CompletableFuture<Void> created = new CompletableFuture<>();
        existing = singleFlights.putIfAbsent(path, created);
        if (existing != null) { waiters.incrementAndGet(); existing.join(); return; }
        try { refreshOne(path, authoritativeLoad); created.complete(null); }
        catch (RuntimeException error) { created.completeExceptionally(error); throw error; }
        finally { singleFlights.remove(path, created); }
    }

    private void refreshOne(String path, Supplier<ObjectNode> authoritativeLoad) {
        String namespace = activeNamespaceOrCreate();
        String lock = leaseKey("route:" + hash(path));
        String token = UUID.randomUUID().toString();
        boolean owner = false;
        try {
            requireUnfenced();
            long epoch = catalogEpoch();
            owner = store.tryAcquire(lock, token, config.lease());
            if (!owner) {
                waiters.incrementAndGet(); sleep(config.leaseWait()); requireUnfenced();
                if (store.get(routeKey(namespace, hash(path))).isPresent()) return;
                throw unavailable("接口缓存正在刷新，请稍后重试", null);
            }
            ObjectNode root = authoritativeLoad.get();
            var expected = guards(null, epoch); expected.put(activeKey(), namespace); expected.put(lock, token);
            if (!store.compareAndWrite(expected, Map.of(routeKey(namespace, hash(path)), encode(path, root)), Set.of(), config.ttl()))
                throw unavailable("接口配置已变化，请稍后重试", null);
            if (!store.compareAndWrite(expected, Map.of(knownKey(namespace, hash(path)), "1"), Set.of(invalidKey(namespace, hash(path))), Duration.ZERO))
                throw unavailable("接口配置已变化，请稍后重试", null);
            backfills.incrementAndGet();
        } catch (RuleException error) { throw error; }
        catch (RuntimeException error) { markRecoveryRequired(); failures.incrementAndGet(); lastFailureAt = Instant.now(); throw unavailable("接口缓存刷新失败，等待自动恢复", error); }
        finally { if (owner) store.release(lock, token); }
    }

    public void invalidateAfterCommit(String requestPath) {
        if (!enabled()) return;
        try {
            requireUnfenced();
            long epoch = catalogEpoch();
            String namespace = store.get(activeKey()).orElse(null);
            if (namespace == null) return;
            String hash = hash(normalize(requestPath));
            var expected = guards(null, epoch); expected.put(activeKey(), namespace);
            if (!store.compareAndWrite(expected, Map.of(invalidKey(namespace, hash), "1"),
                    Set.of(routeKey(namespace, hash), knownKey(namespace, hash)), Duration.ZERO))
                throw unavailable("接口配置已变化，请稍后重试", null);
            invalidations.incrementAndGet();
        } catch (RuleException error) { throw error; }
        catch (RuntimeException error) { markRecoveryRequired(); throw unavailable("接口缓存失效失败，等待自动恢复", error); }
    }

    public void apply(RouteCacheMutationJournal journal, Function<String, ObjectNode> authoritativeLoad) {
        if (!enabled() || journal == null || journal.isEmpty()) return;
        for (String path : journal.invalidatePaths()) invalidateAfterCommit(path);
        for (String path : journal.refreshPaths()) refreshAfterCommit(path, () -> authoritativeLoad.apply(path));
    }

    public RefreshResult rebuildAll(Supplier<Map<String, ObjectNode>> authoritativeLoad) {
        if (!enabled()) return new RefreshResult(true, 0, 0, null);
        String token = UUID.randomUUID().toString(), lock = leaseKey("rebuild");
        if (!store.tryAcquire(lock, token, config.lease())) throw unavailable("已有全量缓存刷新正在进行", null);
        try {
            for (int attempt = 0; attempt < 2; attempt++) {
                requireUnfenced();
                var expected = guards(null, catalogEpoch()); expected.put(lock, token);
                RefreshResult result = buildAndActivate(authoritativeLoad, expected, lock, token, () -> {});
                if (result.cacheReady()) return result;
            }
            return new RefreshResult(false, 0, 1, null);
        } finally { store.release(lock, token); }
    }

    /** Only call while holding the catalog writer transaction lock. The fence has no expiry. */
    public void establishSynchronizationFence(String token) {
        if (!enabled()) return;
        markRecoveryRequired();
        try {
            for (int attempt = 0; attempt < 8; attempt++) {
                String before = store.get(epochKey()).orElse(null);
                long next = before == null ? 1 : Math.addExact(Long.parseLong(before), 1);
                var expected = new LinkedHashMap<String, String>(); expected.put(epochKey(), before);
                if (store.compareAndWrite(expected, Map.of(fenceKey(), token, epochKey(), Long.toString(next)), Set.of(), Duration.ZERO)) return;
            }
            throw unavailable("缓存同步围栏竞争，请重试", null);
        } catch (RuntimeException error) {
            failures.incrementAndGet(); lastFailureAt = Instant.now();
            throw unavailable("无法建立缓存同步围栏，配置未提交", error);
        }
    }

    /** Rebuild under the writer lock; acknowledge commits/releases DB before the final Redis CAS. */
    RefreshResult reconcileLocked(Supplier<Map<String, ObjectNode>> load, Runnable acknowledge) {
        String token = UUID.randomUUID().toString();
        establishSynchronizationFence(token);
        return buildAndActivate(load, guards(token, catalogEpoch()), fenceKey(), token, acknowledge);
    }

    private RefreshResult buildAndActivate(Supplier<Map<String, ObjectNode>> authoritativeLoad,
                                           Map<String, String> expected, String ownerKey, String ownerToken,
                                           Runnable acknowledge) {
        long started = System.nanoTime();
        String namespace = UUID.randomUUID().toString();
        int written = 0, count = 0;
        try {
            String markerKey = collector.markerKey(namespace), marker = collector.marker(ownerKey, ownerToken);
            if (!store.compareAndWrite(expected, Map.of(markerKey, marker), Set.of(), Duration.ZERO))
                throw unavailable("缓存刷新版本已失效", null);
            var buildGuards = new LinkedHashMap<>(expected); buildGuards.put(markerKey, marker);
            Map<String, ObjectNode> routes = authoritativeLoad.get(); count = routes.size();
            Map<String, String> payloads = new LinkedHashMap<>(), known = new LinkedHashMap<>();
            for (var entry : routes.entrySet()) {
                if (Thread.currentThread().isInterrupted() || System.nanoTime() - started > Duration.ofSeconds(30).toNanos())
                    throw unavailable("缓存恢复超时，等待下次重试", null);
                String path = normalize(entry.getKey()), hash = hash(path);
                payloads.put(routeKey(namespace, hash), encode(path, entry.getValue()));
                known.put(knownKey(namespace, hash), "1"); written++;
                if (payloads.size() >= config.batchSize()) { writeBatch(buildGuards, payloads, known); payloads.clear(); known.clear(); }
            }
            if (!payloads.isEmpty()) writeBatch(buildGuards, payloads, known);
            // The authoritative snapshot and intent acknowledgement are committed before Redis becomes readable.
            acknowledge.run();
            String old = store.get(activeKey()).orElse(null);
            buildGuards.put(activeKey(), old);
            Map<String, String> activation = new LinkedHashMap<>(); activation.put(activeKey(), namespace);
            if (old != null && !old.equals(namespace)) activation.put(collector.markerKey(old), collector.marker(null, null));
            Set<String> deletes = ownerKey.equals(fenceKey()) ? Set.of(fenceKey()) : Set.of();
            if (!store.compareAndWrite(buildGuards, activation, deletes, Duration.ZERO)) {
                epochConflicts.incrementAndGet(); throw unavailable("缓存刷新版本已失效", null);
            }
            if (ownerKey.equals(fenceKey())) recoveryRequired = false;
            recordRebuild(true, count, written, 0, started);
            return new RefreshResult(true, written, 0, namespace);
        } catch (RuntimeException error) {
            failures.incrementAndGet(); lastFailureAt = Instant.now(); recordRebuild(false, count, written, 1, started);
            return new RefreshResult(false, written, 1, namespace);
        }
    }
    private void writeBatch(Map<String, String> expected, Map<String, String> payloads, Map<String, String> known) {
        if (!store.compareAndWrite(expected, payloads, Set.of(), config.ttl())
                || !store.compareAndWrite(expected, known, Set.of(), Duration.ZERO))
            throw unavailable("缓存刷新版本已失效", null);
    }
    private LinkedHashMap<String, String> guards(String fence, long epoch) {
        var expected = new LinkedHashMap<String, String>();
        expected.put(fenceKey(), fence); expected.put(epochKey(), epoch == 0 ? null : Long.toString(epoch));
        return expected;
    }
    public void markRecoveryRequired() { recoveryRequired = true; }
    public boolean recoveryPending() {
        if (!enabled()) return false;
        try { return recoveryRequired || store.get(fenceKey()).isPresent() || store.get(activeKey()).isEmpty(); }
        catch (RuntimeException error) { markRecoveryRequired(); return true; }
    }
    public Duration recoveryInterval() { return config.recoveryInterval(); }
    public void cleanupNamespaces() { if (enabled()) collector.sweep(); }
    private void requireUnfenced() {
        if (recoveryRequired || store.get(fenceKey()).isPresent()) throw unavailable("接口缓存同步恢复中，请稍后重试", null);
    }

    /** Reads the timestamp embedded in a published route payload without affecting hit/miss metrics. */
    public Optional<String> refreshTime(String requestPath) {
        return metadata(requestPath, null)
                .map(CacheMetadata::loadedAt)
                .filter(value -> value != null && !value.isBlank());
    }

    /** Reads the timestamp and published revision embedded in a route payload without affecting hit/miss metrics. */
    public Optional<CacheMetadata> metadata(String requestPath, String endpointId) {
        if (!enabled()) return Optional.empty();
        String path = normalize(requestPath);
        try {
            long epoch = catalogEpoch();
            requireUnfenced();
            Optional<String> namespace = store.get(activeKey());
            if (namespace.isEmpty()) return Optional.empty();
            Optional<String> payload = store.get(routeKey(namespace.get(), hash(path)));
            if (payload.isEmpty()) return Optional.empty();
            JsonNode envelope = decodeEnvelope(payload.get(), path);
            String loadedAt = envelope.path("loadedAt").asString("").trim();
            Long revisionNumber = null;
            if (endpointId != null && !endpointId.isBlank()) {
                JsonNode matched = null;
                for (JsonNode endpoint : envelope.path("root").path("endpoints")) {
                    if (endpointId.equals(endpoint.path("id").asString()) || endpointId.equals(endpoint.path("endpointId").asString())) {
                        matched = endpoint;
                        break;
                    }
                }
                JsonNode endpoints = envelope.path("root").path("endpoints");
                if (matched == null && endpoints.isArray() && endpoints.size() == 1) matched = endpoints.get(0);
                if (matched != null) {
                    JsonNode revision = matched.path("publishedRevisionNumber");
                    if (!revision.isNumber()) revision = matched.path("revisionNumber");
                    if (revision.isNumber()) revisionNumber = revision.asLong();
                    else if (revision.isTextual()) {
                        try { revisionNumber = Long.parseLong(revision.asString()); }
                        catch (NumberFormatException ignored) { /* legacy payload */ }
                    }
                }
            }
            if (catalogEpoch() != epoch) return Optional.empty();
            requireUnfenced();
            return Optional.of(new CacheMetadata(loadedAt, revisionNumber));
        } catch (RuntimeException ignored) {
            return Optional.empty();
        }
    }

    private void recordRebuild(boolean success, int routeCount, int written, int failed, long startedAt) {
        if (success) rebuilds.incrementAndGet(); else rebuildFailures.incrementAndGet();
        lastRebuildAt = Instant.now();
        lastRebuildDurationMs = Math.max(0L, (System.nanoTime() - startedAt) / 1_000_000L);
        lastRebuildRouteCount = routeCount;
        lastRebuildWritten = written;
        lastRebuildFailed = failed;
    }

    /** Called after a committed catalog mutation and before applying its route journal. */
    public void noteCatalogCommit() {
        if (!enabled()) return;
        try { store.increment(epochKey()); }
        catch (RuntimeException error) { failures.incrementAndGet(); lastFailureAt = Instant.now(); throw unavailable("缓存版本围栏更新失败", error); }
    }

    public Map<String, Object> status() {
        Map<String, Object> result = new LinkedHashMap<>();
        String activeNamespace = null;
        if (enabled()) {
            try { activeNamespace = store.get(activeKey()).orElse(null); }
            catch (RuntimeException error) { failures.incrementAndGet(); lastFailureAt = Instant.now(); }
        }
        boolean pending = recoveryPending();
        result.put("mode", config.mode().name().toLowerCase()); result.put("healthy", enabled() && activeNamespace != null && !pending);
        result.put("recoveryPending", pending); result.put("namespaceKeysDeleted", collector.deleted());
        result.put("activeNamespace", activeNamespace);
        result.put("hits", hits.get()); result.put("misses", misses.get()); result.put("backfills", backfills.get());
        result.put("singleFlightWaiters", waiters.get()); result.put("backendFailures", failures.get());
        result.put("invalidations", invalidations.get()); result.put("epochConflicts", epochConflicts.get());
        result.put("rebuilds", rebuilds.get()); result.put("rebuildFailures", rebuildFailures.get());
        result.put("lastRebuildAt", lastRebuildAt == null ? null : lastRebuildAt.toString());
        result.put("lastRebuildDurationMs", lastRebuildDurationMs);
        result.put("lastRebuildRouteCount", lastRebuildRouteCount);
        result.put("lastRebuildWritten", lastRebuildWritten);
        result.put("lastRebuildFailed", lastRebuildFailed);
        result.put("lastFailureAt", lastFailureAt == null ? null : lastFailureAt.toString());
        return result;
    }

    private String activeNamespaceOrCreate() {
        requireUnfenced();
        Optional<String> active = store.get(activeKey());
        if (active.isPresent()) return active.get();
        String created = UUID.randomUUID().toString();
        var expected = guards(null, catalogEpoch()); expected.put(activeKey(), null);
        if (store.compareAndWrite(expected, Map.of(activeKey(), created,
                collector.markerKey(created), collector.marker(null, null)), Set.of(), Duration.ZERO)) return created;
        return store.get(activeKey()).orElseThrow(() -> unavailable("已发布接口缓存尚未就绪", null));
    }
    private String encode(String path, ObjectNode root) {
        try {
            ObjectNode envelope = mapper.createObjectNode().put("schema", 1).put("requestPath", path).put("loadedAt", Instant.now().toString());
            envelope.set("root", root == null ? mapper.createObjectNode() : root.deepCopy());
            return secrets.encrypt(mapper.writeValueAsString(envelope));
        } catch (Exception error) { throw new IllegalStateException("无法编码接口缓存", error); }
    }
    private ObjectNode decode(String payload, String expectedPath) {
        JsonNode envelope = decodeEnvelope(payload, expectedPath);
        return (ObjectNode) envelope.path("root");
    }
    private JsonNode decodeEnvelope(String payload, String expectedPath) {
        try {
            JsonNode envelope = mapper.readTree(secrets.decrypt(payload));
            if (!envelope.isObject() || envelope.path("schema").asInt(-1) != 1
                    || !expectedPath.equals(envelope.path("requestPath").asString())
                    || !envelope.path("root").isObject()) throw unavailable("接口缓存载荷无效", null);
            return envelope;
        } catch (Exception error) { markRecoveryRequired(); throw unavailable("接口缓存载荷无法读取，等待自动恢复", error); }
    }
    private String activeKey() { return config.prefix() + "active"; }
    private String fenceKey() { return config.prefix() + "sync-fence"; }
    private String epochKey() { return config.prefix() + "catalog-epoch"; }
    private String routeKey(String namespace, String hash) { return config.prefix() + namespace + ":route:" + hash; }
    private String knownKey(String namespace, String hash) { return config.prefix() + namespace + ":known:" + hash; }
    private String invalidKey(String namespace, String hash) { return config.prefix() + namespace + ":invalid:" + hash; }
    private String leaseKey(String suffix) { return config.prefix() + "lease:" + suffix; }
    private long catalogEpoch() { return store.get(epochKey()).map(Long::parseLong).orElse(0L); }
    private static String normalize(String value) { String path = EndpointRoutePolicy.routingKey(value); return path == null ? "" : path; }
    private static String hash(String value) { try { byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)); StringBuilder out = new StringBuilder(); for (byte item : digest) out.append(String.format("%02x", item)); return out.toString(); } catch (Exception error) { throw new IllegalStateException(error); } }
    private static void sleep(Duration duration) { if (duration == null || duration.isZero()) return; try { Thread.sleep(duration.toMillis()); } catch (InterruptedException error) { Thread.currentThread().interrupt(); throw unavailable("接口缓存刷新被中断", error); } }
    private static RuleException unavailable(String message, Throwable cause) { return new RuleException(503, message, null, null, null, RuleException.newErrorId(), ROUTE_CACHE_UNAVAILABLE); }
    @Override public void close() { if (store != null) store.close(); }
}
