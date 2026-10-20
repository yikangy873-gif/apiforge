package com.lingye.server.cache;

import com.lingye.server.RuleException;
import com.lingye.server.datasource.SecretBox;
import com.lingye.server.store.CatalogRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import static org.junit.jupiter.api.Assertions.*;

class RouteCacheRecoveryTest {
    static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path temp;
    PublishedRouteCache cache(PublishedRouteCacheStore store) { return cache(store, Clock.systemUTC()); }
    PublishedRouteCache cache(PublishedRouteCacheStore store, Clock clock) {
        var config = new PublishedRouteCacheConfig(PublishedRouteCacheConfig.Mode.REDIS, "redis://unused", "recovery:",
                Duration.ZERO, Duration.ofMillis(100), Duration.ofSeconds(2), Duration.ZERO, Duration.ZERO,
                2, Duration.ofSeconds(60), 2, Duration.ofMillis(20));
        return new PublishedRouteCache(config, SecretBox.load(temp), JSON, store, clock);
    }
    @Test void commitGapCannotServeOldRouteAndRestartRecoversCommittedIntent() {
        var store = new FaultStore(); var repo = new MemoryRepository(); var first = cache(store);
        first.rebuildAll(() -> Map.of("/old", JSON.createObjectNode().put("version", 1)));
        try (var coordinator = new RouteCacheRecoveryCoordinator(repo, first); var tx = repo.begin()) {
            tx.save(JSON.createObjectNode().put("version", 2));
            coordinator.beforeCommit(tx, journal()); tx.commit();
            assertEquals(503, assertThrows(RuleException.class, () -> first.resolve("/old")).status);
        }
        var restarted = cache(store);
        try (var coordinator = new RouteCacheRecoveryCoordinator(repo, restarted)) {
            assertTrue(coordinator.recoverNow().cacheReady());
            assertEquals(2, restarted.resolve("/current").path("version").asInt());
            assertEquals(400, assertThrows(RuleException.class, () -> restarted.resolve("/old")).status);
            assertNull(repo.intent); assertFalse(restarted.recoveryPending());
        }
    }
    @Test void failedFenceAbortsTransactionAndRollbackFenceReconcilesOnlyCommittedConfig() {
        var store = new FaultStore(); var repo = new MemoryRepository(); var cache = cache(store);
        try (var coordinator = new RouteCacheRecoveryCoordinator(repo, cache)) {
            store.fail = true;
            try (var tx = repo.begin()) {
                tx.save(JSON.createObjectNode().put("version", 9));
                assertThrows(RuleException.class, () -> coordinator.beforeCommit(tx, journal()));
            }
            assertEquals(1, repo.root.path("version").asInt()); assertNull(repo.intent);
            store.fail = false;
            try (var tx = repo.begin()) {
                tx.save(JSON.createObjectNode().put("version", 8)); coordinator.beforeCommit(tx, journal());
                // Crash/rollback after the persistent fence but before catalog commit.
            }
            assertTrue(cache.recoveryPending()); assertNull(repo.intent);
            assertTrue(coordinator.recoverNow().cacheReady());
            assertEquals(1, cache.resolve("/current").path("version").asInt());
        }
    }
    @Test void unknownCommitAndAcknowledgementFailureRemainFencedUntilAuthoritativeRecovery() {
        var store = new FaultStore(); var repo = new MemoryRepository(); var cache = cache(store);
        try (var coordinator = new RouteCacheRecoveryCoordinator(repo, cache)) {
            try (var tx = repo.begin()) {
                tx.save(JSON.createObjectNode().put("version", 2)); coordinator.beforeCommit(tx, journal());
                repo.unknownCommit = true; assertThrows(IllegalStateException.class, tx::commit);
            }
            repo.afterCommit = () -> store.fail = true;
            assertFalse(coordinator.recoverNow().cacheReady());
            assertNull(repo.intent); // DB acknowledgement succeeded, Redis activation did not.
            store.fail = false; repo.afterCommit = () -> {};
            assertTrue(cache.recoveryPending());
            assertTrue(coordinator.recoverNow().cacheReady());
            assertEquals(2, cache.resolve("/current").path("version").asInt());
        }
    }
    @Test void anotherMutationAfterRecoveryCommitCannotHaveItsFenceClearedByOldPublisher() {
        var store = new FaultStore(); var repo = new MemoryRepository(); var first = cache(store); var second = cache(store);
        try (var a = new RouteCacheRecoveryCoordinator(repo, first); var b = new RouteCacheRecoveryCoordinator(repo, second)) {
            repo.afterCommit = () -> {
                repo.afterCommit = () -> {};
                try (var tx = repo.begin()) {
                    tx.save(JSON.createObjectNode().put("version", 3)); b.beforeCommit(tx, journal()); tx.commit();
                }
            };
            assertFalse(a.recoverNow().cacheReady());
            assertTrue(first.recoveryPending());
            assertTrue(b.recoverNow().cacheReady());
            assertEquals(3, second.resolve("/current").path("version").asInt());
            // An old instance's local dirty bit can only clear by an authoritative recovery.
            assertTrue(a.recoverNow().cacheReady());
            assertEquals(3, first.resolve("/current").path("version").asInt());
        }
    }
    @Test void backgroundWorkerRecoversAndStopsWithoutLeakingConnections() throws Exception {
        var store = new FaultStore(); var repo = new MemoryRepository(); var cache = cache(store);
        var coordinator = new RouteCacheRecoveryCoordinator(repo, cache); coordinator.start();
        long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        while (cache.recoveryPending() && System.nanoTime() < deadline) Thread.sleep(5);
        assertFalse(cache.recoveryPending()); coordinator.close();
        int reads = repo.opens.get(); Thread.sleep(80);
        assertEquals(reads, repo.opens.get()); assertEquals(0, repo.sessions.get());
        assertFalse(coordinator.recoverNow().cacheReady());
    }
    @Test void namespacesSurviveGraceAndActiveNamespaceIsNeverCollected() {
        var clock = new MutableClock(); var store = new FaultStore(); var cache = cache(store, clock);
        cache.rebuildAll(() -> Map.of("/old", JSON.createObjectNode().put("version", 1)));
        String old = store.get("recovery:active").orElseThrow();
        cache.rebuildAll(() -> Map.of("/new", JSON.createObjectNode().put("version", 2)));
        for (int i=0;i<30;i++) cache.cleanupNamespaces();
        assertFalse(store.keys("recovery:" + old + ":").isEmpty());
        clock.millis += 60_001;
        for (int i=0;i<60;i++) cache.cleanupNamespaces();
        assertTrue(store.keys("recovery:" + old + ":").isEmpty());
        assertEquals(2, cache.resolve("/new").path("version").asInt());
        assertTrue(store.keys("recovery:namespace:").size() <= 1);
    }
    @Test void abandonedRebuildAndLegacyNamespaceAreCollectedIncrementally() {
        var clock = new MutableClock(); var store = new FaultStore(); var cache = cache(store, clock);
        cache.rebuildAll(() -> Map.of("/active", JSON.createObjectNode().put("version", 1)));
        String active = store.get("recovery:active").orElseThrow();
        // A second instance supersedes the first builder's epoch after staged namespace creation.
        assertFalse(cache.rebuildAll(() -> { cache.noteCatalogCommit(); return Map.of("/abandoned", JSON.createObjectNode()); }).cacheReady());
        String legacy = UUID.randomUUID().toString(); store.put("recovery:" + legacy + ":route:old", "old", Duration.ZERO);
        for (int i=0;i<30;i++) cache.cleanupNamespaces();
        assertFalse(store.keys("recovery:" + legacy + ":").isEmpty()); clock.millis += 60_001;
        for (int i=0;i<100;i++) cache.cleanupNamespaces();
        assertTrue(store.keys("recovery:" + legacy + ":").isEmpty());
        assertEquals(active, store.get("recovery:active").orElseThrow());
        assertEquals(1, store.keys("recovery:namespace:").size());
        assertTrue(store.maxDeleted <= 2);
    }
    @Test void corruptPayloadRequestsAutomaticAuthoritativeRecovery() {
        var store = new FaultStore(); var cache = cache(store);
        cache.rebuildAll(() -> Map.of("/current", JSON.createObjectNode().put("version", 1)));
        String ns = store.get("recovery:active").orElseThrow();
        String payload = store.keys("recovery:" + ns + ":route:").get(0);
        store.put(payload, "corrupt", Duration.ZERO);
        assertEquals(503, assertThrows(RuleException.class, () -> cache.resolve("/current")).status);
        assertTrue(cache.recoveryPending());
    }
    @Test void expiredKnownPayloadRequestsAutomaticAuthoritativeRecovery() {
        var store = new FaultStore(); var cache = cache(store);
        cache.rebuildAll(() -> Map.of("/current", JSON.createObjectNode().put("version", 1)));
        String ns = store.get("recovery:active").orElseThrow();
        store.delete(store.keys("recovery:" + ns + ":route:").get(0));
        assertEquals(503, assertThrows(RuleException.class, () -> cache.resolve("/current")).status);
        assertTrue(cache.recoveryPending());
    }
    @Test void closingDuringBackgroundReadInterruptsRecoveryAndReleasesSession() throws Exception {
        var repo = new MemoryRepository(); repo.readEntered = new java.util.concurrent.CountDownLatch(1);
        repo.readRelease = new java.util.concurrent.CountDownLatch(1);
        var coordinator = new RouteCacheRecoveryCoordinator(repo, cache(new FaultStore())); coordinator.start();
        try { assertTrue(repo.readEntered.await(3, java.util.concurrent.TimeUnit.SECONDS)); }
        finally { coordinator.close(); repo.readRelease.countDown(); }
        assertEquals(0, repo.sessions.get());
        assertFalse(coordinator.recoverNow().cacheReady());
    }

