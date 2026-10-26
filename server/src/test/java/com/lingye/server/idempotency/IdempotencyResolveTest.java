package com.lingye.server.idempotency;

import com.lingye.server.RuleException;
import com.lingye.server.datasource.SecretBox;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

/** Operator resolution of unknown claims after manual reconciliation of the business result. */
class IdempotencyResolveTest {
    @TempDir Path dir;
    final IdempotencyLimits limits = new IdempotencyLimits(10, 1024 * 1024, 4096, 250);
    static final String SCOPE = "POST /orders caller-secret";
    static final String KEY = "order-key-1234";
    static final long OLD_ENOUGH = Duration.ofMinutes(IdempotencyLimits.DEFAULT_RESOLVE_MIN_AGE_MINUTES).toMillis();
    static final InvocationIdempotency.StoredResponse MARKER = new InvocationIdempotency.StoredResponse(409, "{\"code\":\"IDEMPOTENCY_RESOLVED_EXECUTED\"}");

    InvocationIdempotency service(IdempotencyLimits settings) {
        return new InvocationIdempotency(new FileInvocationIdempotencyStore(dir.resolve("records"), settings), SecretBox.load(dir.resolve("secrets")), settings);
    }

    long leaveUnknown(InvocationIdempotency service, String key) {
        assertEquals("IDEMPOTENCY_UNKNOWN", assertThrows(RuleException.class, () -> service.execute(SCOPE, key, "a", () -> { throw new IllegalStateException("after effect"); })).resolvedCode());
        return service.lookup(SCOPE, key).createdAt();
    }

    String code(Runnable action) { return assertThrows(RuleException.class, action::run).resolvedCode(); }

    @Test void notExecutedDeletesTheClaimReturnsItsCapacityAndTheKeyRunsAgain() {
        var settings = new IdempotencyLimits(1, 1024 * 1024, 4096, 250);
        var service = service(settings); var effects = new AtomicInteger();
        long createdAt = leaveUnknown(service, KEY);
        assertEquals("IDEMPOTENCY_CAPACITY", code(() -> service.execute(SCOPE, KEY + "2", "a", () -> { fail(); return null; })));

        assertEquals("IDEMPOTENCY_RESOLVE_TOO_EARLY", code(() -> service.resolveUnknown(SCOPE, KEY, createdAt, null, createdAt + OLD_ENOUGH - 1)));
        assertEquals("unknown", service.lookup(SCOPE, KEY).state());
        assertNull(service.resolveUnknown(SCOPE, KEY, createdAt, null, createdAt + OLD_ENOUGH));
        assertNull(service(settings).lookup(SCOPE, KEY));
        var usage = service.usage();
        assertEquals(0, usage.records()); assertEquals(0, usage.storedBytes()); assertEquals(0, usage.unknownRecords());

        var again = service.execute(SCOPE, KEY, "a", () -> { effects.incrementAndGet(); return new InvocationIdempotency.StoredResponse(201, "second"); });
        assertFalse(again.replayed()); assertEquals(1, effects.get());
        assertTrue(service.execute(SCOPE, KEY, "a", () -> { fail("result must replay"); return null; }).replayed());
    }

    @Test void executedBecomesCompletedReplaysTheMarkerAndExpiresLikeAnyResult() {
        var service = service(limits);
        long createdAt = leaveUnknown(service, KEY);
        long now = createdAt + OLD_ENOUGH;
        var status = service.resolveUnknown(SCOPE, KEY, createdAt, MARKER, now);
        assertEquals("completed", status.state()); assertEquals(409, status.status()); assertEquals(createdAt, status.createdAt());
        assertEquals(status.completedAt() + Duration.ofHours(24).toMillis(), status.expiresAt());

        var replay = service(limits).execute(SCOPE, KEY, "a", () -> { fail("an executed business must not run again"); return null; });
        assertTrue(replay.replayed()); assertEquals(409, replay.status()); assertEquals(MARKER.body(), replay.body());
        var usage = service.usage();
        assertEquals(1, usage.records()); assertEquals(0, usage.unknownRecords());
        assertTrue(usage.storedBytes() < limits.reservationBytes(), "the full reservation is returned");
        // The same fingerprint rule still applies after resolution.
        assertEquals("IDEMPOTENCY_CONFLICT", code(() -> service.execute(SCOPE, KEY, "b", () -> null)));

        assertEquals(1, service.purgeExpired(status.completedAt() + Duration.ofHours(24).toMillis() + 1, System.nanoTime() + 10_000_000_000L));
        assertNull(service.lookup(SCOPE, KEY));
    }

