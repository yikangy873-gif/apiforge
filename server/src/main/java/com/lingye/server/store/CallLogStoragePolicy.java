package com.lingye.server.store;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.DateTimeException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.UUID;
import tools.jackson.databind.ObjectMapper;

/** Worker-only retention. Archive scans and deletion run under the stable journal writer lock.
 * Usable-space sampling does not take that lock and must not gate a journal sync.
 * A process-lifetime reader epoch deliberately protects frozen pages even after store.close().
 * It is conservative: archives from a live reader's epoch are reclaimed only after that process exits.
 */
final class CallLogStoragePolicy {
    final long maxAgeSeconds = setting("archiveMaxAgeSeconds", "LINGYE_CALL_LOG_ARCHIVE_MAX_AGE_SECONDS", 0);
    final long maxBytes = setting("archiveMaxBytes", "LINGYE_CALL_LOG_ARCHIVE_MAX_BYTES", 0);
    final long graceSeconds = setting("archiveGraceSeconds", "LINGYE_CALL_LOG_ARCHIVE_GRACE_SECONDS", 86_400);
    final long minFreeBytes = setting("minFreeBytes", "LINGYE_CALL_LOG_MIN_FREE_BYTES", 256L * 1024 * 1024);
    private final Path directory;
    private final Clock clock;
    private final String readerId = UUID.randomUUID().toString();
    private boolean registered;
    private Instant readerEpoch;
    private Sample previous;
    private String sampledGeneration;
    private static final int MAX_DELETIONS_PER_PASS = 256;
    private final ObjectMapper json = new ObjectMapper();

    CallLogStoragePolicy(Path directory, Clock clock) { this.directory = directory; this.clock = clock; }
    boolean enabled() { return maxAgeSeconds > 0 || maxBytes > 0; }
    void registerReader() throws IOException {
        Path readers = directory.resolve("open-calls-readers");
        if (Files.isSymbolicLink(readers)) throw new IOException("Unsafe reader registry");
        Files.createDirectories(readers);
        if (registered) return;
        ProcessHandle process = ProcessHandle.current();
        Instant started = process.info().startInstant().orElseThrow(() -> new IOException("Reader identity unavailable"));
        readerEpoch = clock.instant();
        byte[] bytes = (process.pid() + "\n" + started + "\n" + readerEpoch + "\n").getBytes(StandardCharsets.US_ASCII);
        try (var channel = FileChannel.open(readers.resolve(readerId + ".reader"), StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes); while (buffer.hasRemaining()) channel.write(buffer);
            channel.force(true);
        }
        // A partial/uncertain marker blocks maintenance, never authorizes deletion.
        registered = true;
    }

    Instant archivalTime() { return clock.instant().isBefore(readerEpoch) ? readerEpoch : clock.instant(); }

    /** Filesystem free space for the log directory. Does not scan or delete archives. */
    long usableSpace() throws IOException {
        return Files.getFileStore(directory).getUsableSpace();
    }

