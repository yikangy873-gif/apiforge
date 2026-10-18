package com.lingye.server.datasource;

import com.lingye.server.RuleException;
import com.lingye.server.sql.SqlSession;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SourceAdmissionTest {
    private SourceAdmission admission() { return new SourceAdmission(new SourceAdmission.Limits(6, 4, 2, 2, Duration.ofMillis(200))); }
    private long deadline() { return System.nanoTime() + TimeUnit.SECONDS.toNanos(5); }

    @Test void publishedWaitersAreBoundedAndReleaseAllowsTheFirstWaiterToProceed() throws Exception {
        try (var admission = admission()) {
            var held = new ArrayList<SourceAdmission.Lease>();
            var queued = new ArrayList<CompletableFuture<SourceAdmission.Lease>>();
            try {
                for (int i = 0; i < 4; i++) held.add(admission.acquire("a", SourceAdmission.Kind.PUBLISHED, deadline()));
                for (int i = 0; i < 2; i++) {
                    var future = new CompletableFuture<SourceAdmission.Lease>();
                    queued.add(future);
                    Thread.ofVirtual().start(() -> { try { future.complete(admission.acquire("a", SourceAdmission.Kind.PUBLISHED, deadline())); } catch (Throwable error) { future.completeExceptionally(error); } });
                    awaitWaiting(admission, i + 1);
                }
                long started = System.nanoTime();
                assertBusy(assertThrows(RuleException.class, () -> admission.acquire("a", SourceAdmission.Kind.PUBLISHED, deadline())));
                assertTrue(System.nanoTime() - started < TimeUnit.MILLISECONDS.toNanos(150));
                assertEquals(4, admission.snapshot("a").published());
                assertEquals(2, admission.snapshot("a").waiting());
                try (var other = admission.acquire("b", SourceAdmission.Kind.PUBLISHED, deadline())) { assertNotNull(other); }
                held.removeFirst().close();
                held.add(queued.getFirst().get(1, TimeUnit.SECONDS));
            } finally {
                held.forEach(SourceAdmission.Lease::close);
                for (var future : queued) {
                    try { future.get(1, TimeUnit.SECONDS).close(); } catch (java.util.concurrent.ExecutionException ignored) {}
                }
            }
            assertEquals(0, admission.trackedSources(), "Idle source state must be removed");
        }
    }

    @Test void testsRejectWithoutWaitingAndPreservePublishedCapacity() {
        try (var admission = admission(); var first = admission.acquire("a", SourceAdmission.Kind.TEST, deadline()); var second = admission.acquire("a", SourceAdmission.Kind.TEST, deadline())) {
            assertBusy(assertThrows(RuleException.class, () -> admission.acquire("a", SourceAdmission.Kind.TEST, deadline())));
            var published = new ArrayList<SourceAdmission.Lease>();
            try {
                for (int i = 0; i < 4; i++) published.add(admission.acquire("a", SourceAdmission.Kind.PUBLISHED, deadline()));
                assertEquals(6, admission.snapshot("a").active());
            } finally { published.forEach(SourceAdmission.Lease::close); }
        }
    }

    @Test void sourceWaitTimeoutIsIndependentOfTheLongSqlDeadline() {
        try (var admission = admission()) {
            var held = new ArrayList<SourceAdmission.Lease>();
            try {
                for (int i = 0; i < 4; i++) held.add(admission.acquire("a", SourceAdmission.Kind.PUBLISHED, deadline()));
                long started = System.nanoTime();
                assertBusy(assertThrows(RuleException.class, () -> admission.acquire("a", SourceAdmission.Kind.PUBLISHED, started + TimeUnit.HOURS.toNanos(1))));
                long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                assertTrue(elapsed >= 150 && elapsed < 700, "The configured source wait is 200ms: " + elapsed);
                assertEquals(0, admission.snapshot("a").waiting());
            } finally { held.forEach(SourceAdmission.Lease::close); }
        }
    }

    @Test void aSlotReleasedAfterTheWaitBudgetCannotAdmitALateWaiter() throws Exception {
        try (var admission = admission()) {
            var held = new ArrayList<SourceAdmission.Lease>();
            try {
                for (int i = 0; i < 4; i++) held.add(admission.acquire("a", SourceAdmission.Kind.PUBLISHED, deadline()));
                var result = new CompletableFuture<Object>();
                Thread.ofVirtual().start(() -> {
                    try { result.complete(admission.acquire("a", SourceAdmission.Kind.PUBLISHED, deadline())); }
                    catch (Throwable error) { result.complete(error); }
                });
                awaitWaiting(admission, 1);
                synchronized (admission) {
                    Thread.sleep(250);
                    held.removeFirst().close();
                }
                Object observed = result.get(1, TimeUnit.SECONDS);
                if (observed instanceof SourceAdmission.Lease lease) lease.close();
                assertBusy(assertInstanceOf(RuleException.class, observed,
                        "A source waiter whose 200ms budget expired must reject even when a slot is available on delayed wake-up"));
                assertEquals(0, admission.snapshot("a").waiting());
                assertEquals(3, admission.snapshot("a").active());
            } finally { held.forEach(SourceAdmission.Lease::close); }
            assertEquals(0, admission.trackedSources());
        }
    }

    @Test void interruptionRemovesTheWaiterAndDoesNotLoseActivePermits() throws Exception {
        try (var admission = admission()) {
            var held = new ArrayList<SourceAdmission.Lease>();
            try {
                for (int i = 0; i < 4; i++) held.add(admission.acquire("a", SourceAdmission.Kind.PUBLISHED, deadline()));
                var result = new CompletableFuture<Throwable>();
                Thread waiting = Thread.ofVirtual().start(() -> {
                    try { admission.acquire("a", SourceAdmission.Kind.PUBLISHED, deadline()).close(); result.complete(new AssertionError("Interrupted waiter must not acquire")); }
                    catch (Throwable error) { assertTrue(Thread.currentThread().isInterrupted()); result.complete(error); }
                });
                awaitWaiting(admission, 1);
                waiting.interrupt();
                assertInstanceOf(RuleException.class, result.get(1, TimeUnit.SECONDS));
                assertEquals(0, admission.snapshot("a").waiting());
                assertEquals(4, admission.snapshot("a").active());
            } finally { held.forEach(SourceAdmission.Lease::close); }
            assertEquals(0, admission.trackedSources());
        }
    }

    @Test void shortHttpCapacityLeavesAnotherSourcesSlotAndShrinkingDoesNotLoseLeases() {
        try (var admission = admission()) {
            admission.setPublishedHttpCapacity(4);
            assertEquals(3, admission.effectivePublishedLimit());
            assertEquals(0, admission.effectivePublishedWaiters());
            var leases = new ArrayList<SourceAdmission.Lease>();
            try {
                for (int i = 0; i < 3; i++) leases.add(admission.acquire("a", SourceAdmission.Kind.PUBLISHED, deadline()));
                assertBusy(assertThrows(RuleException.class, () -> admission.acquire("a", SourceAdmission.Kind.PUBLISHED, deadline())));
                admission.setPublishedHttpCapacity(1);
                assertEquals(3, admission.snapshot("a").active());
                assertBusy(assertThrows(RuleException.class, () -> admission.acquire("a", SourceAdmission.Kind.PUBLISHED, deadline())));
            } finally { leases.forEach(SourceAdmission.Lease::close); }
            assertEquals(0, admission.trackedSources());
            try (var lease = admission.acquire("a", SourceAdmission.Kind.PUBLISHED, deadline())) { assertNotNull(lease); }
        }
    }

    @Test void operationDeadlineCanEndTheSourceWaitEarlierAndDoubleCloseIsSafe() {
        try (var admission = admission()) {
            var held = new ArrayList<SourceAdmission.Lease>();
            try {
                for (int i = 0; i < 4; i++) held.add(admission.acquire("a", SourceAdmission.Kind.PUBLISHED, deadline()));
                var timeout = assertThrows(RuleException.class, () -> admission.acquire("a", SourceAdmission.Kind.PUBLISHED, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(20)));
                assertEquals(504, timeout.status);
                assertEquals("TIMEOUT", timeout.resolvedCode());
                held.getFirst().close(); held.getFirst().close();
                assertEquals(3, admission.snapshot("a").active());
            } finally { held.forEach(SourceAdmission.Lease::close); }
        }
    }

    @Test void failedSessionAcquisitionReleasesItsLease() {
        try (var admission = admission()) {
            for (int i = 0; i < 8; i++) assertThrows(IllegalStateException.class,
                    () -> admission.open("a", SourceAdmission.Kind.PUBLISHED, deadline(), () -> { throw new IllegalStateException("connection refused"); }));
            assertEquals(0, admission.trackedSources());
        }
    }

    @Test void failedSessionCloseStillReleasesTheLeaseExactlyOnce() {
        try (var admission = admission()) {
            var closes = new java.util.concurrent.atomic.AtomicInteger();
            SqlSession delegate = new SqlSession() {
                public void begin(int seconds) {}
                public QueryResult execute(String sql, List<Object> params, int seconds, int rows) { return new QueryResult(List.of(), List.of(), -1, true); }
                public void commit() {}
                public boolean rollback() { return true; }
                public void close() { closes.incrementAndGet(); throw new IllegalStateException("close failed"); }
            };
            var session = admission.open("a", SourceAdmission.Kind.PUBLISHED, deadline(), () -> delegate);
            assertThrows(IllegalStateException.class, session::close);
            assertDoesNotThrow(session::close);
            assertEquals(1, closes.get());
            assertEquals(0, admission.trackedSources());
        }
    }

    private void awaitWaiting(SourceAdmission admission, int expected) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        while (admission.snapshot("a").waiting() != expected && System.nanoTime() < end) Thread.sleep(1);
        assertEquals(expected, admission.snapshot("a").waiting());
    }

    private void assertBusy(RuleException error) { assertEquals(429, error.status); assertEquals("SOURCE_BUSY", error.resolvedCode()); }
}
