package com.lingye.server.cache;

import java.time.Duration;
import java.util.Optional;
import java.util.Map;

/** Small string-only contract shared by Redis and the local test store. */
public interface PublishedRouteCacheStore extends AutoCloseable {
    Optional<String> get(String key);
    void put(String key, String value, Duration ttl);
    default void putAll(Map<String, String> values, Duration ttl) { values.forEach((key, value) -> put(key, value, ttl)); }
    void delete(String key);
    boolean tryAcquire(String key, String token, Duration ttl);
    void release(String key, String token);
    /** Monotonic catalog version used to fence a full rebuild against newer commits. */
    default long increment(String key) { throw new UnsupportedOperationException("store does not support counters"); }
    @Override default void close() {}
}
