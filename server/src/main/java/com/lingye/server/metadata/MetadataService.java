package com.lingye.server.metadata;

import com.lingye.server.RuleException;
import com.lingye.server.contract.Platform;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.function.Function;
import java.util.function.Supplier;

/** Metadata has its own connection budget, bounded TTL cache, and no business-pool dependencies. */
public final class MetadataService implements AutoCloseable {
    public record TableInfo(String schema, String name, String comment, String kind) {}
    public record TablePage(List<TableInfo> tables, boolean hasMore) {
        public TablePage { tables = List.copyOf(tables); }
    }
    public record ColumnInfo(String name, String type, boolean nullable, String defaultValue,
                             String comment, boolean primaryKey, boolean unique) {}
    public record ForeignKeyInfo(String name, List<String> columns, String referencedSchema,
                                 String referencedTable, List<String> referencedColumns) {
        public ForeignKeyInfo { columns = List.copyOf(columns); referencedColumns = List.copyOf(referencedColumns); }
    }
    public record TableStructure(String schema, String name, String comment, List<ColumnInfo> columns,
                                 List<ForeignKeyInfo> foreignKeys, String fetchedAt) {
        public TableStructure { columns = List.copyOf(columns); foreignKeys = List.copyOf(foreignKeys); }
    }
    interface Loader {
        TablePage listTables(MetadataSource source, String schema, String search, int limit, int offset);
        TableStructure tableStructure(MetadataSource source, String schema, String name);
    }
    private record Key(String sourceId, long revision, String operation, String schema, String value, int limit, int offset) {}
    private record Entry(Object value, long loadedAt, long expiresAt) {}
    private record SourceKey(String id, long revision) {}
    private record Failure(int status, String message, String field, String limit, String code, long expiresAt) {
        RuleException exception(long now) {
            RuleException error = new RuleException(status, message, field, limit, null, null, code);
            error.details.put("retryAfterSeconds", secondsRemaining(expiresAt, now));
            return error;
        }
    }
    private record Budget(double tokens, long updatedAt) {}
    private static final long REUSE_MILLIS = 5_000;
    private static final long FAILURE_MILLIS = 5_000;
    private static final int SOURCE_BURST = 10;
    private final Function<String, MetadataSource> sources;
    private final Loader loader;
    private final Clock clock;
    private final long ttlMillis;
    private final int capacity;
    private final int perSourceLimit;
    private final Semaphore global;
    private final Object state = new Object();
    private final LinkedHashMap<Key, Entry> cache = new LinkedHashMap<>(16, .75f, true);
    private final Map<String, Integer> activeSources = new HashMap<>();
    private final Set<Key> inFlight = new HashSet<>();
    private final LinkedHashMap<Key, Failure> failures = new LinkedHashMap<>(16, .75f, true);
    private final LinkedHashMap<SourceKey, Long> sourceCooldowns = new LinkedHashMap<>(16, .75f, true);
    private final LinkedHashMap<SourceKey, Budget> budgets = new LinkedHashMap<>(16, .75f, true);
    private final LinkedHashMap<String, Long> lookupCooldowns = new LinkedHashMap<>(16, .75f, true);
    private boolean closed;

