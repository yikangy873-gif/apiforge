package com.lingye.server.cache;

import java.time.Duration;
import java.util.Optional;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Bounded-behaviour store for tests and local disabled-Redis verification. */
public final class InMemoryPublishedRouteCacheStore implements PublishedRouteCacheStore {
    private static final String ACTIVE = "__active_namespace__";
    private static final String KNOWN = "__known__:";
    private final ConcurrentHashMap<String, Entry> values = new ConcurrentHashMap<>();
    private record Entry(String value, long expiresAtNanos) {}

    @Override public Optional<String> get(String key) {
        Entry entry = values.get(key);
        if (entry == null) return Optional.empty();
        if (entry.expiresAtNanos > 0 && entry.expiresAtNanos <= System.nanoTime()) { values.remove(key, entry); return Optional.empty(); }
        return Optional.of(entry.value);
    }
    @Override public void put(String key, String value, Duration ttl) { values.put(key, entry(value, ttl)); }
    @Override public void putAll(Map<String, String> entries, Duration ttl) { entries.forEach((key, value) -> put(key, value, ttl)); }
    @Override public void delete(String key) { values.remove(key); }
    @Override public boolean tryAcquire(String key, String token, Duration ttl) {
        for (;;) {
            Entry old = values.get(key);
            if (old != null && old.expiresAtNanos > 0 && old.expiresAtNanos <= System.nanoTime()) { values.remove(key, old); continue; }
            if (old != null) return false;
            if (values.putIfAbsent(key, entry(token, ttl)) == null) return true;
        }
    }
    @Override public void release(String key, String token) { values.computeIfPresent(key, (k, v) -> v.value.equals(token) ? null : v); }
    @Override public long increment(String key) {
        for (;;) {
            Entry old = values.get(key);
            long current = old == null ? 0 : Long.parseLong(old.value);
            Entry next = entry(Long.toString(current + 1), Duration.ZERO);
            if (old == null) {
                if (values.putIfAbsent(key, next) == null) return current + 1;
            } else if (values.replace(key, old, next)) return current + 1;
        }
    }

    public void setActiveNamespace(String namespace) { put(ACTIVE, namespace, Duration.ZERO); }
    public Optional<String> getActiveNamespace() { return get(ACTIVE); }
    public void markKnown(String namespace, String hash) { put(KNOWN + namespace + ":" + hash, "1", Duration.ZERO); }
    public void unmarkKnown(String namespace, String hash) { delete(KNOWN + namespace + ":" + hash); }
    public boolean isKnown(String namespace, String hash) { return get(KNOWN + namespace + ":" + hash).isPresent(); }

    private static Entry entry(String value, Duration ttl) { long expires = ttl == null || ttl.isZero() ? 0 : System.nanoTime() + ttl.toNanos(); return new Entry(value, expires); }
}
