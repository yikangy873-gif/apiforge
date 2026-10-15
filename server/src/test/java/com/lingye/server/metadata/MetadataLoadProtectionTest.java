package com.lingye.server.metadata;

import com.lingye.server.RuleException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MetadataLoadProtectionTest {
    @Test void repeatedRefreshUsesRecentSuccessThenAllowsAnExplicitUpdate() {
        var clock = new TestClock();
        var loader = new CountingLoader();
        try (var service = service(clock, loader, new AtomicLong(1))) {
            var original = list(service, "s", "orders", false);
            for (int i = 0; i < 100; i++) assertEquals(original, list(service, "s", "orders", true));
            assertEquals(1, loader.calls.get(), "refresh clicks must not bypass the minimum reuse interval");
            clock.advance(5);
            assertNotEquals(original, list(service, "s", "orders", true));
            assertEquals(2, loader.calls.get());
        }
    }

    @Test void sourceFailureCoolsAllQueriesButOtherSourcesAndCachedResultsRemainAvailable() {
        var clock = new TestClock();
        var loader = new CountingLoader();
        var revision = new AtomicLong(1);
        try (var service = service(clock, loader, revision)) {
            var original = list(service, "s", "orders", false);
            clock.advance(5);
            loader.failure = unavailable();
            assertEquals(503, assertThrows(RuleException.class, () -> list(service, "s", "orders", true)).status);
            loader.failure = null;
            assertEquals(original, list(service, "s", "orders", false), "failed refresh must preserve a valid snapshot");
            for (int i = 0; i < 20; i++) {
                var error = assertThrows(RuleException.class, () -> list(service, "s", "different", true));
                assertEquals(429, error.status);
                assertEquals("METADATA_COOLDOWN", error.resolvedCode());
                assertEquals(5L, error.details.get("retryAfterSeconds"));
            }
            assertEquals(2, loader.calls.get());
            assertNotNull(list(service, "other", "orders", false));
            clock.advance(5);
            assertNotEquals(original, list(service, "s", "orders", true));
        }
    }

    @Test void missingTableDoesNotRetryAndDoesNotBlockOtherTables() {
        var clock = new TestClock();
        var loader = new CountingLoader();
        try (var service = service(clock, loader, new AtomicLong(1))) {
            loader.failure = RuleException.notFound("数据表不存在或没有读取权限");
            assertEquals(404, assertThrows(RuleException.class, () -> service.tableStructure("s", "public", "missing", false)).status);
            loader.failure = null;
            for (int i = 0; i < 30; i++) {
                assertEquals(404, assertThrows(RuleException.class, () -> service.tableStructure("s", "public", "missing", true)).status);
            }
            assertEquals(1, loader.calls.get());
            assertNotNull(service.tableStructure("s", "public", "existing", false));
            clock.advance(5);
            assertNotNull(service.tableStructure("s", "public", "missing", false));
            assertEquals(3, loader.calls.get());
        }
    }

    @Test void changingSourceRevisionInvalidatesSuccessFailureAndRateLimits() {
        var clock = new TestClock();
        var loader = new CountingLoader();
        var revision = new AtomicLong(1);
        try (var service = service(clock, loader, revision)) {
            var original = list(service, "s", "orders", false);
            loader.failure = unavailable();
            assertThrows(RuleException.class, () -> list(service, "s", "different", false));
            loader.failure = null;
            revision.incrementAndGet();
            assertNotEquals(original, list(service, "s", "orders", false));
            assertEquals(3, loader.calls.get());
        }
    }

    @Test void oversizedMetadataCooldownPreservesTheLimitWithoutRereading() {
        var clock = new TestClock();
        var loader = new CountingLoader();
        loader.failure = new RuleException(422, "元数据响应超过上限", null, "maxResponseBytes", null, null, "METADATA_TOO_LARGE");
        try (var service = service(clock, loader, new AtomicLong(1))) {
            assertThrows(RuleException.class, () -> list(service, "s", "large", false));
            RuleException second = assertThrows(RuleException.class, () -> list(service, "s", "large", true));
            assertEquals(422, second.status);
            assertEquals("METADATA_TOO_LARGE", second.resolvedCode());
            assertEquals("maxResponseBytes", second.limit);
            assertEquals(1, loader.calls.get());
        }
    }

    @Test void failedSourceLookupCoolsDownBeforeOpeningAnotherCatalogConnection() {
        var clock = new TestClock();
        var loader = new CountingLoader();
        var lookups = new AtomicInteger();
        try (var service = new MetadataService(id -> { lookups.incrementAndGet(); throw unavailable(); },
                loader, clock, Duration.ofSeconds(30), 128, 4, 1)) {
            assertEquals(503, assertThrows(RuleException.class, () -> list(service, "s", "orders", false)).status);
            for (int i = 0; i < 20; i++)
                assertEquals(429, assertThrows(RuleException.class, () -> list(service, "s", "other", true)).status);
            assertEquals(1, lookups.get());
            clock.advance(5);
            assertEquals(503, assertThrows(RuleException.class, () -> list(service, "s", "orders", false)).status);
            assertEquals(2, lookups.get());
            assertEquals(0, loader.calls.get());
        }
    }

    @Test void lateOldSourceSnapshotCannotEvictANewerRevision() throws Exception {
        var clock = new TestClock();
        var loader = new CountingLoader();
        var captured = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var reads = new AtomicInteger();
        try (var service = new MetadataService(id -> {
                int call = reads.incrementAndGet();
                if (call == 1) {
                    captured.countDown();
                    try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new RuntimeException(e); }
                }
                return new MetadataSource(id, call == 1 ? 1 : 2, "localhost", 5432, "postgres", "public", "reader", "fixture", Map.of());
            }, loader, clock, Duration.ofSeconds(30), 128, 4, 1);
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var older = executor.submit(() -> list(service, "s", "orders", false));
            assertTrue(captured.await(2, TimeUnit.SECONDS));
            var latest = list(service, "s", "orders", false);
            release.countDown();
            older.get(2, TimeUnit.SECONDS);
            assertEquals(latest, list(service, "s", "orders", false));
            assertEquals(2, loader.calls.get());
        } finally { release.countDown(); }
    }

    @Test void distinctQueriesShareASourceBudgetAndCacheHitsAreFree() {
        var clock = new TestClock();
        var loader = new CountingLoader();
        try (var service = service(clock, loader, new AtomicLong(1))) {
            for (int i = 0; i < 10; i++) list(service, "s", "table" + i, false);
            for (int i = 0; i < 100; i++) list(service, "s", "table0", false);
            var error = assertThrows(RuleException.class, () -> list(service, "s", "table10", false));
            assertEquals("METADATA_COOLDOWN", error.resolvedCode());
            assertEquals(10, loader.calls.get());
            list(service, "other", "table10", false);
            clock.advance(1);
            list(service, "s", "table10", false);
            assertEquals(12, loader.calls.get());
        }
    }

    @Test void expiredCacheIsNotReportedAsFreshWhenRefreshFailed() {
        var clock = new TestClock();
        var loader = new CountingLoader();
        try (var service = service(clock, loader, new AtomicLong(1))) {
            list(service, "s", "orders", false);
            clock.advance(31);
            loader.failure = unavailable();
            assertEquals(503, assertThrows(RuleException.class, () -> list(service, "s", "orders", true)).status);
            assertEquals(429, assertThrows(RuleException.class, () -> list(service, "s", "orders", false)).status);
            assertEquals(2, loader.calls.get());
        }
    }

    @Test void busyRefreshDoesNotEvictAnotherSuccessfulSnapshot() throws Exception {
        var clock = new TestClock();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var loader = new CountingLoader() {
            @Override public MetadataService.TablePage listTables(MetadataSource source, String schema, String search, int limit, int offset) {
                if (search.equals("slow")) {
                    entered.countDown();
                    try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new RuntimeException(e); }
                }
                return super.listTables(source, schema, search, limit, offset);
            }
        };
        try (var service = service(clock, loader, new AtomicLong(1)); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var original = list(service, "s", "orders", false);
            clock.advance(5);
            var slow = executor.submit(() -> list(service, "s", "slow", false));
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            assertEquals(429, assertThrows(RuleException.class, () -> list(service, "s", "orders", true)).status);
            assertEquals(original, list(service, "s", "orders", false));
            release.countDown();
            slow.get(2, TimeUnit.SECONDS);
        } finally { release.countDown(); }
    }

    private static MetadataService service(TestClock clock, CountingLoader loader, AtomicLong revision) {
        return new MetadataService(id -> new MetadataSource(id, revision.get(), "localhost", 5432, "postgres", "public", "reader", "fixture", Map.of()),
                loader, clock, Duration.ofSeconds(30), 128, 4, 1);
    }
    private static MetadataService.TablePage list(MetadataService service, String source, String search, boolean refresh) {
        return service.listTables(source, "public", search, 50, 0, refresh);
    }
    private static RuleException unavailable() { return new RuleException(503, "无法读取数据表", null, null, null, null, "METADATA_UNAVAILABLE"); }
    private static class CountingLoader implements MetadataService.Loader {
        final AtomicInteger calls = new AtomicInteger();
        volatile RuleException failure;
        public MetadataService.TablePage listTables(MetadataSource source, String schema, String search, int limit, int offset) {
            int call = calls.incrementAndGet();
            if (failure != null) throw failure;
            return new MetadataService.TablePage(List.of(new MetadataService.TableInfo(schema, search, "load-" + call, "table")), false);
        }
        public MetadataService.TableStructure tableStructure(MetadataSource source, String schema, String name) {
            calls.incrementAndGet();
            if (failure != null) throw failure;
            return new MetadataService.TableStructure(schema, name, "", List.of(), List.of(), "fixture");
        }
    }
    private static class TestClock extends Clock {
        private Instant now = Instant.parse("2026-10-15T00:00:00Z");
        void advance(long seconds) { now = now.plusSeconds(seconds); }
        public ZoneId getZone() { return ZoneId.of("UTC"); }
        public Clock withZone(ZoneId zone) { return this; }
        public Instant instant() { return now; }
    }
}