    @Test void scanCountHintCannotStarveAnOrphanBehindProtectedNamespaces() {
        var clock=new MutableClock();clock.millis=100_000;var store=new FaultStore();store.oversizedScan=true;
        String active="00000000-0000-0000-0000-000000000001", building="11111111-1111-1111-1111-111111111111", abandoned="ffffffff-ffff-ffff-ffff-ffffffffffff";
        store.put("recovery:active",active,Duration.ZERO);store.put("protected-builder","live",Duration.ZERO);
        for(String ns:List.of(active,building,abandoned)) {
            store.put("recovery:"+ns+":route:payload","encrypted",Duration.ZERO);
            store.put("recovery:namespace:"+ns,JSON.createObjectNode().put("retiredAt",0)
                    .put("ownerKey",ns.equals(building)?"protected-builder":"")
                    .put("ownerToken",ns.equals(building)?"live":"").toString(),Duration.ZERO);
        }
        var cache=cache(store,clock);
        for(int i=0;i<30;i++)cache.cleanupNamespaces();
        assertTrue(store.get("recovery:"+abandoned+":route:payload").isEmpty());
        assertTrue(store.get("recovery:"+active+":route:payload").isPresent());
        assertTrue(store.get("recovery:"+building+":route:payload").isPresent());
        assertTrue(store.maxDeleted<=2);
    }

