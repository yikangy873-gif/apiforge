package com.lingye.server.idempotency;

import com.lingye.server.RuleException;
import com.lingye.server.datasource.SecretBox;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

class IdempotencyRetentionTest {
    @TempDir Path dir;
    final IdempotencyLimits limits = new IdempotencyLimits(10, 1024 * 1024, 4096, 250);
    static final String SCOPE = "POST /orders caller-secret";
    static final String KEY = "order-key-1234";
    static final long DAY = Duration.ofHours(24).toMillis();
    private final ObjectMapper json = new ObjectMapper();

    InvocationIdempotency service(IdempotencyLimits settings) {
        return new InvocationIdempotency(new FileInvocationIdempotencyStore(dir.resolve("records"), settings), SecretBox.load(dir.resolve("secrets")), settings);
    }

    long deadline() { return System.nanoTime() + Duration.ofSeconds(10).toNanos(); }

    tools.jackson.databind.JsonNode header() throws Exception {
        return json.readTree(Files.readString(dir.resolve("records/records.jsonl")).lines().findFirst().orElseThrow());
    }

    @Test void completedKeyReplaysInsideRetentionAndRunsAgainOnceExpiredAndPurged() throws Exception {
        var service = service(limits); var effects = new AtomicInteger();
        service.execute(SCOPE, KEY, "a", () -> { effects.incrementAndGet(); return new InvocationIdempotency.StoredResponse(201, "first"); });
        var status = service.lookup(SCOPE, KEY);
        assertEquals(status.completedAt() + DAY, status.expiresAt());

        assertEquals(0, service.purgeExpired(System.currentTimeMillis(), deadline()));
        // Exactly at the boundary the record is still protected: only records strictly older than the window go.
        assertEquals(0, service.purgeExpired(status.completedAt() + DAY, deadline()));
        assertTrue(service.execute(SCOPE, KEY, "a", () -> { effects.incrementAndGet(); return null; }).replayed());

        assertEquals(1, service.purgeExpired(status.completedAt() + DAY + 1, deadline()));
        assertNull(service.lookup(SCOPE, KEY));
        assertEquals(0, header().path("count").asInt());
        assertEquals(0, header().path("reservedBytes").asLong());

        var again = service(limits).execute(SCOPE, KEY, "a", () -> { effects.incrementAndGet(); return new InvocationIdempotency.StoredResponse(200, "second"); });
        assertFalse(again.replayed());
        assertEquals("second", again.body());
        assertEquals(2, effects.get());
        assertTrue(service(limits).execute(SCOPE, KEY, "a", () -> { fail("new result must replay"); return null; }).replayed());
    }

    @Test void unknownClaimsAreNeverPurgedAndKeepTheirReservation() throws Exception {
        var service = service(limits);
        assertEquals("IDEMPOTENCY_UNKNOWN", assertThrows(RuleException.class, () -> service.execute(SCOPE, KEY, "a", () -> { throw new IllegalStateException("after effect"); })).resolvedCode());
        service.execute(SCOPE, KEY + "2", "a", () -> new InvocationIdempotency.StoredResponse(200, "done"));
        long unknownAt = service.lookup(SCOPE, KEY).createdAt();

        assertEquals(1, service.purgeExpired(System.currentTimeMillis() + 1000 * DAY, deadline()));
        assertEquals("unknown", service(limits).lookup(SCOPE, KEY).state());
        assertNull(service.lookup(SCOPE, KEY + "2"));
        assertEquals(1, header().path("count").asInt());
        assertEquals(limits.reservationBytes(), header().path("reservedBytes").asLong());
        var usage = service.usage();
        assertEquals(1, usage.records()); assertEquals(1, usage.unknownRecords());
        assertEquals(unknownAt, usage.oldestUnknownAt()); assertNull(usage.oldestCompletedAt());
        assertEquals("IDEMPOTENCY_UNKNOWN", assertThrows(RuleException.class, () -> service.execute(SCOPE, KEY, "a", () -> { fail("unknown cannot be retried"); return null; })).resolvedCode());
    }

    @Test void purgeHonoursTheBatchLimitKeepsNewerRecordsAndLeavesAValidSnapshot() throws Exception {
        var store = new FileInvocationIdempotencyStore(dir.resolve("records"), limits);
        var service = new InvocationIdempotency(store, SecretBox.load(dir.resolve("secrets")), limits);
        for (int i = 0; i < 5; i++) service.execute(SCOPE, KEY + i, "a", () -> new InvocationIdempotency.StoredResponse(200, "old"));
        Thread.sleep(3);
        service.execute(SCOPE, KEY + "new", "a", () -> new InvocationIdempotency.StoredResponse(200, "new"));
        long cutoff = service.lookup(SCOPE, KEY + "new").completedAt();

        assertEquals(2, store.purgeCompleted(cutoff, 2));
        assertEquals(2, store.purgeCompleted(cutoff, 2));
        assertEquals(1, store.purgeCompleted(cutoff, 2));
        assertEquals(0, store.purgeCompleted(cutoff, 2));

        var reopened = service(limits);
        for (int i = 0; i < 5; i++) assertNull(reopened.lookup(SCOPE, KEY + i));
        var kept = reopened.execute(SCOPE, KEY + "new", "a", () -> { fail("newer record must replay"); return null; });
        assertTrue(kept.replayed()); assertEquals("new", kept.body());
        assertEquals(1, header().path("count").asInt());
        assertEquals(cutoff, reopened.usage().oldestCompletedAt());
    }

