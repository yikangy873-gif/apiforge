package com.lingye.server.cache;

import io.lettuce.core.RedisClient;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.SetArgs;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import java.time.Duration;
import java.util.Optional;
import java.util.Map;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import io.lettuce.core.ScanArgs;
import io.lettuce.core.ScanCursor;
import java.util.concurrent.TimeUnit;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.api.async.RedisAsyncCommands;

/** Lettuce-backed store. Business payload encoding stays in PublishedRouteCache. */
public final class RedisPublishedRouteCacheStore implements PublishedRouteCacheStore {
    private static final String RELEASE = "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end";
    private static final String COMPARE_WRITE = """
            local expected = tonumber(ARGV[1]); local writes = tonumber(ARGV[2]); local ttl = tonumber(ARGV[3]);
            local arg = 4;
            for i = 1, expected do
                local actual = redis.call('get', KEYS[i]);
                if ARGV[arg] == '0' then if actual then return 0 end
                elseif actual ~= ARGV[arg + 1] then return 0 end
                arg = arg + 2;
            end
            for i = expected + 1, expected + writes do
                if ttl == 0 then redis.call('set', KEYS[i], ARGV[arg])
                else redis.call('psetex', KEYS[i], ttl, ARGV[arg]) end
                arg = arg + 1;
            end
            for i = expected + writes + 1, #KEYS do redis.call('del', KEYS[i]); end
            return 1;
            """;
    private final RedisClient client;
    private final StatefulRedisConnection<String, String> connection;
    private final RedisCommands<String, String> commands;
    private final Duration timeout;

    public RedisPublishedRouteCacheStore(PublishedRouteCacheConfig config) {
        this.timeout = config.commandTimeout();
        this.client = RedisClient.create(config.url());
        this.client.setDefaultTimeout(timeout);
        this.connection = client.connect();
        this.commands = connection.sync();
        commands.ping();
    }

    @Override public Optional<String> get(String key) { return Optional.ofNullable(commands.get(key)); }
    @Override public void put(String key, String value, Duration ttl) {
        if (ttl == null || ttl.isZero()) commands.set(key, value);
        else commands.set(key, value, SetArgs.Builder.ex(ttl));
    }
    @Override public void putAll(Map<String, String> values, Duration ttl) {
        if (values == null || values.isEmpty()) return;
        try (StatefulRedisConnection<String, String> batch = client.connect()) {
            RedisAsyncCommands<String, String> async = batch.async();
            batch.setAutoFlushCommands(false);
            List<RedisFuture<String>> futures = new ArrayList<>(values.size());
            for (Map.Entry<String, String> entry : values.entrySet()) {
                futures.add(ttl == null || ttl.isZero()
                        ? async.set(entry.getKey(), entry.getValue())
                        : async.set(entry.getKey(), entry.getValue(), SetArgs.Builder.ex(ttl)));
            }
            batch.flushCommands();
            for (RedisFuture<String> future : futures) future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Redis 批量写入被中断", error);
        } catch (Exception error) { throw new IllegalStateException("Redis 批量写入失败", error); }
    }
    @Override public void delete(String key) { commands.del(key); }
    @Override public boolean tryAcquire(String key, String token, Duration ttl) {
        String result = commands.set(key, token, SetArgs.Builder.nx().ex(ttl));
        return "OK".equalsIgnoreCase(result);
    }
    @Override public void release(String key, String token) { commands.eval(RELEASE, ScriptOutputType.INTEGER, new String[]{key}, token); }
    @Override public long increment(String key) { return commands.incr(key); }
    @Override public boolean compareAndWrite(Map<String, String> expected, Map<String, String> values,
                                             Set<String> deletes, Duration ttl) {
        List<String> keys = new ArrayList<>();
        List<String> args = new ArrayList<>();
        args.add(Integer.toString(expected.size())); args.add(Integer.toString(values.size()));
        args.add(Long.toString(ttl == null ? 0 : ttl.toMillis()));
        expected.forEach((key, value) -> { keys.add(key); args.add(value == null ? "0" : "1"); args.add(value == null ? "" : value); });
        values.forEach((key, value) -> { keys.add(key); args.add(value); });
        keys.addAll(deletes);
        Long changed = commands.eval(COMPARE_WRITE, ScriptOutputType.INTEGER, keys.toArray(String[]::new), args.toArray(String[]::new));
        return changed != null && changed == 1;
    }
    @Override public ScanPage scan(String pattern, String cursor, int count) {
        var page = commands.scan(ScanCursor.of(cursor), ScanArgs.Builder.matches(pattern).limit(count));
        return new ScanPage(page.getCursor(), List.copyOf(page.getKeys()));
    }
    @Override public void close() { try { connection.close(); } finally { client.shutdown(); } }
}
