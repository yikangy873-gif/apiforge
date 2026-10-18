package com.lingye.server.store;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import static org.junit.jupiter.api.Assertions.*;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class CallLogSlowForceProtectionTest {
    @TempDir Path dir;

    @Test void closeRacingWithAReservedAppendDrainsTheAcceptedRecordAndStopsItsWorker() throws Exception {
        System.setProperty("lingye.callLog.closeWaitMs", "100");
        try (var pool = Executors.newFixedThreadPool(2)) {
            for (int round = 0; round < 10; round++) {
                var store = new DurableCallLogStore(dir.resolve("race-" + round), 2, Duration.ZERO);
                var reservation = store.reserve(512);
                assertNotNull(reservation);
                var start = new CountDownLatch(1);
                try {
                    var append = pool.submit(() -> { start.await(); return store.append(Map.of("id", "reserved-before-close"), reservation); });
                    var close = pool.submit(() -> { start.await(); store.close(); return null; });
                    start.countDown();
                    append.get(3, TimeUnit.SECONDS); close.get(3, TimeUnit.SECONDS);
                    reservation.close(); reservation.close();
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                    while (Boolean.TRUE.equals(store.status().get("workerRunning")) && System.nanoTime() < deadline) Thread.sleep(5);
                    assertEquals(false, store.status().get("workerRunning"));
                    assertEquals(0, store.status().get("pendingCount"));
                    assertEquals(0, store.status().get("reservedCount"));
                    assertEquals(0L, store.status().get("reservedBytes"));
                    assertEquals(true, store.status().get("durable"));
                    assertEquals("reserved-before-close", store.snapshot().getFirst().get("id"));
                } finally { reservation.close(); store.close(); }
            }
        } finally { System.clearProperty("lingye.callLog.closeWaitMs"); }
    }

    @Test void failedPlatformStartupClosesItsInitializedWorker() throws Exception {
        var before = Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().startsWith("lingye-call-log-")).map(Thread::threadId).collect(java.util.stream.Collectors.toSet());
        java.nio.file.Files.writeString(dir.resolve("contract-catalog.json"), "invalid-catalog{");
        assertThrows(IllegalStateException.class, () -> new com.lingye.server.contract.Platform(dir, new com.lingye.server.datasource.PgConnectionTester(), new com.lingye.server.datasource.VersionRegistry(dir.resolve("versions.json")), null));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        java.util.Set<Long> remaining;
        do {
            remaining = Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().startsWith("lingye-call-log-") && !before.contains(t.threadId())).map(Thread::threadId).collect(java.util.stream.Collectors.toSet());
            if (remaining.isEmpty()) break;
            Thread.sleep(5);
        } while (System.nanoTime() < deadline);
        assertTrue(remaining.isEmpty(), "failed initialization must close its new journal worker");
    }

    @Test void oversizedExceptionalRecordMayGrowOnlyIntoUnreservedBytesAndCannotEvictAcceptedLogs() {
        System.setProperty("lingye.callLog.pendingBytes", "1024");
        try (var store = new DurableCallLogStore(dir, 3, Duration.ZERO)) {
            var first = store.reserve(100);
            var second = store.reserve(900);
            assertNotNull(first); assertNotNull(second);
            assertFalse(store.append(Map.of("id", "too-large", "errorMessage", "x".repeat(300)), first));
            first.close();
            assertEquals(900L, store.status().get("reservedBytes"));
            assertEquals(1L, store.status().get("droppedCount"));
            assertEquals(0, store.status().get("pendingCount"));
            second.close();
            var fitting = store.reserve(100);
            assertNotNull(fitting);
            assertTrue(store.append(Map.of("id", "grew", "errorMessage", "x".repeat(300)), fitting));
            assertEquals(0L, store.status().get("reservedBytes"));
            assertEquals("grew", store.snapshot().getFirst().get("id"));
        } finally { System.clearProperty("lingye.callLog.pendingBytes"); }
    }

    @Test void reservationsShareCountAndBytesWithPendingAndReleaseExactlyOnce() throws Exception {
        System.setProperty("lingye.callLog.pendingBytes", "1024");
        try (var store = new DurableCallLogStore(dir, 2, Duration.ZERO)) {
            var first = store.reserve(700);
            assertNotNull(first);
            assertNull(store.reserve(325), "byte reservation cannot overcommit");
            var second = store.reserve(300);
            assertNotNull(second);
            assertNull(store.reserve(1), "count reservation cannot overcommit");
            assertEquals(1000L, store.status().get("reservedBytes"));
            first.close(); first.close();
            assertEquals(300L, store.status().get("reservedBytes"));
            assertTrue(store.append(Map.of("id", "reserved"), second));
            second.close();
            assertEquals(0L, store.status().get("reservedBytes"));
            assertEquals(0L, store.status().get("pendingBytes"));
            assertEquals(0, store.status().get("reservedCount"));
        } finally { System.clearProperty("lingye.callLog.pendingBytes"); }
    }

    @Test void acceptedPendingRecordsAreNeverEvictedAndCapturedPagesReleaseTheirPayload() throws Exception {
        var pause = new AtomicBoolean();
        var forcing = new CountDownLatch(1); var release = new CountDownLatch(1);
        var store = new DurableCallLogStore(dir, 2, Duration.ZERO, Clock.systemUTC(), channel -> {
            if (pause.compareAndSet(true, false)) {
                forcing.countDown();
                try { release.await(10, TimeUnit.SECONDS); }
                catch (InterruptedException failure) { throw new IOException(failure); }
            }
            channel.force(true);
        });
        try {
            pause.set(true);
            assertFalse(store.append(Map.of("id", "first", "body", "x".repeat(1000))));
            assertTrue(forcing.await(2, TimeUnit.SECONDS));
            var page = store.query(row -> true, 2, 0);
            assertFalse(store.append(Map.of("id", "second")));
            assertFalse(store.append(Map.of("id", "rejected")));
            assertEquals(2, store.status().get("pendingCount"));
            assertEquals(java.util.List.of("second", "first"), store.snapshot().stream().map(r -> r.get("id")).toList());
            release.countDown();
            awaitDurablePending(store);
            assertEquals(0L, store.status().get("pendingBytes"));
            assertEquals("first", page.items().iterator().next().get("id"));
            // The frozen page holds the original Entry. It must now hold only a stable locator.
            var iterator = page.items().iterator();
            var entriesField = iterator.getClass().getDeclaredField("entries"); entriesField.setAccessible(true);
            var entries = (java.util.Iterator<?>) entriesField.get(iterator);
            var entry = entries.next();
            var bytes = entry.getClass().getDeclaredField("bytes"); bytes.setAccessible(true);
            assertNull(bytes.get(entry), "captured pages cannot retain an uncharged pending payload");
        } finally { release.countDown(); store.close(); }
    }

    @Test void closeIsBoundedAndReportsAWorkerStillInsideForce() throws Exception {
        var pause = new AtomicBoolean(); var forcing = new CountDownLatch(1); var release = new CountDownLatch(1);
        System.setProperty("lingye.callLog.closeWaitMs", "100");
        var store = new DurableCallLogStore(dir, 2, Duration.ZERO, Clock.systemUTC(), channel -> {
            if (pause.compareAndSet(true, false)) {
                forcing.countDown();
                try { release.await(10, TimeUnit.SECONDS); }
                catch (InterruptedException failure) { throw new IOException(failure); }
            }
            channel.force(true);
        });
        try {
            pause.set(true); assertFalse(store.append(Map.of("id", "waiting")));
            assertTrue(forcing.await(2, TimeUnit.SECONDS));
            assertTimeoutPreemptively(Duration.ofMillis(500), store::close);
            assertEquals(true, store.status().get("workerRunning"));
            assertEquals(true, store.status().get("closed"));
            assertEquals(false, store.status().get("durable"));
            assertNull(store.reserve(1));
            release.countDown(); awaitDurablePending(store);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (Boolean.TRUE.equals(store.status().get("workerRunning")) && System.nanoTime() < deadline) Thread.sleep(5);
            assertEquals(false, store.status().get("workerRunning"));
        } finally { release.countDown(); store.close(); System.clearProperty("lingye.callLog.closeWaitMs"); }
    }

    private static void awaitDurablePending(DurableCallLogStore store) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (((Number) store.status().get("pendingCount")).intValue() != 0 && System.nanoTime() < deadline) Thread.sleep(10);
        assertEquals(0, store.status().get("pendingCount"));
    }

    @Test void theFirstCallerReturnsUnconfirmedWithinItsWaitBudgetWhileForceIsStillBlocked() throws Exception {
        var pause = new AtomicBoolean();
        var forcing = new CountDownLatch(1); var release = new CountDownLatch(1); var returned = new CountDownLatch(1);
        try (var store = new DurableCallLogStore(dir, 100, Duration.ZERO, Clock.systemUTC(), channel -> {
            if (pause.compareAndSet(true, false)) {
                forcing.countDown();
                try { if (!release.await(10, TimeUnit.SECONDS)) throw new IOException("fixture force release timed out"); }
                catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new IOException(error); }
            }
            channel.force(true);
        }); var pool = Executors.newSingleThreadExecutor()) {
            pause.set(true);
            var append = pool.submit(() -> {
                try { return store.append(Map.of("id", "blocked-first-force")); }
                finally { returned.countDown(); }
            });
            try {
                assertTrue(forcing.await(3, TimeUnit.SECONDS), "the fixture must pause an actual first force");
                assertTrue(returned.await(1, TimeUnit.SECONDS), "the first append must not wait indefinitely inside disk force");
                assertFalse(append.get(100, TimeUnit.MILLISECONDS), "a force still blocked cannot be confirmed durable");
                assertEquals(false, store.status().get("durable"));
                assertEquals(1, store.status().get("pendingCount"));
            } finally {
                release.countDown(); append.get(5, TimeUnit.SECONDS);
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!Boolean.TRUE.equals(store.status().get("durable")) && System.nanoTime() < deadline) {
                store.snapshot(); Thread.sleep(10);
            }
            assertEquals(true, store.status().get("durable"));
            assertEquals(1, store.snapshot().size());
            assertEquals("blocked-first-force", store.snapshot().getFirst().get("id"));
        }
        try (var restarted = new DurableCallLogStore(dir, 100, Duration.ZERO)) {
            assertEquals(1, restarted.snapshot().size());
            assertEquals("blocked-first-force", restarted.snapshot().getFirst().get("id"));
        }
    }
}