    @Test void purgeReturnsCapacitySoAFullStoreAdmitsNewKeys() {
        var settings = new IdempotencyLimits(1, 1024 * 1024, 4096, 250);
        var service = service(settings);
        service.execute(SCOPE, KEY, "a", () -> new InvocationIdempotency.StoredResponse(200, "ok"));
        assertEquals("IDEMPOTENCY_CAPACITY", assertThrows(RuleException.class, () -> service.execute(SCOPE, KEY + "2", "a", () -> { fail("full"); return null; })).resolvedCode());
        assertEquals(1, service.purgeExpired(System.currentTimeMillis() + DAY + 1000, deadline()));
        assertEquals("ok2", service.execute(SCOPE, KEY + "2", "a", () -> new InvocationIdempotency.StoredResponse(200, "ok2")).body());
    }

    @Test void retentionIsConfigurableAndBounded() {
        assertThrows(IllegalArgumentException.class, () -> new IdempotencyLimits(10, 1024 * 1024, 4096, 250, 0));
        assertThrows(IllegalArgumentException.class, () -> new IdempotencyLimits(10, 1024 * 1024, 4096, 250, 8761));
        assertEquals(IdempotencyLimits.DEFAULT_RETENTION_HOURS, limits.retentionHours());
        String name = "lingye.idempotency.retentionHours";
        String before = System.getProperty(name);
        try {
            System.setProperty(name, "48");
            assertEquals(48, IdempotencyLimits.configured().retentionHours());
            System.setProperty(name, "abc");
            assertThrows(IllegalArgumentException.class, IdempotencyLimits::configured);
        } finally { if (before == null) System.clearProperty(name); else System.setProperty(name, before); }
        var twoDays = new IdempotencyLimits(10, 1024 * 1024, 4096, 250, 48);
        var service = service(twoDays);
        service.execute(SCOPE, KEY, "a", () -> new InvocationIdempotency.StoredResponse(200, "ok"));
        var status = service.lookup(SCOPE, KEY);
        assertEquals(status.completedAt() + 2 * DAY, status.expiresAt());
        assertEquals(0, service.purgeExpired(status.completedAt() + DAY + 1, deadline()));
        // Retention is per process, not persisted: the same store opens under another window.
        assertEquals(1, service(limits).purgeExpired(status.completedAt() + DAY + 1, deadline()));
    }

    @Test void workerPurgesWithItsClockAndRecordsTheLastRun() {
        var service = service(limits);
        service.execute(SCOPE, KEY, "a", () -> new InvocationIdempotency.StoredResponse(200, "ok"));
        try (var worker = new IdempotencyRetention(() -> service, Clock.offset(Clock.systemUTC(), Duration.ofHours(25)), Duration.ofSeconds(5), Duration.ofMinutes(5))) {
            assertNull(worker.lastRun().at());
            var run = worker.runOnce();
            assertNotNull(run.at()); assertEquals(1, run.removed()); assertEquals(1, run.removedTotal()); assertNull(run.error());
            assertEquals(0, worker.runOnce().removed());
            assertEquals(1, worker.lastRun().removedTotal());
        }
        assertNull(service.lookup(SCOPE, KEY));
    }

    @Test void workerDoesNothingWithoutAStoreAndNeverCreatesOne() {
        assertFalse(FileInvocationIdempotencyStore.initialized(dir.resolve("records")));
        try (var worker = new IdempotencyRetention(() -> null)) {
            var run = worker.runOnce();
            assertEquals(0, run.removed()); assertNull(run.error());
        }
        assertFalse(Files.exists(dir.resolve("records")));
        service(limits);
        assertTrue(FileInvocationIdempotencyStore.initialized(dir.resolve("records")));
    }

    @Test void workerKeepsTheFailureUntilTheNextSuccessfulPass() {
        var service = service(limits);
        var supplier = new AtomicReference<java.util.function.Supplier<InvocationIdempotency>>(() -> { throw InvocationIdempotency.unavailable(); });
        try (var worker = new IdempotencyRetention(() -> supplier.get().get())) {
            var failed = worker.runOnce();
            assertTrue(failed.error().startsWith("IDEMPOTENCY_UNAVAILABLE"), failed.error());
            supplier.set(() -> service);
            assertNull(worker.runOnce().error());
        }
    }

    @Test void scheduledWorkerRunsAfterStartAndStopsOnClose() throws Exception {
        var passes = new AtomicInteger();
        var worker = new IdempotencyRetention(() -> { passes.incrementAndGet(); return null; }, Clock.systemUTC(), Duration.ofMillis(10), Duration.ofMillis(20));
        worker.start(); worker.start();
        long until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (passes.get() < 3 && System.nanoTime() < until) Thread.sleep(10);
        assertTrue(passes.get() >= 3, "passes=" + passes.get());
        worker.close();
        int stopped = passes.get();
        Thread.sleep(100);
        assertEquals(stopped, passes.get());
        worker.start();
        Thread.sleep(60);
        assertEquals(stopped, passes.get(), "a closed worker cannot be restarted");
    }
}
