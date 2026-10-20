package com.lingye.server.files;

import com.lingye.server.RuleException;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;

/** Single bounded writer lease spanning multipart parsing, content and metadata publication.
 * The stable lock is never unlinked. A process crash releases it; restart inventories actual files.
 */
final class FileStorageGuard {
    private static final ReentrantLock[] LOCKS = new ReentrantLock[64];
    static { for (int i = 0; i < LOCKS.length; i++) LOCKS[i] = new ReentrantLock(); }
    private static final String UUID = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    private final Path root;
    private final FileResourceProperties settings;
    private final ThreadLocal<Boolean> uploading = new ThreadLocal<>();
    FileStorageGuard(Path root, FileResourceProperties settings) { this.root = root; this.settings = settings; }

    Lease upload() {
        if (Boolean.TRUE.equals(uploading.get())) return new Lease(null, null, null, false);
        Lease lease = lock();
        try {
            Inventory inventory = inventory(true);
            if (inventory.files >= settings.getMaxCount() || settings.getMaxBytes() > settings.getTotalBytes() - inventory.bytes)
                throw error("FILE_STORAGE_QUOTA_EXCEEDED", "文件存储容量已满");
            long worstCase = settings.getMaxBytes() * 2 + 2 * 1024 * 1024;
            if (inventory.free < settings.getMinFreeBytes() || worstCase > inventory.free - settings.getMinFreeBytes())
                throw error("FILE_STORAGE_DISK_PRESSURE", "文件存储可用空间不足");
            uploading.set(true);
            lease.upload = true;
            return lease;
        } catch (RuntimeException failure) { lease.close(); throw failure; }
    }

    Map<String, Object> status() {
        try (Lease ignored = lock()) {
            Inventory value = inventory(false);
            long worstCase = settings.getMaxBytes() * 2 + 2 * 1024 * 1024;
            boolean quota = value.files >= settings.getMaxCount() || settings.getMaxBytes() > settings.getTotalBytes() - value.bytes;
            boolean disk = value.free < settings.getMinFreeBytes() || worstCase > value.free - settings.getMinFreeBytes();
            return Map.of("usedBytes", value.bytes, "fileCount", value.files, "totalBytes", settings.getTotalBytes(),
                    "maxCount", settings.getMaxCount(), "minFreeBytes", settings.getMinFreeBytes(), "usableSpaceBytes", value.free,
                    "quotaExceeded", quota, "diskPressure", disk, "uploadAvailable", !quota && !disk,
                    "orphanGraceSeconds", settings.getOrphanGraceSeconds());
        }
    }

    Lease lock() {
        ReentrantLock local = null; FileChannel channel = null; FileLock lock = null;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100);
        try {
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Unsafe storage directory");
            local = LOCKS[Math.floorMod(root.toRealPath().hashCode(), LOCKS.length)];
            if (!local.tryLock(100, TimeUnit.MILLISECONDS)) throw error("FILE_STORAGE_BUSY", "文件存储繁忙，请稍后重试");
            Path path = root.resolve(".storage.lock");
            channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            while (lock == null) {
                try { lock = channel.tryLock(); } catch (OverlappingFileLockException busy) { /* Other classloader. */ }
                if (lock != null) break;
                if (System.nanoTime() >= deadline) throw error("FILE_STORAGE_BUSY", "文件存储繁忙，请稍后重试");
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
            }
            return new Lease(local, channel, lock, false);
        } catch (IOException | InterruptedException failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            close(lock); close(channel); if (local != null && local.isHeldByCurrentThread()) local.unlock();
            throw error("FILE_STORAGE_UNAVAILABLE", "无法确认文件存储容量");
        } catch (RuntimeException failure) {
            close(lock); close(channel); if (local != null && local.isHeldByCurrentThread()) local.unlock(); throw failure;
        }
    }

    private Inventory inventory(boolean clean) {
        long bytes = 0;
        long count = 0;
        try (var entries = Files.newDirectoryStream(root)) {
            Instant cutoff;
            try { cutoff = settings.getOrphanGraceSeconds() == 0 ? Instant.MIN : Instant.now().minusSeconds(settings.getOrphanGraceSeconds()); }
            catch (java.time.DateTimeException | ArithmeticException overflow) { cutoff = Instant.MIN; }
            if (clean) cleanMultipart(cutoff);
            for (Path path : entries) {
                String name = path.getFileName().toString();
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue;
                boolean binary = name.matches(UUID + "\\.bin");
                boolean metadata = name.matches(UUID + "\\.json");
                boolean temporary = name.matches(UUID + "\\..+\\.part");
                if (!binary && !metadata && !temporary) continue;
                String id = name.substring(0, 36);
                boolean old = Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toInstant().isBefore(cutoff);
                // A pair is retained even when metadata is corrupt: corruption is not deletion consent.
                boolean unreferenced = !Files.exists(root.resolve(id + (binary ? ".json" : ".bin")), LinkOption.NOFOLLOW_LINKS);
                if (clean && old && (temporary || unreferenced)) { Files.delete(path); continue; }
                if (binary || temporary || !Files.isRegularFile(root.resolve(id + ".bin"), LinkOption.NOFOLLOW_LINKS))
                    count = Math.addExact(count, 1);
                if (!metadata) bytes = Math.addExact(bytes, Files.size(path));
            }
            long free = Files.getFileStore(root).getUsableSpace();
            return new Inventory(bytes, count, free);
        } catch (IOException | RuntimeException failure) {
            throw error("FILE_STORAGE_UNAVAILABLE", "无法确认文件存储容量");
        }
    }

    private void cleanMultipart(Instant cutoff) throws IOException {
        Path directory = root.resolve(".multipart");
        if (Files.isSymbolicLink(directory)) throw new IOException("Unsafe multipart directory");
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return;
        try (var files = Files.newDirectoryStream(directory)) {
            for (Path path : files) {
                String name = path.getFileName().toString();
                if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && name.matches("upload_[a-zA-Z0-9_-]+\\.tmp")
                        && Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toInstant().isBefore(cutoff)) {
                    Files.delete(path);
                } else if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) && name.matches("lingye-file-upload-[0-9]+")
                        && Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toInstant().isBefore(cutoff)) {
                    try (var children = Files.newDirectoryStream(path)) {
                        for (Path child : children) {
                            if (Files.isRegularFile(child, LinkOption.NOFOLLOW_LINKS)
                                    && child.getFileName().toString().matches("upload_[a-zA-Z0-9_-]+\\.tmp")
                                    && Files.getLastModifiedTime(child, LinkOption.NOFOLLOW_LINKS).toInstant().isBefore(cutoff))
                                Files.delete(child);
                        }
                    }
                    try { Files.delete(path); } catch (java.nio.file.DirectoryNotEmptyException preserved) { /* Unknown content is retained. */ }
                }
            }
        }
    }

    private record Inventory(long bytes, long files, long free) {}
    final class Lease implements AutoCloseable {
        private final ReentrantLock local; private final FileChannel channel; private final FileLock lock;
        private boolean upload; private boolean closed;
        Lease(ReentrantLock local, FileChannel channel, FileLock lock, boolean upload) {
            this.local = local; this.channel = channel; this.lock = lock; this.upload = upload;
        }
        public void close() {
            if (closed) return; closed = true;
            if (upload) uploading.remove();
            FileStorageGuard.close(lock); FileStorageGuard.close(channel);
            if (local != null) local.unlock();
        }
    }
    private static void close(AutoCloseable item) { if (item != null) try { item.close(); } catch (Exception ignored) {} }
    private static RuleException error(String code, String message) { return new RuleException(503, message, null, null, null, null, code); }
}