    public MetadataService(Platform platform) { this(platform::metadataSource); }
    public MetadataService(Function<String, MetadataSource> sources) {
        this(sources, new PgMetadataLoader(), Clock.systemUTC(), Duration.ofSeconds(120), 128, 4, 1);
    }
    MetadataService(Function<String, MetadataSource> sources, Loader loader, Clock clock, Duration ttl,
                    int capacity, int globalLimit, int perSourceLimit) {
        if (ttl.isNegative() || ttl.isZero() || capacity < 1 || globalLimit < 1 || perSourceLimit < 1) throw new IllegalArgumentException("invalid metadata limits");
        this.sources = sources; this.loader = loader; this.clock = clock; this.ttlMillis = ttl.toMillis();
        this.capacity = capacity; this.global = new Semaphore(globalLimit); this.perSourceLimit = perSourceLimit;
    }
    public TablePage listTables(String sourceId, String schema, String search, int limit, int offset, boolean refresh) {
        String scope = identifier(schema, "schema", false);
        String term = search == null ? "" : search.trim();
        if (term.length() > 200) throw RuleException.bad("搜索内容最多 200 个字符", "search");
        if (limit < 1 || limit > 100 || offset < 0 || offset > 100_000) throw RuleException.bad("分页范围不合法");
        MetadataSource source = source(sourceId);
        Key key = new Key(source.id(), source.revision(), "list", scope, term, limit, offset);
        return load(key, refresh, () -> loader.listTables(source, scope, term, limit, offset));
    }
    public TableStructure tableStructure(String sourceId, String schema, String name, boolean refresh) {
        String scope = identifier(schema, "schema", false);
        String table = identifier(name, "name", true);
        MetadataSource source = source(sourceId);
        Key key = new Key(source.id(), source.revision(), "structure", scope, table, 0, 0);
        return load(key, refresh, () -> loader.tableStructure(source, scope, table));
    }
    private MetadataSource source(String id) {
        synchronized (state) {
            if (closed) throw RuleException.coded(503, "表结构服务已关闭");
            long now = clock.millis();
            lookupCooldowns.entrySet().removeIf(item -> item.getValue() <= now);
            Long until = lookupCooldowns.get(id);
            if (until != null) throw cooldown(until, now);
        }
        try { return sources.apply(id); }
        catch (RuleException error) {
            if (error.status == 503 || error.status == 504) synchronized (state) {
                if (!closed) {
                    lookupCooldowns.put(id, clock.millis() + FAILURE_MILLIS);
                    trim(lookupCooldowns);
                }
            }
            throw error;
        }
    }
    @SuppressWarnings("unchecked")
    private <T> T load(Key key, boolean refresh, Supplier<T> operation) {
        SourceKey source = new SourceKey(key.sourceId, key.revision);
        synchronized (state) {
            if (closed) throw RuleException.coded(503, "表结构服务已关闭");
            long now = clock.millis();
            // A delayed older snapshot must never evict state established by a newer revision.
            cache.entrySet().removeIf(item -> item.getValue().expiresAt <= now || (item.getKey().sourceId.equals(key.sourceId) && item.getKey().revision < key.revision));
            failures.entrySet().removeIf(item -> item.getValue().expiresAt <= now || (item.getKey().sourceId.equals(key.sourceId) && item.getKey().revision < key.revision));
            sourceCooldowns.entrySet().removeIf(item -> item.getValue() <= now || obsolete(item.getKey(), source));
            budgets.entrySet().removeIf(item -> item.getValue().updatedAt + SOURCE_BURST * 1_000L <= now || obsolete(item.getKey(), source));
            Entry hit = cache.get(key);
            if (hit != null && (!refresh || now < hit.loadedAt + REUSE_MILLIS)) return (T) hit.value;
            Long cooldown = sourceCooldowns.get(source);
            if (cooldown != null) throw cooldown(cooldown, now);
            Failure failure = failures.get(key);
            if (failure != null) throw failure.exception(now);
            // Identical concurrent misses fail fast as well; there is no wait queue or duplicate DB work.
            if (inFlight.contains(key) || activeSources.getOrDefault(key.sourceId, 0) >= perSourceLimit) throw busy();
            Budget previous = budgets.get(source);
            double tokens = previous == null ? SOURCE_BURST : Math.min(SOURCE_BURST, previous.tokens + Math.max(0, now - previous.updatedAt) / 1_000d);
            if (tokens < 1) throw cooldown(now + (long) Math.ceil((1 - tokens) * 1_000), now);
            if (!global.tryAcquire()) throw busy();
            budgets.put(source, new Budget(tokens - 1, now));
            trim(budgets);
            activeSources.merge(key.sourceId, 1, Integer::sum);
            inFlight.add(key);
        }
        try {
            T result = operation.get();
            synchronized (state) {
                if (!closed) {
                    long loadedAt = clock.millis();
                    cache.put(key, new Entry(result, loadedAt, loadedAt + ttlMillis));
                    trim(cache);
                }
            }
            return result;
        } catch (RuleException error) {
            synchronized (state) {
                if (!closed) {
                    long until = clock.millis() + FAILURE_MILLIS;
                    if (error.status == 503 || error.status == 504) {
                        sourceCooldowns.put(source, until);
                        trim(sourceCooldowns);
                    } else if (error.status == 404 || error.status == 422) {
                        failures.put(key, new Failure(error.status, error.getMessage(), error.field, error.limit, error.resolvedCode(), until));
                        trim(failures);
                    }
                }
            }
            throw error;
        } finally {
            synchronized (state) {
                inFlight.remove(key);
                activeSources.computeIfPresent(key.sourceId, (id, count) -> count <= 1 ? null : count - 1);
                global.release();
            }
        }
    }
    private static boolean obsolete(SourceKey existing, SourceKey current) {
        return existing.id.equals(current.id) && existing.revision < current.revision;
    }
    private void trim(LinkedHashMap<?, ?> entries) {
        while (entries.size() > capacity) entries.remove(entries.keySet().iterator().next());
    }
    private static long secondsRemaining(long until, long now) { return Math.max(1L, (until - now + 999) / 1_000); }
    private static RuleException cooldown(long until, long now) {
        RuleException error = new RuleException(429, "数据表请求较频繁或数据源暂不可用，请 " + secondsRemaining(until, now) + " 秒后重试", null, null, null, null, "METADATA_COOLDOWN");
        error.details.put("retryAfterSeconds", secondsRemaining(until, now));
        return error;
    }
    private static RuleException busy() { return new RuleException(429, "数据表正在加载，请稍后重试", null, null, null, null, "METADATA_BUSY"); }
    private static String identifier(String value, String field, boolean required) {
        if (value == null) value = "";
        if ((required && value.isEmpty()) || value.length() > 256 || value.indexOf('\0') >= 0) throw RuleException.bad("表标识不合法", field);
        return value;
    }
    @Override public void close() { synchronized (state) { closed = true; cache.clear(); failures.clear(); sourceCooldowns.clear(); budgets.clear(); lookupCooldowns.clear(); } }
}
