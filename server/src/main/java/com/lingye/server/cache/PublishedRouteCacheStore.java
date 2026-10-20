package com.lingye.server.cache;

import java.time.Duration;
import java.util.Optional;
import java.util.Map;
import java.util.List;
import java.util.Set;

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
    /** Atomic comparison and mutation; a null expected value requires an absent key. */
    default boolean compareAndWrite(Map<String, String> expected, Map<String, String> values,
                                    Set<String> deletes, Duration ttl) {
        throw new UnsupportedOperationException("store does not support atomic cache fencing");
    }
    record ScanPage(String cursor, List<String> keys) {}
    default ScanPage scan(String pattern, String cursor, int count) {
        throw new UnsupportedOperationException("store does not support incremental scan");
    }
    @Override default void close() {}
}