    @Test void refusesChangedMissingCompletedAndInFlightClaimsWithoutChangingThem() throws Exception {
        var service = service(limits);
        long createdAt = leaveUnknown(service, KEY);
        long now = createdAt + OLD_ENOUGH;
        assertEquals("IDEMPOTENCY_RECORD_CHANGED", code(() -> service.resolveUnknown(SCOPE, KEY, createdAt - 1, null, now)));
        assertEquals("IDEMPOTENCY_NOT_FOUND", code(() -> service.resolveUnknown(SCOPE, KEY + "x", createdAt, null, now)));
        assertEquals("IDEMPOTENCY_NOT_FOUND", code(() -> service.resolveUnknown("POST /orders other-caller", KEY, createdAt, null, now)));
        service.execute(SCOPE, KEY + "done", "a", () -> new InvocationIdempotency.StoredResponse(200, "ok"));
        long doneAt = service.lookup(SCOPE, KEY + "done").createdAt();
        assertEquals("IDEMPOTENCY_NOT_UNKNOWN", code(() -> service.resolveUnknown(SCOPE, KEY + "done", doneAt, null, doneAt + OLD_ENOUGH)));
        assertEquals("unknown", service.lookup(SCOPE, KEY).state());
        assertEquals("completed", service.lookup(SCOPE, KEY + "done").state());

        var entered = new CountDownLatch(1); var finish = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var running = executor.submit(() -> service.execute(SCOPE, KEY + "run", "a", () -> {
                entered.countDown();
                try { assertTrue(finish.await(5, TimeUnit.SECONDS)); } catch (InterruptedException error) { throw new RuntimeException(error); }
                return new InvocationIdempotency.StoredResponse(200, "late");
            }));
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            long runningAt = service.lookup(SCOPE, KEY + "run").createdAt();
            try { assertEquals("IDEMPOTENCY_IN_FLIGHT", code(() -> service.resolveUnknown(SCOPE, KEY + "run", runningAt, null, runningAt + 10 * OLD_ENOUGH))); }
            finally { finish.countDown(); }
            assertEquals("late", running.get(3, TimeUnit.SECONDS).body());
        }
    }

    @Test void aLateCompletionAfterResolutionNeverOverwritesIt() throws Exception {
        // Another process resolved the claim while this one was still executing beyond every timeout.
        var running = service(limits); var operator = service(limits);
        var entered = new CountDownLatch(1); var finish = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var task = executor.submit(() -> assertThrows(RuleException.class, () -> running.execute(SCOPE, KEY, "a", () -> {
                entered.countDown();
                try { assertTrue(finish.await(5, TimeUnit.SECONDS)); } catch (InterruptedException error) { throw new RuntimeException(error); }
                return new InvocationIdempotency.StoredResponse(200, "late");
            })).resolvedCode());
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            long createdAt = operator.lookup(SCOPE, KEY).createdAt();
            assertEquals("completed", operator.resolveUnknown(SCOPE, KEY, createdAt, MARKER, createdAt + OLD_ENOUGH).state());
            finish.countDown();
            assertEquals("IDEMPOTENCY_UNKNOWN", task.get(3, TimeUnit.SECONDS));
        }
        assertEquals(MARKER.body(), service(limits).execute(SCOPE, KEY, "a", () -> null).body());
    }

    @Test void resolveAgeIsConfigurableWithinBounds() {
        String name = "lingye.idempotency.resolveMinAgeMinutes";
        try {
            System.setProperty(name, "5");
            assertEquals(5, IdempotencyLimits.configured().resolveMinAgeMinutes());
            System.setProperty(name, "0");
            assertThrows(IllegalArgumentException.class, IdempotencyLimits::configured);
            System.setProperty(name, "10081");
            assertThrows(IllegalArgumentException.class, IdempotencyLimits::configured);
        } finally { System.clearProperty(name); }
        assertEquals(IdempotencyLimits.DEFAULT_RESOLVE_MIN_AGE_MINUTES, IdempotencyLimits.configured().resolveMinAgeMinutes());
        var five = new IdempotencyLimits(10, 1024 * 1024, 4096, 250, 24, 5);
        var service = service(five);
        long createdAt = leaveUnknown(service, KEY);
        assertNull(service.resolveUnknown(SCOPE, KEY, createdAt, null, createdAt + Duration.ofMinutes(5).toMillis()));
    }
}
