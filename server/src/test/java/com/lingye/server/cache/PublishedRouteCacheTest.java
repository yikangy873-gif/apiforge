package com.lingye.server.cache;

import com.lingye.server.RuleException;
import com.lingye.server.datasource.SecretBox;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class PublishedRouteCacheTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void strictResolveReturnsCachedRootWithoutLoader(@TempDir Path temp) {
        InMemoryPublishedRouteCacheStore store = new InMemoryPublishedRouteCacheStore();
        PublishedRouteCache cache = new PublishedRouteCache(config(), SecretBox.load(temp), JSON, store);
        ObjectNode root = JSON.createObjectNode().put("schemaVersion", 2);
        cache.refreshAfterCommit("/api/open/demo/query", () -> root);
        ObjectNode result = cache.resolve("/api/open/demo/query");
        assertEquals(2, result.path("schemaVersion").asInt());
        assertNotSame(root, result);
    }

    @Test
    void refreshTimeReadsRoutePayloadTimestampAndDisappearsAfterInvalidation(@TempDir Path temp) {
        InMemoryPublishedRouteCacheStore store = new InMemoryPublishedRouteCacheStore();
        PublishedRouteCache cache = new PublishedRouteCache(config(), SecretBox.load(temp), JSON, store);
        ObjectNode root = JSON.createObjectNode();
        root.putArray("endpoints").addObject().put("id", "endpoint-1").put("publishedRevisionNumber", 10);
        cache.refreshAfterCommit("/timestamped", () -> root);

        String refreshedAt = cache.refreshTime("/timestamped").orElseThrow();
        assertDoesNotThrow(() -> Instant.parse(refreshedAt));
        PublishedRouteCache.CacheMetadata metadata = cache.metadata("/timestamped", "endpoint-1").orElseThrow();
        assertEquals(refreshedAt, metadata.loadedAt());
        assertEquals(10L, metadata.revisionNumber());
        assertTrue(cache.refreshTime("/missing").isEmpty());

        cache.invalidateAfterCommit("/timestamped");
        assertTrue(cache.refreshTime("/timestamped").isEmpty());
    }

    @Test
    void concurrentRefreshesForOnePathLoadOnce(@TempDir Path temp) throws Exception {
        InMemoryPublishedRouteCacheStore store = new InMemoryPublishedRouteCacheStore();
        PublishedRouteCache cache = new PublishedRouteCache(config(), SecretBox.load(temp), JSON, store);
        AtomicInteger loads = new AtomicInteger();
        ExecutorService executor = Executors.newFixedThreadPool(32);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch allReady = new CountDownLatch(32);
        CountDownLatch loaderEntered = new CountDownLatch(1);
        CountDownLatch releaseLoader = new CountDownLatch(1);
        var futures = java.util.stream.IntStream.range(0, 32).mapToObj(i -> executor.submit(() -> {
            allReady.countDown();
            start.await();
            allReady.await();
            cache.refreshAfterCommit("/same", () -> {
                loads.incrementAndGet(); loaderEntered.countDown();
                try { releaseLoader.await(); } catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new IllegalStateException(error); }
                return JSON.createObjectNode().put("schemaVersion", 2);
            });
            return null;
        })).toList();
        try {
            start.countDown();
            assertTrue(allReady.await(5, java.util.concurrent.TimeUnit.SECONDS));
            assertTrue(loaderEntered.await(5, java.util.concurrent.TimeUnit.SECONDS));
            // Ready threads can still be unscheduled before refreshAfterCommit. Keep the
            // first load open until every other caller has actually joined that flight.
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (((Number) cache.status().get("singleFlightWaiters")).longValue() < 31 && System.nanoTime() < deadline) {
                Thread.sleep(1);
            }
            assertEquals(31L, cache.status().get("singleFlightWaiters"));
            releaseLoader.countDown();
            for (var future : futures) future.get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(1, loads.get());
        } finally {
            releaseLoader.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    @Test
    void cacheMissIsUnavailableButUnknownPathIsNotFound(@TempDir Path temp) {
        InMemoryPublishedRouteCacheStore store = new InMemoryPublishedRouteCacheStore();
        PublishedRouteCache cache = new PublishedRouteCache(config(), SecretBox.load(temp), JSON, store);
        cache.refreshAfterCommit("/known", () -> JSON.createObjectNode().put("schemaVersion", 2));
        RuleException missing = assertThrows(RuleException.class, () -> cache.resolve("/known-missing"));
        assertEquals(404, missing.status);
        cache.invalidateAfterCommit("/known");
        RuleException unavailable = assertThrows(RuleException.class, () -> cache.resolve("/known"));
        assertEquals(503, unavailable.status);
    }

    @Test
    void invalidationBlocksStaleRouteUntilItIsRefreshed(@TempDir Path temp) {
        InMemoryPublishedRouteCacheStore store = new InMemoryPublishedRouteCacheStore();
        PublishedRouteCache cache = new PublishedRouteCache(config(), SecretBox.load(temp), JSON, store);
        cache.refreshAfterCommit("/stale", () -> JSON.createObjectNode().put("version", 1));
        cache.invalidateAfterCommit("/stale");

        RuleException unavailable = assertThrows(RuleException.class, () -> cache.resolve("/stale"));
        assertEquals(503, unavailable.status);

        cache.refreshAfterCommit("/stale", () -> JSON.createObjectNode().put("version", 2));
        assertEquals(2, cache.resolve("/stale").path("version").asInt());
    }

    @Test
    void failedRebuildDoesNotSwitchActiveNamespace(@TempDir Path temp) {
        InMemoryPublishedRouteCacheStore store = new InMemoryPublishedRouteCacheStore();
        PublishedRouteCache cache = new PublishedRouteCache(config(), SecretBox.load(temp), JSON, store);
        cache.refreshAfterCommit("/old", () -> JSON.createObjectNode().put("schemaVersion", 2));
        String before = store.get("test:route:active").orElseThrow();
        PublishedRouteCache.RefreshResult result = cache.rebuildAll(() -> { throw new IllegalStateException("catalog down"); });
        assertFalse(result.cacheReady());
        assertEquals(before, store.get("test:route:active").orElseThrow());
    }

    @Test
    void statusIsNotHealthyUntilAnActiveNamespaceExists(@TempDir Path temp) {
        PublishedRouteCache cache = new PublishedRouteCache(config(), SecretBox.load(temp), JSON, new InMemoryPublishedRouteCacheStore());
        assertEquals(false, cache.status().get("healthy"));
    }

    @Test
    void rebuildDoesNotSwitchNamespaceWhenCatalogChangesDuringLoad(@TempDir Path temp) {
        InMemoryPublishedRouteCacheStore store = new InMemoryPublishedRouteCacheStore();
        PublishedRouteCache cache = new PublishedRouteCache(config(), SecretBox.load(temp), JSON, store);
        cache.refreshAfterCommit("/old", () -> JSON.createObjectNode().put("version", 1));
        String before = store.get("test:route:active").orElseThrow();

        PublishedRouteCache.RefreshResult result = cache.rebuildAll(() -> {
            cache.noteCatalogCommit();
            return Map.of("/new", JSON.createObjectNode().put("version", 2));
        });

        assertFalse(result.cacheReady());
        assertEquals(before, store.get("test:route:active").orElseThrow());
    }

    @Test
    void rebuildUsesBoundedBatchWrites(@TempDir Path temp) {
        CountingStore store = new CountingStore();
        PublishedRouteCache cache = new PublishedRouteCache(new PublishedRouteCacheConfig(
                PublishedRouteCacheConfig.Mode.REDIS, "redis://unused", "test:route:",
                Duration.ofSeconds(30), Duration.ofMillis(100), Duration.ofSeconds(2), Duration.ZERO, Duration.ZERO, 200),
                SecretBox.load(temp), JSON, store);
        Map<String, ObjectNode> routes = new HashMap<>();
        for (int i = 0; i < 250; i++) routes.put("/batch/" + i, JSON.createObjectNode().put("version", i));

        PublishedRouteCache.RefreshResult result = cache.rebuildAll(() -> routes);

        assertTrue(result.cacheReady());
        assertEquals(250, result.written());
        assertTrue(store.batchCalls >= 2);
        assertTrue(store.batchTtls.stream().anyMatch(Duration::isZero));
        assertTrue(store.batchTtls.stream().anyMatch(ttl -> ttl.equals(Duration.ofSeconds(30))));
    }

    @Test
    void statusExposesLastRebuildMetrics(@TempDir Path temp) {
        PublishedRouteCache cache = new PublishedRouteCache(config(), SecretBox.load(temp), JSON, new InMemoryPublishedRouteCacheStore());
        cache.rebuildAll(() -> Map.of(
                "/one", JSON.createObjectNode().put("version", 1),
                "/two", JSON.createObjectNode().put("version", 2)));

        Map<String, Object> status = cache.status();
        assertEquals(2, status.get("lastRebuildRouteCount"));
        assertEquals(2, status.get("lastRebuildWritten"));
        assertEquals(0L, status.get("rebuildFailures"));
        assertTrue(((Number) status.get("lastRebuildDurationMs")).longValue() >= 0);
    }

    @Test
    void persistentSynchronizationFenceBlocksExistingPayloadAndHealth(@TempDir Path temp) {
        InMemoryPublishedRouteCacheStore store = new InMemoryPublishedRouteCacheStore();
        PublishedRouteCache cache = new PublishedRouteCache(config(), SecretBox.load(temp), JSON, store);
        cache.refreshAfterCommit("/stale", () -> JSON.createObjectNode().put("version", 1));
        store.put("test:route:sync-fence", "pending-transaction", Duration.ZERO);

        RuleException unavailable = assertThrows(RuleException.class, () -> cache.resolve("/stale"));
        assertEquals(503, unavailable.status);
        assertEquals(false, cache.status().get("healthy"));
        assertTrue(cache.metadata("/stale", null).isEmpty());
    }

    @Test
    void refreshCannotPublishPayloadReadBeforeANewerCatalogMutation(@TempDir Path temp) {
        InMemoryPublishedRouteCacheStore store = new InMemoryPublishedRouteCacheStore();
        PublishedRouteCache cache = new PublishedRouteCache(config(), SecretBox.load(temp), JSON, store);
        cache.refreshAfterCommit("/stale", () -> JSON.createObjectNode().put("version", 1));

        assertThrows(RuleException.class, () -> cache.refreshAfterCommit("/stale", () -> {
            cache.noteCatalogCommit();
            return JSON.createObjectNode().put("version", 0);
        }));
        assertNotEquals(0, cache.resolve("/stale").path("version").asInt());
    }

    private static final class CountingStore implements PublishedRouteCacheStore {
        private final InMemoryPublishedRouteCacheStore delegate = new InMemoryPublishedRouteCacheStore();
        private int batchCalls;
        private final List<Duration> batchTtls = new ArrayList<>();
        @Override public java.util.Optional<String> get(String key) { return delegate.get(key); }
        @Override public void put(String key, String value, Duration ttl) { delegate.put(key, value, ttl); }
        @Override public void delete(String key) { delegate.delete(key); }
        @Override public boolean tryAcquire(String key, String token, Duration ttl) { return delegate.tryAcquire(key, token, ttl); }
        @Override public void release(String key, String token) { delegate.release(key, token); }
        @Override public boolean compareAndWrite(Map<String, String> expected, Map<String, String> values, java.util.Set<String> deletes, Duration ttl) { batchCalls++; batchTtls.add(ttl); return delegate.compareAndWrite(expected, values, deletes, ttl); }
        @Override public void putAll(Map<String, String> values, Duration ttl) { batchCalls++; batchTtls.add(ttl); values.forEach((key, value) -> delegate.put(key, value, ttl)); }
    }

    private static PublishedRouteCacheConfig config() {
        return new PublishedRouteCacheConfig(PublishedRouteCacheConfig.Mode.REDIS, "redis://unused", "test:route:",
                Duration.ZERO, Duration.ofMillis(100), Duration.ofSeconds(2), Duration.ZERO, Duration.ZERO);
    }
}
