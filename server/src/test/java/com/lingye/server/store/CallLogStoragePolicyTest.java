package com.lingye.server.store;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import static org.junit.jupiter.api.Assertions.*;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class CallLogStoragePolicyTest {
    @TempDir Path dir;
    @AfterEach void clear() {
        for (String key : new String[]{"minFreeBytes", "archiveMaxAgeSeconds", "archiveMaxBytes", "archiveGraceSeconds"})
            System.clearProperty("lingye.callLog." + key);
    }
    static Path archive(Path directory, Instant modified) throws Exception {
        String generation = UUID.randomUUID().toString();
        String name = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(generation.getBytes(StandardCharsets.UTF_8)));
        Path path = Files.createDirectories(directory.resolve("open-calls-archive")).resolve(name + ".jsonl");
        Files.writeString(path, "{\"format\":\"lingye-call-log\",\"version\":1,\"generation\":\"" + generation + "\",\"losses\":{}}\n");
        Files.setLastModifiedTime(path, FileTime.from(modified));
        return path;
    }
    @Test void lowDiskRejectsReservationImmediatelyWithoutLosingExistingLogs() throws Exception {
        try (var initial = new DurableCallLogStore(dir, 5, Duration.ZERO)) { assertTrue(initial.append(Map.of("id", "existing"))); }
        System.setProperty("lingye.callLog.minFreeBytes", Long.toString(Long.MAX_VALUE));
        try (var pressured = new DurableCallLogStore(dir, 5, Duration.ZERO)) {
            assertTimeoutPreemptively(Duration.ofMillis(100), () -> assertNull(pressured.reserve(1)));
            assertEquals(true, pressured.status().get("storagePressure"));
            assertEquals("existing", pressured.snapshot().getFirst().get("id"));
        }
    }
    @Test void retentionIsDisabledByDefaultAndEnabledOnlyForOldUnreferencedArchives() throws Exception {
        Files.writeString(dir.resolve("open-calls.json"), "[]");
        Path old = archive(dir, Instant.now().minusSeconds(3600));
        Path young = archive(dir, Instant.now());
        try (var initial = new DurableCallLogStore(dir, 5, Duration.ZERO)) { assertTrue(Files.exists(old)); }
        System.setProperty("lingye.callLog.archiveMaxAgeSeconds", "120");
        System.setProperty("lingye.callLog.archiveGraceSeconds", "60");
        try (var maintenance = new DurableCallLogStore(dir, 5, Duration.ZERO)) {
            assertFalse(Files.exists(old)); assertTrue(Files.exists(young));
            assertTrue(Files.exists(dir.resolve("open-calls.jsonl")));
            assertEquals("[]", Files.readString(dir.resolve("open-calls.json")));
        }
    }
    @Test void archiveByteCapRaisesPressureWhenReaderSafetyPreventsDeletion() throws Exception {
        System.setProperty("lingye.callLog.archiveMaxBytes", "1");
        System.setProperty("lingye.callLog.archiveGraceSeconds", "0");
        try (var reader = new DurableCallLogStore(dir, 1, Duration.ZERO)) {
            assertTrue(reader.append(Map.of("id", "selected")));
            var page = reader.query(row -> true, 1, 0);
            for (int i = 0; i < 130; i++) reader.append(Map.of("id", "next-" + i));
            assertEquals("selected", page.items().iterator().next().get("id"));
            assertEquals(true, reader.status().get("storagePressure"));
            assertNull(reader.reserve(1));
        }
    }
    @Test void otherProcessFrozenPagePinsArchivesUntilThatProcessExits() throws Exception {
        Path signal = dir.resolve("ready"); Path release = dir.resolve("release"); Path data = dir.resolve("data");
        Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), ReaderProcess.class.getName(), data.toString(), signal.toString(), release.toString())
                .redirectErrorStream(true).redirectOutput(dir.resolve("child.log").toFile()).start();
        try {
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(15);
            while (!Files.exists(signal) && child.isAlive() && System.nanoTime() < deadline) Thread.sleep(10);
            assertTrue(Files.exists(signal), () -> { try { return Files.readString(dir.resolve("child.log")); } catch (Exception e) { return "missing child"; } });
            // Let the second process start outside the filesystem timestamp precision margin.
            Thread.sleep(2100);
            System.setProperty("lingye.callLog.archiveMaxBytes", "1");
            System.setProperty("lingye.callLog.archiveGraceSeconds", "0");
            try (var maintenance = new DurableCallLogStore(data, 1, Duration.ZERO)) {
                assertTrue(((Number) maintenance.status().get("protectedByReaders")).longValue() > 0);
                assertEquals("ARCHIVES_PROTECTED_BY_READERS", maintenance.status().get("storagePressureReason"));
                assertNull(maintenance.reserve(1));
            }
            Files.writeString(release, "release");
            assertTrue(child.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)); assertEquals(0, child.exitValue());
            try (var maintenance = new DurableCallLogStore(data, 1, Duration.ZERO)) {
                assertEquals(0L, maintenance.status().get("archiveFileBytes"));
                assertFalse((boolean) maintenance.status().get("storagePressure"));
            }
        } finally { child.destroyForcibly(); child.waitFor(5, java.util.concurrent.TimeUnit.SECONDS); }
    }
    public static class ReaderProcess {
        public static void main(String[] args) throws Exception {
            try (var store = new DurableCallLogStore(Path.of(args[0]), 1, Duration.ZERO)) {
                if (!store.append(Map.of("id", "frozen"))) throw new AssertionError("append");
                var page = store.query(row -> true, 1, 0);
                for (int i = 0; i < 130; i++) if (!store.append(Map.of("id", "row-" + i))) throw new AssertionError("append");
                Files.writeString(Path.of(args[1]), "ready");
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(20);
                while (!Files.exists(Path.of(args[2])) && System.nanoTime() < deadline) Thread.sleep(10);
                if (!"frozen".equals(page.items().iterator().next().get("id"))) throw new AssertionError("reader lost archive");
            }
        }
    }
    @Test void archiveSymlinkIsRetainedAndItsTargetIsNeverReadOrRemoved() throws Exception {
        Path outside = Files.writeString(dir.resolve("private.txt"), "private");
        Path archive = Files.createDirectories(dir.resolve("open-calls-archive")).resolve("0".repeat(64) + ".jsonl");
        Files.createSymbolicLink(archive, outside);
        System.setProperty("lingye.callLog.archiveMaxBytes", "1");
        System.setProperty("lingye.callLog.archiveGraceSeconds", "0");
        try (var maintenance = new DurableCallLogStore(dir, 5, Duration.ZERO)) {
            assertTrue(Files.isSymbolicLink(archive)); assertEquals("private", Files.readString(outside));
            assertEquals(true, maintenance.status().get("archiveRetentionBlocked"));
            assertNull(maintenance.reserve(1));
        }
    }
    @Test void negativeRetentionAndWatermarkValuesFailClosed() {
        for (String key : new String[]{"minFreeBytes", "archiveMaxAgeSeconds", "archiveMaxBytes", "archiveGraceSeconds"}) {
            System.setProperty("lingye.callLog." + key, "-1");
            try { assertThrows(IllegalArgumentException.class, () -> new DurableCallLogStore(dir, 5, Duration.ZERO)); }
            finally { System.clearProperty("lingye.callLog." + key); }
        }
    }
    @Test void journalFailureStillSamplesDiskAndStopsAtThePendingBudget() throws Exception {
        System.setProperty("lingye.callLog.minFreeBytes", "0");
        Files.createDirectory(dir.resolve("open-calls.jsonl"));
        try (var store = new DurableCallLogStore(dir, 1, Duration.ZERO)) {
            assertEquals("", store.status().get("storagePressureReason"));
            assertFalse(((String) store.status().get("storageSampledAt")).isBlank());
            assertTrue(((Number) store.status().get("usableSpaceBytes")).longValue() > 0);
            assertFalse(store.append(Map.of("id", "pending")));
            assertEquals(1, store.status().get("pendingCount"));
            assertNull(store.reserve(1));
            assertEquals(1, store.status().get("pendingCount"));
            assertEquals("", store.status().get("storagePressureReason"));
            assertEquals(1L, ((Number) store.status().get("reservationRejectedCount")).longValue());
        }
    }

    @Test void journalFailureKeepsTheLastArchiveStats() throws Exception {
        Path kept = archive(dir, Instant.now());
        long size = Files.size(kept);
        System.setProperty("lingye.callLog.minFreeBytes", "0");
        System.setProperty("lingye.callLog.archiveMaxBytes", Long.toString(size + 10_000));
        try (var store = new DurableCallLogStore(dir, 5, Duration.ZERO)) {
            assertEquals(size, ((Number) store.status().get("archiveFileBytes")).longValue());
            assertEquals("", store.status().get("storagePressureReason"));
            long protectedBytes = ((Number) store.status().get("protectedByReaders")).longValue();
            long removed = ((Number) store.status().get("removedArchiveCount")).longValue();
            boolean blocked = (boolean) store.status().get("archiveRetentionBlocked");
            replaceJournalWithDirectory(dir);
            assertFalse(store.append(Map.of("id", "kept")));
            var status = store.status();
            assertEquals(1, status.get("pendingCount"));
            assertEquals(size, ((Number) status.get("archiveFileBytes")).longValue());
            assertEquals(protectedBytes, ((Number) status.get("protectedByReaders")).longValue());
            assertEquals(removed, ((Number) status.get("removedArchiveCount")).longValue());
            assertEquals(blocked, status.get("archiveRetentionBlocked"));
            assertEquals("", status.get("storagePressureReason"));
            assertFalse(((String) status.get("storageSampledAt")).isBlank());
            try (var reservation = store.reserve(1)) { assertNotNull(reservation); }
        }
    }

    @Test void diskSampleFailureRejectsWhileTheJournalItselfIsHealthy() throws Exception {
        var offWorker = new AtomicBoolean();
        try (var store = new DurableCallLogStore(dir, 4, Duration.ZERO, Clock.systemUTC(), channel -> channel.force(true), () -> {
            if (!Thread.currentThread().getName().startsWith("lingye-call-log-")) offWorker.set(true);
            throw new IOException("file store unavailable");
        })) {
            assertEquals("STORAGE_UNKNOWN", store.status().get("storagePressureReason"));
            assertEquals("", store.status().get("storageSampledAt"));
            assertEquals(true, store.status().get("durable"));
            assertNull(store.reserve(1));
            assertFalse(offWorker.get());
        }
    }

    @Test void missingLogDirectoryKeepsTheDiskSampleUnknown() throws Exception {
        Path parent = dir.resolve("not-a-directory");
        Files.writeString(parent, "x");
        try (var store = new DurableCallLogStore(parent.resolve("logs"), 4, Duration.ZERO)) {
            assertEquals("STORAGE_UNKNOWN", store.status().get("storagePressureReason"));
            assertEquals("", store.status().get("storageSampledAt"));
            assertEquals(true, store.status().get("storagePressure"));
            assertNull(store.reserve(1));
        }
    }

    @Test void failedDiskSampleBecomesStaleWithoutAnotherRead() throws Exception {
        var clock = new MutableClock();
        var fail = new AtomicBoolean();
        var offWorker = new AtomicBoolean();
        try (var store = new DurableCallLogStore(dir, 4, Duration.ZERO, clock, channel -> channel.force(true), () -> {
            if (!Thread.currentThread().getName().startsWith("lingye-call-log-")) offWorker.set(true);
            if (fail.get()) throw new IOException("file store unavailable");
            return 1L << 40;
        })) {
            assertEquals("", store.status().get("storagePressureReason"));
            String sampledAt = (String) store.status().get("storageSampledAt");
            assertFalse(sampledAt.isBlank());
            fail.set(true);
            clock.millis += 6_000;
            assertEquals("STORAGE_SAMPLE_STALE", store.status().get("storagePressureReason"));
            assertEquals(sampledAt, store.status().get("storageSampledAt"));
            assertNull(store.reserve(1));
            assertFalse(offWorker.get());
        }
    }

    @Test void archiveByteCapRejectsUntilTheFirstArchiveScanSucceeds() throws Exception {
        Files.createDirectory(dir.resolve("open-calls.jsonl"));
        System.setProperty("lingye.callLog.archiveMaxBytes", "1");
        System.setProperty("lingye.callLog.minFreeBytes", "0");
        try (var store = new DurableCallLogStore(dir, 4, Duration.ZERO)) {
            assertFalse(((String) store.status().get("storageSampledAt")).isBlank());
            assertEquals(0L, ((Number) store.status().get("archiveFileBytes")).longValue());
            assertEquals(false, store.status().get("archiveRetentionBlocked"));
            assertEquals("ARCHIVE_READER_STATE_UNKNOWN", store.status().get("storagePressureReason"));
            assertNull(store.reserve(1));
        }
    }

    private static void replaceJournalWithDirectory(Path directory) throws Exception {
        Path journal = directory.resolve("open-calls.jsonl");
        IOException last = new IOException("journal was not replaced");
        for (int attempt = 0; attempt < 30; attempt++) {
            try {
                Files.deleteIfExists(journal);
                Files.createDirectory(journal);
                return;
            } catch (IOException failure) {
                last = failure;
                Thread.sleep(10);
            }
        }
        throw last;
    }

    static final class MutableClock extends Clock {
        volatile long millis = 1_700_000_000_000L;
        public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(java.time.ZoneId zone) { return this; }
        public Instant instant() { return Instant.ofEpochMilli(millis); }
        public long millis() { return millis; }
    }

    @Test void invalidReaderRegistryBlocksDeletion() throws Exception {
        Path old = archive(dir, Instant.now().minusSeconds(3600));
        Files.createDirectories(dir.resolve("open-calls-readers"));
        Files.writeString(dir.resolve("open-calls-readers/unknown.reader"), "broken");
        System.setProperty("lingye.callLog.archiveMaxBytes", "1");
        System.setProperty("lingye.callLog.archiveGraceSeconds", "0");
        try (var maintenance = new DurableCallLogStore(dir, 5, Duration.ZERO)) {
            assertTrue(Files.exists(old));
            assertEquals(true, maintenance.status().get("archiveRetentionBlocked"));
            assertNull(maintenance.reserve(1));
        }
    }
}
