package com.lingye.server.cache;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class RedisPublishedRouteCacheStoreTest {
    @Test
    void storesValuesAndHonoursExpiration() throws Exception {
        InMemoryPublishedRouteCacheStore store = new InMemoryPublishedRouteCacheStore();
        store.put("route", "payload", Duration.ofMillis(20));
        assertEquals("payload", store.get("route").orElseThrow());
        Thread.sleep(35);
        assertTrue(store.get("route").isEmpty());
    }

    @Test
    void leaseIsExclusiveAndOnlyOwnerCanRelease() {
        InMemoryPublishedRouteCacheStore store = new InMemoryPublishedRouteCacheStore();
        assertTrue(store.tryAcquire("lock", "one", Duration.ofSeconds(1)));
        assertFalse(store.tryAcquire("lock", "two", Duration.ofSeconds(1)));
        store.release("lock", "two");
        assertFalse(store.tryAcquire("lock", "two", Duration.ofSeconds(1)));
        store.release("lock", "one");
        assertTrue(store.tryAcquire("lock", "two", Duration.ofSeconds(1)));
    }

    @Test
    void activeNamespaceCanBeSwitchedAndKnownPathsAreTracked() {
        InMemoryPublishedRouteCacheStore store = new InMemoryPublishedRouteCacheStore();
        store.setActiveNamespace("ns-1");
        store.markKnown("ns-1", "path-hash");
        assertEquals("ns-1", store.getActiveNamespace().orElseThrow());
        assertTrue(store.isKnown("ns-1", "path-hash"));
        store.unmarkKnown("ns-1", "path-hash");
        assertFalse(store.isKnown("ns-1", "path-hash"));
    }
}