    Sample sample(Path journal, String generation, boolean archiveChanged) throws IOException {
        Instant now = clock.instant();
        if (!archiveChanged && generation.equals(sampledGeneration) && previous != null && now.isBefore(previous.at.plusSeconds(60))) {
            return new Sample(Files.size(journal), previous.archived, previous.blocked,
                    previous.protectedByReaders, previous.removed, now);
        }
        long bytes = 0; long protectedBytes = 0; long removed = previous == null ? 0 : previous.removed;
        boolean blocked = false;
        var candidates = new ArrayList<Archive>();
        Path archives = directory.resolve("open-calls-archive");
        if (Files.isSymbolicLink(archives)) throw new IOException("Unsafe archive directory");
        Instant oldest = now;
        if (enabled()) {
            try { oldest = oldestReader(now); } catch (IOException | RuntimeException invalid) { blocked = true; }
        }
        if (Files.isDirectory(archives, LinkOption.NOFOLLOW_LINKS)) {
            try (var paths = Files.newDirectoryStream(archives, "*.jsonl")) {
                for (Path archive : paths) {
                    BasicFileAttributes attributes = Files.readAttributes(archive, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    bytes = Math.addExact(bytes, attributes.size());
                    if (!enabled()) continue;
                    if (!attributes.isRegularFile()) { blocked = true; continue; }
                    Instant modified = attributes.lastModifiedTime().toInstant();
                    // Two-second margin covers coarse timestamp granularity without asserting an exact birth time.
                    if (!modified.isBefore(cutoff(oldest, 2))) { protectedBytes += attributes.size(); continue; }
                    if (blocked || !modified.isBefore(cutoff(now, graceSeconds))) continue;
                    String archivedGeneration;
                    try { archivedGeneration = generation(archive); }
                    catch (IOException | RuntimeException invalid) { blocked = true; continue; }
                    if (archivedGeneration.equals(generation)) { protectedBytes += attributes.size(); continue; }
                    String expected = archiveName(archivedGeneration);
                    if (!archive.getFileName().toString().equals(expected)) { blocked = true; continue; }
                    candidates.add(new Archive(archive, attributes.size(), modified));
                    if (candidates.size() > MAX_DELETIONS_PER_PASS) {
                        candidates.sort(Comparator.comparing(Archive::modified));
                        candidates.removeLast();
                    }
                }
            }
            if (!blocked) {
                candidates.sort(Comparator.comparing(Archive::modified));
                for (Archive archive : candidates) {
                    boolean expired = maxAgeSeconds > 0 && archive.modified.isBefore(cutoff(now, maxAgeSeconds));
                    if (expired || (maxBytes > 0 && bytes > maxBytes)) {
                        Files.delete(archive.path); bytes -= archive.bytes; removed++;
                    }
                }
            }
        }
        sampledGeneration = generation;
        previous = new Sample(Files.size(journal), bytes, blocked, protectedBytes, removed, now);
        return previous;
    }

    private Instant oldestReader(Instant now) throws IOException {
        Instant oldest = now;
        try (var paths = Files.newDirectoryStream(directory.resolve("open-calls-readers"))) {
            for (Path path : paths) {
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 4096)
                    throw new IOException("Untrusted reader marker");
                var lines = Files.readAllLines(path, StandardCharsets.US_ASCII);
                if (lines.size() != 3) throw new IOException("Incomplete reader marker");
                long pid = Long.parseLong(lines.get(0));
                Instant expectedStart = Instant.parse(lines.get(1));
                Instant opened = Instant.parse(lines.get(2));
                var process = ProcessHandle.of(pid);
                if (process.isEmpty() || !process.get().isAlive()) { Files.delete(path); continue; }
                var actualStart = process.get().info().startInstant();
                if (actualStart.isEmpty()) throw new IOException("Reader identity unavailable");
                if (!actualStart.get().equals(expectedStart)) { Files.delete(path); continue; }
                if (opened.isBefore(oldest)) oldest = opened;
            }
        }
        return oldest;
    }

    private String generation(Path path) throws IOException {
        try (var stream = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            var buffer = new java.io.ByteArrayOutputStream();
            int value;
            while ((value = stream.read()) != -1 && value != '\n' && buffer.size() < 4096) buffer.write(value);
            if (value != '\n') throw new IOException("Invalid archive header");
            var header = json.readTree(buffer.toByteArray());
            if (!"lingye-call-log".equals(header.path("format").asString()) || header.path("version").asInt() != 1
                    || !header.path("generation").isString()) throw new IOException("Invalid archive generation");
            return header.path("generation").asString();
        }
    }
    private static String archiveName(String generation) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(generation.getBytes(StandardCharsets.UTF_8))) + ".jsonl";
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private static Instant cutoff(Instant now, long seconds) {
        try { return now.minusSeconds(seconds); } catch (DateTimeException | ArithmeticException overflow) { return Instant.MIN; }
    }
    private static long setting(String property, String environment, long fallback) {
        String raw = System.getProperty("lingye.callLog." + property, System.getenv(environment));
        if (raw == null || raw.isBlank()) return fallback;
        try { long value = Long.parseLong(raw.trim()); if (value >= 0) return value; } catch (NumberFormatException ignored) {}
        throw new IllegalArgumentException("Invalid call-log storage " + property);
    }
    record Sample(long active, long archived, boolean blocked, long protectedByReaders, long removed, Instant at) {}
    private record Archive(Path path, long bytes, Instant modified) {}
}
