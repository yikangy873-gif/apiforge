package com.lingye.server.cache;

import com.lingye.server.RuleException;
import com.lingye.server.datasource.SecretBox;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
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
        start.countDown();
        assertTrue(allReady.await(1, java.util.concurrent.TimeUnit.SECONDS));
        assertTrue(loaderEntered.await(1, java.util.concurrent.TimeUnit.SECONDS));
        releaseLoader.countDown();
        for (var future : futures) future.get();
        executor.shutdownNow();
        assertEquals(1, loads.get());
    }

    @Test
    void cacheMissIsUnavailableButUnknownPathRemains400(@TempDir Path temp) {
        InMemoryPublishedRouteCacheStore store = new InMemoryPublishedRouteCacheStore();
        PublishedRouteCache cache = new PublishedRouteCache(config(), SecretBox.load(temp), JSON, store);
        cache.refreshAfterCommit("/known", () -> JSON.createObjectNode().put("schemaVersion", 2));
        RuleException missing = assertThrows(RuleException.class, () -> cache.resolve("/known-missing"));
        assertEquals(400, missing.status);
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

    private static PublishedRouteCacheConfig config() {
        return new PublishedRouteCacheConfig(PublishedRouteCacheConfig.Mode.REDIS, "redis://unused", "test:route:",
                Duration.ZERO, Duration.ofMillis(100), Duration.ofSeconds(2), Duration.ZERO, Duration.ZERO);
    }
}
