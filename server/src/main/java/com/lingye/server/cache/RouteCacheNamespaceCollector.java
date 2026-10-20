package com.lingye.server.cache;

import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.ArrayDeque;
import java.util.Deque;
import tools.jackson.databind.ObjectMapper;

/** Persistent retirement markers; every sweep does at most one bounded SCAN page of namespace work. */
final class RouteCacheNamespaceCollector {
    private final PublishedRouteCacheStore store;
    private final PublishedRouteCacheConfig config;
    private final Clock clock;
    private final ObjectMapper json = new ObjectMapper();
    private String discoveryCursor = "0", registryCursor = "0", deletionCursor = "0", deleting;
    private final Deque<String> discoveryKeys = new ArrayDeque<>(), registryKeys = new ArrayDeque<>();
    private volatile long deleted;

    RouteCacheNamespaceCollector(PublishedRouteCacheStore store, PublishedRouteCacheConfig config, Clock clock) {
        this.store = store; this.config = config; this.clock = clock;
    }
    String markerKey(String namespace) { return config.prefix() + "namespace:" + namespace; }
    String marker(String ownerKey, String ownerToken) {
        return json.createObjectNode().put("retiredAt", clock.millis())
                .put("ownerKey", ownerKey == null ? "" : ownerKey).put("ownerToken", ownerToken == null ? "" : ownerToken).toString();
    }
    private String activeKey() { return config.prefix() + "active"; }
    long deleted() { return deleted; }

    synchronized void sweep() {
        if (deleting != null) { deletePage(); return; }
        // Discover namespaces made by versions predating retirement markers, without KEYS or a full keyspace scan.
        if (discoveryKeys.isEmpty()) {
            var legacy = store.scan(config.prefix() + "*", discoveryCursor, config.cleanupBatchSize());
            discoveryCursor = legacy.cursor(); discoveryKeys.addAll(legacy.keys());
        }
        int remaining = config.cleanupBatchSize();
        while (remaining-- > 0 && !discoveryKeys.isEmpty()) {
            String key = discoveryKeys.removeFirst();
            String tail = key.substring(config.prefix().length());
            int delimiter = tail.indexOf(':');
            if (delimiter < 0) continue;
            String ns = tail.substring(0, delimiter), kind = tail.substring(delimiter + 1);
            if (!ns.matches("[a-fA-F0-9-]{36}") || !(kind.startsWith("route:") || kind.startsWith("known:") || kind.startsWith("invalid:"))) continue;
            var expected = new LinkedHashMap<String, String>(); expected.put(markerKey(ns), null);
            store.compareAndWrite(expected, Map.of(markerKey(ns), marker(null, null)), Set.of(), Duration.ZERO);
        }
        if (registryKeys.isEmpty()) {
            var page = store.scan(config.prefix() + "namespace:*", registryCursor, config.cleanupBatchSize());
            registryCursor = page.cursor(); registryKeys.addAll(page.keys());
        }
        remaining = config.cleanupBatchSize();
        while (remaining-- > 0 && !registryKeys.isEmpty()) {
            String key = registryKeys.removeFirst();
            String ns = key.substring((config.prefix() + "namespace:").length());
            if (guards(ns) != null) { deleting = ns; deletionCursor = "0"; break; }
        }
    }
    private Map<String, String> guards(String namespace) {
        String active = store.get(activeKey()).orElse(null);
        if (namespace.equals(active)) return null;
        String raw = store.get(markerKey(namespace)).orElse(null);
        if (raw == null) return null;
        var marker = json.readTree(raw);
        if (clock.millis() - marker.path("retiredAt").asLong(Long.MAX_VALUE) < config.cleanupGrace().toMillis()) return null;
        var expected = new LinkedHashMap<String, String>();
        expected.put(activeKey(), active); expected.put(markerKey(namespace), raw);
        String ownerKey = marker.path("ownerKey").asString("");
        if (!ownerKey.isEmpty()) {
            String owner = store.get(ownerKey).orElse(null);
            if (marker.path("ownerToken").asString().equals(owner)) return null;
            expected.put(ownerKey, owner);
        }
        return expected;
    }
    private void deletePage() {
        var expected = guards(deleting);
        if (expected == null) { deleting = null; return; }
        var page = store.scan(config.prefix() + deleting + ":*", deletionCursor, config.cleanupBatchSize());
        // Redis SCAN COUNT is a hint. Hard-cap mutations; restart from zero if the returned page is larger.
        var keys = new java.util.LinkedHashSet<>(page.keys().stream().limit(config.cleanupBatchSize()).toList());
        if (!store.compareAndWrite(expected, Map.of(), keys, Duration.ZERO)) { deleting = null; return; }
        deleted += keys.size();
        deletionCursor = page.keys().size() > config.cleanupBatchSize() ? "0" : page.cursor();
        if ("0".equals(deletionCursor) && page.keys().size() <= config.cleanupBatchSize()) {
            store.compareAndWrite(expected, Map.of(), Set.of(markerKey(deleting)), Duration.ZERO);
            deleting = null;
        }
    }
}
