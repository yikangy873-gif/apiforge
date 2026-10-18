package com.lingye.server.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class DurableCallLogStoreTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void recordsSurviveRestartAndSnapshotsAreDetached(@TempDir Path dir) throws Exception {
        try (var store = open(dir, 100)) {
            assertTrue(store.append(row("first")));
            assertTrue(store.append(row("second")));
            var copy = store.snapshot();
            assertEquals(List.of("second", "first"), ids(copy));
            assertEquals(true, copy.getFirst().get("durable"));
            assertEquals("request-second", copy.getFirst().get("requestId"));
            @SuppressWarnings("unchecked") var params = (Map<String, Object>) copy.getFirst().get("requestParams");
            params.put("visible", "mutated");
            assertEquals("original", ((Map<?, ?>) store.snapshot().getFirst().get("requestParams")).get("visible"));
        }
        try (var restarted = open(dir, 100)) {
            assertEquals(List.of("second", "first"), ids(restarted.snapshot()));
            assertEquals(true, restarted.status().get("durable"));
        }
    }

    @Test void concurrentInstancesDoNotOverwriteEachOther(@TempDir Path dir) throws Exception {
        try (var left = open(dir, 1000); var right = open(dir, 1000);
             var pool = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var a = pool.submit(() -> { appendMany(left, "left-", 120, start); return null; });
            var b = pool.submit(() -> { appendMany(right, "right-", 120, start); return null; });
            start.countDown();
            a.get(30, TimeUnit.SECONDS);
            b.get(30, TimeUnit.SECONDS);
            assertEquals(240, left.snapshot().size());
            assertEquals(240, ids(right.snapshot()).stream().distinct().count());
        }
        try (var restarted = open(dir, 1000)) { assertEquals(240, restarted.snapshot().size()); }
    }

    @Test void concurrentJvmsShareTheStableFileLock(@TempDir Path dir) throws Exception {
        Path start = dir.resolve("start");
        Process left = writer(dir, start, "process-left-");
        Process right = writer(dir, start, "process-right-");
        try {
            Files.writeString(start, "go");
            assertTrue(left.waitFor(40, TimeUnit.SECONDS));
            assertTrue(right.waitFor(40, TimeUnit.SECONDS));
            assertEquals(0, left.exitValue(), Files.readString(dir.resolve("process-left-output")));
            assertEquals(0, right.exitValue(), Files.readString(dir.resolve("process-right-output")));
            try (var store = open(dir, 1000)) {
                assertEquals(160, store.snapshot().size());
                assertEquals(160, ids(store.snapshot()).stream().distinct().count());
            }
        } finally { left.destroyForcibly(); right.destroyForcibly(); }
    }

    @Test void retentionLimitsQueriesAndPeriodicallyCompactsTheJournal(@TempDir Path dir) throws Exception {
        try (var first = open(dir, 5); var second = open(dir, 5)) {
            for (int i = 0; i < 300; i++) assertTrue((i % 2 == 0 ? first : second).append(row("row-" + i)));
            assertEquals(List.of("row-299", "row-298", "row-297", "row-296", "row-295"), ids(first.snapshot()));
            assertTrue(Files.readAllLines(dir.resolve("open-calls.jsonl")).size() < 150, "journal must be compacted, not grow without limit");
        }
        try (var restarted = open(dir, 5)) { assertEquals(5, restarted.snapshot().size()); }
    }

    @Test void concurrentJvmsKeepAppendsWhenAnotherWriterAtomicallyCompacts(@TempDir Path dir) throws Exception {
        Path start = dir.resolve("start");
        Process left = writer(dir, start, "compact-left-", 200, 180);
        Process right = writer(dir, start, "compact-right-", 200, 180);
        try {
            Files.writeString(start, "go");
            assertTrue(left.waitFor(40, TimeUnit.SECONDS));
            assertTrue(right.waitFor(40, TimeUnit.SECONDS));
            assertEquals(0, left.exitValue(), Files.readString(dir.resolve("compact-left-output")));
            assertEquals(0, right.exitValue(), Files.readString(dir.resolve("compact-right-output")));
            try (var store = open(dir, 200)) {
                List<String> retained = ids(store.snapshot());
                assertEquals(200, retained.size());
                assertEquals(200, retained.stream().distinct().count());
                // After either writer finishes, the other can append at most 180 records.
                assertTrue(retained.contains("compact-left-179"));
                assertTrue(retained.contains("compact-right-179"));
                assertTrue(Files.readAllLines(dir.resolve("open-calls.jsonl")).size() < 329);
            }
        } finally { left.destroyForcibly(); right.destroyForcibly(); }
    }

    @Test void ageRetentionUsesRecordTimeAndAlsoExpiresDuringRead(@TempDir Path dir) {
        var clock = new MutableClock(Instant.parse("2026-10-15T00:00:00Z"));
        try (var store = new DurableCallLogStore(dir, 100, Duration.ofHours(1), clock)) {
            assertTrue(store.append(Map.of("id", "old", "at", "2026-10-15T05:00:00+08:00")));
            assertTrue(store.append(Map.of("id", "new", "at", "2026-10-15T07:30:00+08:00")));
            assertEquals(List.of("new"), ids(store.snapshot()));
            clock.now = clock.now.plus(Duration.ofHours(2));
            assertTrue(store.snapshot().isEmpty());
        }
    }

    @Test void legacyMigrationPreservesIdsOrderAndOriginalBytesAndRunsOnce(@TempDir Path dir) throws Exception {
        Path legacy = dir.resolve("open-calls.json");
        String original = json.writeValueAsString(List.of(row("newer"), row("older")));
        Files.writeString(legacy, original);
        try (var store = open(dir, 100)) {
            assertEquals(List.of("newer", "older"), ids(store.snapshot()));
            assertTrue(store.append(row("latest")));
        }
        assertEquals(original, Files.readString(legacy));
        Files.writeString(legacy, json.writeValueAsString(List.of(row("do-not-reimport"))));
        try (var restarted = open(dir, 100)) {
            assertEquals(List.of("latest", "newer", "older"), ids(restarted.snapshot()));
        }
    }

    @Test void tornFinalAppendIsRemovedBeforeWritingAgain(@TempDir Path dir) throws Exception {
        try (var store = open(dir, 100)) { assertTrue(store.append(row("complete"))); }
        Files.writeString(dir.resolve("open-calls.jsonl"), "{\"record\":{\"id\":\"torn", StandardOpenOption.APPEND);
        try (var recovered = open(dir, 100)) {
            assertEquals(List.of("complete"), ids(recovered.snapshot()));
            assertTrue(recovered.append(row("after-recovery")));
        }
        try (var restarted = open(dir, 100)) {
            assertEquals(List.of("after-recovery", "complete"), ids(restarted.snapshot()));
        }
    }

    @Test void corruptCompleteLineIsNotSilentlyTruncated(@TempDir Path dir) throws Exception {
        try (var store = open(dir, 100)) { assertTrue(store.append(row("complete"))); }
        Path journal = dir.resolve("open-calls.jsonl");
        Files.writeString(journal, "corrupt-complete-line\n", StandardOpenOption.APPEND);
        byte[] original = Files.readAllBytes(journal);
        try (var broken = open(dir, 100)) {
            assertFalse(broken.append(row("pending")));
            assertEquals(false, broken.status().get("durable"));
            assertArrayEquals(original, Files.readAllBytes(journal));
            assertEquals(false, broken.snapshot().stream().filter(r -> "pending".equals(r.get("id"))).findFirst().orElseThrow().get("durable"));
        }
    }

    @Test void failedWriteStaysVisibleAndRetriesWithoutDuplicates(@TempDir Path dir) throws Exception {
        try (var store = open(dir, 100)) {
            assertTrue(store.append(row("before")));
            Path journal = dir.resolve("open-calls.jsonl");
            Path saved = dir.resolve("saved.jsonl");
            Files.move(journal, saved);
            Files.createDirectory(journal);
            assertDoesNotThrow(() -> assertFalse(store.append(row("pending"))));
            assertEquals(false, store.status().get("durable"));
            assertEquals(1, store.status().get("pendingCount"));
            assertTrue(((Number) store.status().get("failureCount")).longValue() > 0);
            assertEquals(false, store.snapshot().getFirst().get("durable"));
            Files.delete(journal);
            Files.move(saved, journal);
            assertEquals(List.of("pending", "before"), ids(store.snapshot()));
            assertEquals(true, store.status().get("durable"));
            assertEquals(0, store.status().get("pendingCount"));
            assertEquals(true, store.snapshot().getFirst().get("durable"));
        }
        try (var restarted = open(dir, 100)) { assertEquals(List.of("pending", "before"), ids(restarted.snapshot())); }
    }

    @Test void badLegacyInputRemainsUntouchedAndFailureCanRecover(@TempDir Path dir) throws Exception {
        Path legacy = dir.resolve("open-calls.json");
        Files.writeString(legacy, "not-json{credential-value");
        try (var store = open(dir, 100)) {
            assertEquals(false, store.status().get("durable"));
            assertFalse(store.append(row("pending")));
            assertEquals("not-json{credential-value", Files.readString(legacy));
            assertFalse(Files.exists(dir.resolve("open-calls.jsonl")));
            Files.writeString(legacy, json.writeValueAsString(List.of(row("legacy"))));
            assertEquals(List.of("pending", "legacy"), ids(store.snapshot()));
            assertEquals(true, store.status().get("durable"));
        }
    }

    @Test void failedForceDoesNotReportDurableAndRetryDoesNotDuplicateCompleteRecords(@TempDir Path dir) throws Exception {
        for (int failAt : List.of(1, 2)) {
            Path data = dir.resolve("force-" + failAt);
            var callsUntilFailure = new AtomicInteger();
            try (var store = new DurableCallLogStore(data, 100, Duration.ZERO, Clock.systemUTC(), channel -> {
                if (callsUntilFailure.get() > 0 && callsUntilFailure.decrementAndGet() == 0) throw new IOException("synthetic force failure");
                channel.force(true);
            })) {
                assertTrue(store.append(row("before")));
                callsUntilFailure.set(failAt);
                assertFalse(store.append(row("uncertain")), "file/directory force " + failAt + " must complete before success");
                assertEquals(false, store.status().get("durable"));
                assertEquals(1, store.status().get("pendingCount"));
                assertEquals(List.of("uncertain", "before"), ids(store.snapshot()));
                assertEquals(true, store.status().get("durable"));
                assertEquals(0, store.status().get("pendingCount"));
            }
            try (var restarted = open(data, 100)) { assertEquals(List.of("uncertain", "before"), ids(restarted.snapshot())); }
        }
    }

    @Test void prolongedFailureBoundsPendingMemoryAndKeepsHistoricalLossVisibleAfterRecovery(@TempDir Path dir) throws Exception {
        for (int maxCount : List.of(5, 500)) {
            Path data = dir.resolve("limit-" + maxCount);
            int pendingLimit = Math.min(maxCount, 100);
            try (var store = open(data, maxCount)) {
                Path journal = data.resolve("open-calls.jsonl");
                Path saved = data.resolve("saved.jsonl");
                Files.move(journal, saved);
                Files.createDirectory(journal);
                for (int i = 0; i < pendingLimit + 4; i++) assertFalse(store.append(row("pending-" + i)));
                assertEquals(pendingLimit, store.status().get("pendingCount"));
                assertEquals(4L, store.status().get("droppedCount"));
                assertEquals(pendingLimit, store.snapshot().size());
                Files.delete(journal);
                Files.move(saved, journal);
                assertEquals(pendingLimit, store.snapshot().size());
                assertEquals(0, store.status().get("pendingCount"));
                assertEquals(4L, store.status().get("droppedCount"));
                assertEquals(false, store.status().get("durable"), "recovery must not hide the historical loss");
                assertEquals("CALL_LOG_RECORDS_DROPPED", store.status().get("lastFailureCode"));
                assertTrue(store.append(row("healthy-again")), "new records can still be forced after recovery");
                assertEquals(true, store.snapshot().getFirst().get("durable"));
                assertEquals(false, store.status().get("durable"));
            }
            try (var restarted = open(data, maxCount)) {
                assertEquals(4L, restarted.status().get("droppedCount"));
                assertEquals(false, restarted.status().get("durable"));
            }
        }
    }

    @Test void separateWritersMergeHistoricalLossMarkersAndCompactionPreservesThem(@TempDir Path dir) throws Exception {
        try (var left = open(dir, 200); var right = open(dir, 200)) {
            Path journal = dir.resolve("open-calls.jsonl");
            Path saved = dir.resolve("saved.jsonl");
            Files.move(journal, saved);
            Files.createDirectory(journal);
            for (int i = 0; i < 104; i++) assertFalse(left.append(row("left-" + i)));
            for (int i = 0; i < 106; i++) assertFalse(right.append(row("right-" + i)));
            Files.delete(journal);
            Files.move(saved, journal);
            left.snapshot();
            right.snapshot();
            left.snapshot();
            assertEquals(10L, left.status().get("droppedCount"));
            assertEquals(10L, right.status().get("droppedCount"));
            for (int i = 0; i < 350; i++) assertTrue(left.append(row("healthy-" + i)));
        }
        try (var restarted = open(dir, 200)) {
            assertEquals(10L, restarted.status().get("droppedCount"));
            assertEquals(false, restarted.status().get("durable"));
            assertEquals(200, restarted.snapshot().size());
        }
    }

    @Test void externalWriterLockHasABoundedWaitAndPendingRecordRecovers(@TempDir Path dir) throws Exception {
        try (var store = open(dir, 100)) {
            Process holder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                    System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                    DurableCallLogLockProcess.class.getName(), dir.toString())
                    .redirectErrorStream(true).redirectOutput(dir.resolve("lock-process-output").toFile()).start();
            try {
                long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
                while (!Files.exists(dir.resolve("lock-ready")) && System.nanoTime() < deadline) Thread.sleep(10);
                assertTrue(Files.exists(dir.resolve("lock-ready")), "external writer must own the lock before append");
                assertTimeoutPreemptively(Duration.ofSeconds(2), () -> assertFalse(store.append(row("waiting"))));
                assertEquals(false, store.status().get("durable"));
                assertEquals(1, store.status().get("pendingCount"));
                Files.writeString(dir.resolve("release-lock"), "release");
                assertTrue(holder.waitFor(10, TimeUnit.SECONDS));
                assertEquals(0, holder.exitValue());
                assertEquals(List.of("waiting"), ids(store.snapshot()));
                assertEquals(true, store.status().get("durable"));
            } finally { holder.destroyForcibly(); }
        }
    }

    @Test void sameJvmWriterLockHasABoundedWait(@TempDir Path dir) throws Exception {
        var pause = new AtomicBoolean();
        var holding = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var first = new DurableCallLogStore(dir, 100, Duration.ZERO, Clock.systemUTC(), channel -> {
                 if (pause.compareAndSet(true, false)) {
                     holding.countDown();
                     try { if (!release.await(10, TimeUnit.SECONDS)) throw new IOException("test release timed out"); }
                     catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IOException(interrupted); }
                 }
                 channel.force(true);
             }); var second = open(dir, 100); var pool = Executors.newSingleThreadExecutor()) {
            pause.set(true);
            var writing = pool.submit(() -> first.append(row("first")));
            try {
                assertTrue(holding.await(5, TimeUnit.SECONDS));
                assertTimeoutPreemptively(Duration.ofSeconds(2), () -> assertFalse(second.append(row("second"))));
            } finally { release.countDown(); }
            assertFalse(writing.get(10, TimeUnit.SECONDS), "the first caller times out while its force remains blocked");
            assertEquals(List.of("second", "first"), ids(second.snapshot()));
            assertEquals(true, second.status().get("durable"));
        }
    }

    @Test void interruptedAppendPreservesInterruptAndCanRecover(@TempDir Path dir) {
        try (var store = open(dir, 100)) {
            try {
                Thread.currentThread().interrupt();
                assertFalse(store.append(row("interrupted")));
                assertTrue(Thread.currentThread().isInterrupted());
            } finally { Thread.interrupted(); }
            assertEquals(List.of("interrupted"), ids(store.snapshot()));
            assertEquals(true, store.status().get("durable"));
        }
    }

    @Test void aNewJournalGenerationDoesNotReuseStaleCachedRows(@TempDir Path dir) throws Exception {
        Path current = dir.resolve("current");
        Path replacement = dir.resolve("replacement");
        try (var store = open(current, 100)) {
            assertTrue(store.append(row("before")));
            try (var next = open(replacement, 100)) {
                assertTrue(next.append(row("actual")));
                assertTrue(next.append(row("newest")));
            }
            // Preserve the inode while replacing with a longer, valid journal: this also models
            // a cached inode number being reused after multiple atomic compactions.
            Files.write(current.resolve("open-calls.jsonl"), Files.readAllBytes(replacement.resolve("open-calls.jsonl")));
            assertEquals(List.of("newest", "actual"), ids(store.snapshot()));
        }
    }

    @Test void sameInstanceSlowForceDoesNotBlockStatusPendingAppendsSnapshotsOrClose(@TempDir Path dir) throws Exception {
        var pause = new AtomicBoolean();
        var forcing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var store = new DurableCallLogStore(dir, 100, Duration.ZERO, Clock.systemUTC(), channel -> {
                 if (pause.compareAndSet(true, false)) {
                     forcing.countDown();
                     try { if (!release.await(10, TimeUnit.SECONDS)) throw new IOException("test release timed out"); }
                     catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IOException(interrupted); }
                 }
                 channel.force(true);
             }); var pool = Executors.newSingleThreadExecutor()) {
            pause.set(true);
            var original = pool.submit(() -> store.append(row("first")));
            try {
                assertTrue(forcing.await(5, TimeUnit.SECONDS));
                assertTimeoutPreemptively(Duration.ofMillis(300), () -> assertEquals(1, store.status().get("pendingCount")));
                assertTimeoutPreemptively(Duration.ofSeconds(1), () -> assertFalse(store.append(row("second"))));
                assertTimeoutPreemptively(Duration.ofSeconds(1), () -> {
                    assertEquals(List.of("second", "first"), ids(store.snapshot()));
                    assertEquals(2, store.status().get("pendingCount"));
                    assertEquals(false, store.status().get("durable"));
                });
                assertTimeoutPreemptively(Duration.ofMillis(1500), store::close);
            } finally { release.countDown(); }
            assertFalse(original.get(5, TimeUnit.SECONDS), "the force was not confirmed inside appendWait");
            assertEquals(List.of("second", "first"), ids(store.snapshot()));
            assertEquals(0, store.status().get("pendingCount"));
            assertEquals(0L, store.status().get("droppedCount"));
            assertEquals(true, store.status().get("durable"));
        }
        try (var restarted = open(dir, 100)) { assertEquals(List.of("second", "first"), ids(restarted.snapshot())); }
    }

    @Test void concurrentAppendsToOneInstanceRetainEveryForcedRecord(@TempDir Path dir) throws Exception {
        try (var store = open(dir, 1000); var pool = Executors.newFixedThreadPool(6)) {
            var start = new CountDownLatch(1);
            var writing = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int worker = 0; worker < 6; worker++) {
                String prefix = "worker-" + worker + "-";
                writing.add(pool.submit(() -> { appendMany(store, prefix, 30, start); return null; }));
            }
            start.countDown();
            for (var writer : writing) writer.get(30, TimeUnit.SECONDS);
            assertEquals(180, ids(store.snapshot()).stream().distinct().count());
            assertEquals(0, store.status().get("pendingCount"));
            assertEquals(0L, store.status().get("droppedCount"));
        }
        try (var restarted = open(dir, 1000)) { assertEquals(180, restarted.snapshot().size()); }
    }

    @Test void foreignCompleteRecordIsNotPublishedAsDurableBeforeItsForceSucceeds(@TempDir Path dir) throws Exception {
        var pauseReader = new AtomicBoolean();
        var failWriter = new AtomicBoolean();
        var forcing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var reader = new DurableCallLogStore(dir, 100, Duration.ZERO, Clock.systemUTC(), channel -> {
                 if (pauseReader.compareAndSet(true, false)) {
                     forcing.countDown();
                     try { if (!release.await(10, TimeUnit.SECONDS)) throw new IOException("test release timed out"); }
                     catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IOException(interrupted); }
                 }
                 channel.force(true);
             }); var writer = new DurableCallLogStore(dir, 100, Duration.ZERO, Clock.systemUTC(), channel -> {
                 if (failWriter.compareAndSet(true, false)) throw new IOException("synthetic unconfirmed complete append");
                 channel.force(true);
             }); var pool = Executors.newSingleThreadExecutor()) {
            failWriter.set(true);
            assertFalse(writer.append(row("foreign")));
            assertEquals(true, reader.status().get("durable"), "reader has only its prior empty, forced view so far");
            pauseReader.set(true);
            var verifying = pool.submit(reader::snapshot);
            try {
                assertTrue(forcing.await(5, TimeUnit.SECONDS));
                assertEquals(false, reader.status().get("durable"), "complete foreign bytes await force confirmation");
                assertTimeoutPreemptively(Duration.ofSeconds(1), () -> assertTrue(reader.snapshot().isEmpty(),
                        "a concurrent snapshot may only expose the previously confirmed cache"));
            } finally { release.countDown(); }
            assertTrue(verifying.get(5, TimeUnit.SECONDS).isEmpty(), "a timed-out refresh preserves its previously confirmed view");
            var confirmed = reader.snapshot();
            assertEquals(List.of("foreign"), ids(confirmed));
            assertEquals(true, confirmed.getFirst().get("durable"));
            assertEquals(true, reader.status().get("durable"));
        }
    }

    private static DurableCallLogStore open(Path dir, int max) { return new DurableCallLogStore(dir, max, Duration.ZERO); }
    static Map<String, Object> row(String id) {
        return Map.of("id", id, "requestId", "request-" + id, "at", "2026-10-15T08:00:00+08:00",
                "requestParams", Map.of("visible", "original"), "outcome", "success");
    }
    private static List<String> ids(List<Map<String, Object>> rows) { return rows.stream().map(r -> (String) r.get("id")).toList(); }
    private static void appendMany(DurableCallLogStore store, String prefix, int count, CountDownLatch start) throws Exception {
        start.await();
        for (int i = 0; i < count; i++) assertTrue(store.append(row(prefix + i)));
    }
    private static Process writer(Path dir, Path start, String prefix) throws Exception {
        return writer(dir, start, prefix, 1000, 80);
    }
    private static Process writer(Path dir, Path start, String prefix, int maxCount, int writes) throws Exception {
        return new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                DurableCallLogWriterProcess.class.getName(), dir.toString(), start.toString(), prefix, String.valueOf(maxCount), String.valueOf(writes))
                .redirectErrorStream(true).redirectOutput(dir.resolve(prefix + "output").toFile()).start();
    }
    private static final class MutableClock extends Clock {
        private Instant now;
        private MutableClock(Instant now) { this.now = now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }
}
