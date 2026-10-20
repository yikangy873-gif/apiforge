package com.lingye.server.files;

import com.lingye.server.RuleException;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class FileStorageCapacityTest {
    @TempDir Path dir;
    static final String AUTH = "Bearer token";
    FileResourceProperties properties(long bytes, long count, long free) {
        return FileResourceProperties.from(Map.of("LINGYE_FILE_STORAGE_DIR", dir.toString(),
                "LINGYE_FILE_ACCESS_TOKEN", "token", "LINGYE_FILE_MAX_BYTES", "8",
                "LINGYE_FILE_TOTAL_BYTES", Long.toString(bytes), "LINGYE_FILE_MAX_COUNT", Long.toString(count),
                "LINGYE_FILE_MIN_FREE_BYTES", Long.toString(free), "LINGYE_FILE_ORPHAN_GRACE_SECONDS", "60"));
    }
    static FileResource upload(FileResourceService service, int bytes) {
        return service.store(AUTH, "x", null, bytes, new ByteArrayInputStream(new byte[bytes]));
    }
    @Test void totalQuotaReservesMaximumEvenForSmallerDeclaredBodyAndSurvivesRestart() {
        var service = new FileResourceService(properties(10, 5, 0));
        var file = upload(service, 3);
        var reopened = new FileResourceService(properties(10, 5, 0));
        assertEquals("FILE_STORAGE_QUOTA_EXCEEDED", assertThrows(RuleException.class, () -> upload(reopened, 1)).code);
        assertEquals(file, reopened.metadata(AUTH, file.id()));
    }
    @Test void loweredQuotaPreservesDownloadsAndExplicitDeleteReleasesCapacity() {
        var initial = new FileResourceService(properties(100, 10, 0));
        var file = upload(initial, 8);
        var lowered = new FileResourceService(properties(0, 0, 0));
        assertEquals(file, lowered.metadata(AUTH, file.id()));
        assertEquals(true, lowered.storageStatus(AUTH).get("quotaExceeded"));
        assertEquals(401, assertThrows(RuleException.class, () -> lowered.delete("Bearer wrong", file.id())).status);
        assertEquals(file, lowered.metadata(AUTH, file.id()));
        lowered.delete(AUTH, file.id());
        assertEquals(0L, lowered.storageStatus(AUTH).get("usedBytes"));
        assertEquals(1, upload(initial, 1).size());
    }
    @Test void unsafeRootAndStableLockSymlinksFailClosed() throws Exception {
        Path external = Files.createDirectories(dir.resolve("external"));
        Path link = Files.createSymbolicLink(dir.resolve("linked"), external);
        assertThrows(RuleException.class, () -> new FileResourceService(new FileResourceProperties(link, 8, "token")));
        Files.createSymbolicLink(dir.resolve(".storage.lock"), external.resolve("private"));
        assertThrows(RuleException.class, () -> upload(new FileResourceService(properties(100, 10, 0)), 1));
        assertFalse(Files.exists(external.resolve("private")));
    }
    @Test void countQuotaAndDiskWatermarkFailBeforeReadingStream() {
        var service = new FileResourceService(properties(100, 0, 0));
        var error = assertThrows(RuleException.class, () -> service.store(AUTH, "x", null, 1,
                new java.io.InputStream() { public int read() { fail("quota must reject before reading"); return -1; } }));
        assertEquals("FILE_STORAGE_QUOTA_EXCEEDED", error.code);
        var pressure = new FileResourceService(properties(100, 10, Long.MAX_VALUE));
        assertEquals("FILE_STORAGE_DISK_PRESSURE", assertThrows(RuleException.class, () -> upload(pressure, 1)).code);
    }
    @Test void concurrentStoresCannotOverbookOrCleanLiveUpload() throws Exception {
        var first = new FileResourceService(properties(8, 1, 0));
        var second = new FileResourceService(properties(8, 1, 0));
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var future = pool.submit(() -> first.store(AUTH, "slow", null, 1, new ByteArrayInputStream(new byte[]{1}) {
                @Override public synchronized int read(byte[] b, int off, int len) {
                    entered.countDown(); try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) { throw new RuntimeException(e); }
                    return super.read(b, off, len);
                }
            }));
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                assertThrows(RuleException.class, () -> upload(second, 1));
            } finally { release.countDown(); }
            assertEquals(1, future.get(3, TimeUnit.SECONDS).size());
        }
    }
    @Test void oldMultipartCrashResiduesAreCleanedWithoutFollowingSymlinks() throws Exception {
        var service = new FileResourceService(properties(100, 10, 0));
        Path temp = Files.createDirectories(dir.resolve(".multipart"));
        Path old = Files.writeString(temp.resolve("upload_00000000_00000000.tmp"), "old");
        Path young = Files.writeString(temp.resolve("upload_00000000_00000001.tmp"), "young");
        Path outside = Files.writeString(dir.resolve("outside.txt"), "preserve");
        Path link = Files.createSymbolicLink(temp.resolve("upload_00000000_00000002.tmp"), outside);
        Files.setLastModifiedTime(old, FileTime.from(Instant.now().minusSeconds(120)));
        upload(service, 1);
        assertFalse(Files.exists(old)); assertTrue(Files.exists(young)); assertTrue(Files.isSymbolicLink(link));
        assertEquals("preserve", Files.readString(outside));
    }
    @Test void aSecondJvmCannotOverbookAnUploadReservation() throws Exception {
        Path signal = dir.resolve(".child-ready");
        Path release = dir.resolve(".child-release");
        Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), UploadProcess.class.getName(), dir.toString(), signal.toString(), release.toString())
                .redirectErrorStream(true).redirectOutput(dir.resolve(".child.log").toFile()).start();
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!Files.exists(signal) && child.isAlive() && System.nanoTime() < deadline) Thread.sleep(10);
            assertTrue(Files.exists(signal));
            assertThrows(RuleException.class, () -> upload(new FileResourceService(properties(8, 1, 0)), 1));
            Files.writeString(release, "release");
            assertTrue(child.waitFor(10, TimeUnit.SECONDS)); assertEquals(0, child.exitValue());
            assertEquals("FILE_STORAGE_QUOTA_EXCEEDED", assertThrows(RuleException.class,
                    () -> upload(new FileResourceService(properties(8, 1, 0)), 1)).code);
        } finally { child.destroyForcibly(); child.waitFor(5, TimeUnit.SECONDS); Files.deleteIfExists(signal); Files.deleteIfExists(release); }
    }
    public static class UploadProcess {
        public static void main(String[] args) throws Exception {
            var props = FileResourceProperties.from(Map.of("LINGYE_FILE_STORAGE_DIR", args[0], "LINGYE_FILE_ACCESS_TOKEN", "token",
                    "LINGYE_FILE_MAX_BYTES", "8", "LINGYE_FILE_TOTAL_BYTES", "8", "LINGYE_FILE_MAX_COUNT", "1", "LINGYE_FILE_MIN_FREE_BYTES", "0"));
            var service = new FileResourceService(props);
            try (var lease = service.reserveUpload(AUTH)) {
                Files.writeString(Path.of(args[1]), "ready");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                while (!Files.exists(Path.of(args[2])) && System.nanoTime() < deadline) Thread.sleep(10);
                upload(service, 1);
            }
        }
    }
    @Test void invalidNegativeAndOverflowingConfigurationFailsClosed() {
        assertThrows(IllegalArgumentException.class, () -> properties(-1, 10, 0));
        assertThrows(IllegalArgumentException.class, () -> properties(1, -1, 0));
        assertThrows(IllegalArgumentException.class, () -> properties(1, 1, -1));
    }
    @Test void oldOrphanIsReclaimedButReferencedAndYoungFilesRemain() throws Exception {
        var valid = upload(new FileResourceService(properties(100, 10, 0)), 1);
        Path orphan = dir.resolve(UUID.randomUUID() + ".bin");
        Path young = dir.resolve(UUID.randomUUID() + ".bin");
        Path partial = dir.resolve(UUID.randomUUID() + ".123.part");
        Files.write(orphan, new byte[100]); Files.write(young, new byte[1]); Files.write(partial, new byte[100]);
        Files.setLastModifiedTime(orphan, FileTime.from(Instant.now().minusSeconds(120)));
        Files.setLastModifiedTime(partial, FileTime.from(Instant.now().minusSeconds(120)));
        var reopened = new FileResourceService(properties(20, 10, 0));
        upload(reopened, 1);
        assertFalse(Files.exists(orphan)); assertFalse(Files.exists(partial)); assertTrue(Files.exists(young));
        assertEquals(valid, reopened.metadata(AUTH, valid.id()));
    }
}