    static RouteCacheMutationJournal journal() { var journal = new RouteCacheMutationJournal(); journal.refresh("/current"); return journal; }
    static final class MutableClock extends Clock {
        long millis = 10_000;
        public ZoneId getZone() { return ZoneOffset.UTC; } public Clock withZone(ZoneId zone) { return this; }
        public Instant instant() { return Instant.ofEpochMilli(millis); } public long millis() { return millis; }
    }
    static final class FaultStore implements PublishedRouteCacheStore {
        final InMemoryPublishedRouteCacheStore delegate = new InMemoryPublishedRouteCacheStore();
        volatile boolean fail; boolean oversizedScan; int maxDeleted;
        void check() { if (fail) throw new IllegalStateException("isolated Redis unavailable"); }
        public Optional<String> get(String key) { check(); return delegate.get(key); }
        public void put(String key, String value, Duration ttl) { check(); delegate.put(key,value,ttl); }
        public void delete(String key) { check(); delegate.delete(key); }
        public boolean tryAcquire(String key,String token,Duration ttl) { check(); return delegate.tryAcquire(key,token,ttl); }
        public void release(String key,String token) { check(); delegate.release(key,token); }
        public long increment(String key) { check(); return delegate.increment(key); }
        public boolean compareAndWrite(Map<String,String> expected,Map<String,String> values,Set<String> deletes,Duration ttl) {
            check(); maxDeleted=Math.max(maxDeleted,deletes.size()); return delegate.compareAndWrite(expected,values,deletes,ttl);
        }
        public ScanPage scan(String pattern,String cursor,int count) { check(); return delegate.scan(pattern,cursor,oversizedScan?10000:count); }
        List<String> keys(String prefix) { return delegate.scan(prefix+"*","0",10000).keys(); }
    }
    static final class MemoryRepository implements CatalogRepository {
        final ReentrantLock lock = new ReentrantLock();
        volatile ObjectNode root = JSON.createObjectNode().put("version",1); volatile String intent;
        volatile boolean unknownCommit; volatile Runnable afterCommit=()->{};
        volatile java.util.concurrent.CountDownLatch readEntered, readRelease;
        final AtomicInteger opens=new AtomicInteger(), sessions=new AtomicInteger();
        public Session begin() {
            lock.lock(); opens.incrementAndGet(); sessions.incrementAndGet();
            return new Session() {
                ObjectNode staged=root.deepCopy(); String pending=intent; boolean locked=true;
                public ObjectNode read(){return staged;}
                public Map<String,ObjectNode> readInvocationBuckets(){
                    if(readEntered!=null){readEntered.countDown();try{readRelease.await();}catch(InterruptedException error){Thread.currentThread().interrupt();throw new IllegalStateException(error);}}
                    return Map.of("/current",staged.deepCopy());
                }
                public void save(ObjectNode value){staged=value;}
                public void enqueueRouteCacheSync(String token){pending=token;}
                public boolean routeCacheSyncPending(){return pending!=null;}
                public void acknowledgeRouteCacheSync(){pending=null;}
                public void commit(){
                    root=staged;intent=pending; if(locked){lock.unlock();locked=false;}
                    afterCommit.run();
                    if(unknownCommit){unknownCommit=false;throw new IllegalStateException("commit result unknown");}
                }
                public void close(){if(locked){lock.unlock();locked=false;}sessions.decrementAndGet();}
            };
        }
    }
}
