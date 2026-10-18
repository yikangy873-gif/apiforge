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
import java.util.concurrent.TimeUnit;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.api.async.RedisAsyncCommands;

/** Lettuce-backed store. Business payload encoding stays in PublishedRouteCache. */
public final class RedisPublishedRouteCacheStore implements PublishedRouteCacheStore {
    private static final String RELEASE = "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end";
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
    @Override public void close() { try { connection.close(); } finally { client.shutdown(); } }
}
