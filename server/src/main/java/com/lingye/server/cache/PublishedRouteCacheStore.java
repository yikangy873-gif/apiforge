package com.lingye.server.cache;

import java.time.Duration;
import java.util.Optional;

/** Small string-only contract shared by Redis and the local test store. */
public interface PublishedRouteCacheStore extends AutoCloseable {
    Optional<String> get(String key);
    void put(String key, String value, Duration ttl);
    void delete(String key);
    boolean tryAcquire(String key, String token, Duration ttl);
    void release(String key, String token);
    @Override default void close() {}
}
