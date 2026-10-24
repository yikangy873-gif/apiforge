package com.lingye.server.idempotency;

import com.lingye.server.RuleException;
import tools.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/** A single-host store. Each rewrite streams bounded lines; response bodies never accumulate in heap. */
public final class FileInvocationIdempotencyStore implements InvocationIdempotencyStore {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Path directory, snapshot, marker, lockPath;
    private final IdempotencyLimits limits;
    private record Header(int version, int maxRecords, long maxStoredBytes, int maxResponseBytes, int count, long reservedBytes) {}
    private record Scan(Header header, Entry found) {}
    @FunctionalInterface private interface Operation<T> { T run() throws Exception; }
    @FunctionalInterface private interface Visitor { void accept(Entry entry) throws Exception; }

    public FileInvocationIdempotencyStore(Path directory, IdempotencyLimits limits) {
        this.directory = directory.toAbsolutePath().normalize(); this.limits = limits;
        snapshot = this.directory.resolve("records.jsonl"); marker = this.directory.resolve("initialized"); lockPath = this.directory.resolve("records.lock");
        try {
            Files.createDirectories(this.directory);
            if (!Files.isDirectory(this.directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("not a directory");
            privatePermissions(this.directory, true);
            // Persist newly created directory entries as well as the later snapshot rename.
            for (Path parent = this.directory.getParent(); parent != null; parent = parent.getParent())
                try (var channel = FileChannel.open(parent, StandardOpenOption.READ)) { channel.force(true); }
        } catch (Exception error) { throw InvocationIdempotency.unavailable(); }
        locked(() -> {
            if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) {
                try (var entries = Files.list(this.directory)) {
                    if (entries.anyMatch(path -> !path.equals(lockPath))) throw new IOException("uninitialized existing data");
                }
                // The durable marker precedes the first snapshot: incomplete initialization fails closed.
                try (var file = FileChannel.open(marker, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                    file.write(StandardCharsets.UTF_8.encode("1\n")); file.force(true);
                }
                privatePermissions(marker, false); forceDirectory();
                rewrite(null, null, new Header(1, limits.maxRecords(), limits.maxStoredBytes(), limits.maxResponseBytes(), 0, 0));
            }
            scan(null, null, null);
            return null;
        });
    }

    @Override public Claim claim(String scope, String key, String fingerprint) {
        return locked(() -> {
            Scan current = scan(scope, key, null);
            if (current.found() != null) return new Claim(false, current.found());
            Header header = current.header(); long reservation = limits.reservationBytes();
            if (header.count() >= limits.maxRecords() || reservation > limits.maxStoredBytes() - header.reservedBytes()) throw InvocationIdempotency.capacity();
            var entry = new Entry(scope, key, fingerprint, UUID.randomUUID().toString(), "unknown", System.currentTimeMillis(), null, null, null, reservation);
            rewrite(current, entry, new Header(1, header.maxRecords(), header.maxStoredBytes(), header.maxResponseBytes(), header.count() + 1, header.reservedBytes() + reservation));
            return new Claim(true, entry);
        });
    }

    @Override public Entry lookup(String scope, String key) { return locked(() -> scan(scope, key, null).found()); }

    @Override public void complete(String scope, String key, String owner, int status, String cipher) {
        locked(() -> {
            Scan current = scan(scope, key, null); Entry before = current.found();
            if (before == null || !before.owner().equals(owner) || !"unknown".equals(before.state())) throw new IOException("claim missing");
            long storedBytes = IdempotencyLimits.RECORD_OVERHEAD + cipher.length();
            if (storedBytes > before.reservedBytes() || status < 100 || status > 599) throw new IOException("response reservation exceeded");
            var after = new Entry(scope, key, before.fingerprintHash(), owner, "completed", before.createdAt(), System.currentTimeMillis(), status, cipher, storedBytes);
            Header h = current.header();
            rewrite(current, after, new Header(1, h.maxRecords(), h.maxStoredBytes(), h.maxResponseBytes(), h.count(), h.reservedBytes() - before.reservedBytes() + storedBytes));
            return null;
        });
    }

    @Override public void release(String scope, String key, String owner) {
        locked(() -> {
            Scan current = scan(scope, key, null); Entry before = current.found();
            if (before == null || !before.owner().equals(owner) || !"unknown".equals(before.state())) throw new IOException("claim missing");
            Header h = current.header();
            if (h.count() < 1 || h.reservedBytes() < before.reservedBytes()) throw new IOException("budget underflow");
            rewrite(current, before, new Header(1, h.maxRecords(), h.maxStoredBytes(), h.maxResponseBytes(), h.count() - 1, h.reservedBytes() - before.reservedBytes()), true);
            return null;
        });
    }

    @Override public int purgeCompleted(long completedBefore, int limit) {
        if (limit < 1) throw new IllegalArgumentException("limit must be positive");
        return locked(() -> {
            // Both passes read the same locked snapshot in the same order, so "the first n expired" is the same set.
            long[] selected = new long[2];
            Scan current = scan(null, null, entry -> {
                if (selected[0] < limit && expired(entry, completedBefore)) { selected[0]++; selected[1] += entry.reservedBytes(); }
            });
            int removed = (int) selected[0];
            if (removed == 0) return 0;
            Header h = current.header();
            if (h.count() < removed || h.reservedBytes() < selected[1]) throw new IOException("budget underflow");
            int[] skipped = {0};
            rewrite(current, null, new Header(1, h.maxRecords(), h.maxStoredBytes(), h.maxResponseBytes(), h.count() - removed, h.reservedBytes() - selected[1]),
                    false, entry -> skipped[0] < removed && expired(entry, completedBefore) && ++skipped[0] > 0);
            return removed;
        });
    }

    @Override public Usage usage() {
        return locked(() -> {
            int[] unknown = {0}; Long[] oldest = {null, null};
            Scan current = scan(null, null, entry -> {
                if ("unknown".equals(entry.state())) {
                    unknown[0]++;
                    if (oldest[0] == null || entry.createdAt() < oldest[0]) oldest[0] = entry.createdAt();
                } else if (oldest[1] == null || entry.completedAt() < oldest[1]) oldest[1] = entry.completedAt();
            });
            return new Usage(current.header().count(), current.header().reservedBytes(), unknown[0], oldest[0], oldest[1]);
        });
    }

    /** True once a store was initialized in {@code directory}; never creates anything. */
    public static boolean initialized(Path directory) {
        return Files.isRegularFile(directory.toAbsolutePath().normalize().resolve("initialized"), LinkOption.NOFOLLOW_LINKS);
    }

    private static boolean expired(Entry entry, long completedBefore) {
        return "completed".equals(entry.state()) && entry.completedAt() < completedBefore;
    }

    private Scan scan(String scope, String key, Visitor visitor) throws Exception {
        if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) || !Files.isRegularFile(snapshot, LinkOption.NOFOLLOW_LINKS)
                || Files.size(snapshot) > limits.maxStoredBytes() + 4096) throw new IOException("snapshot missing or oversized");
        try (BufferedReader reader = Files.newBufferedReader(snapshot, StandardCharsets.UTF_8)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            String line = line(reader); update(digest, line);
            Header header = JSON.readValue(line, Header.class);
            if (header.version() != 1 || header.maxRecords() != limits.maxRecords() || header.maxStoredBytes() != limits.maxStoredBytes()
                    || header.maxResponseBytes() != limits.maxResponseBytes() || header.count() < 0 || header.count() > limits.maxRecords()
                    || header.reservedBytes() < 0 || header.reservedBytes() > limits.maxStoredBytes()) throw new IOException("snapshot header invalid");
            Entry found = null; long reserved = 0; var identities = new HashSet<String>();
            for (int index = 0; index < header.count(); index++) {
                line = line(reader); update(digest, line); Entry entry = JSON.readValue(line, Entry.class); validate(entry);
                if (!identities.add(entry.scopeHash() + entry.keyHash())) throw new IOException("duplicate key");
                reserved = Math.addExact(reserved, entry.reservedBytes());
                if (entry.scopeHash().equals(scope) && entry.keyHash().equals(key)) found = entry;
                if (visitor != null) visitor.accept(entry);
            }
            if (reserved != header.reservedBytes() || !line(reader).equals("sha256:" + HexFormat.of().formatHex(digest.digest())) || reader.read() != -1)
                throw new IOException("incomplete or corrupt snapshot");
            return new Scan(header, found);
        }
    }

    private void validate(Entry e) throws IOException {
        if (e == null || !hash(e.scopeHash()) || !hash(e.keyHash()) || !hash(e.fingerprintHash()) || e.owner() == null
                || !e.owner().matches("[0-9a-f-]{36}") || e.createdAt() <= 0) throw new IOException("record identity invalid");
        if ("unknown".equals(e.state())) {
            if (e.completedAt() != null || e.status() != null || e.responseCipher() != null || e.reservedBytes() != limits.reservationBytes()) throw new IOException("claim invalid");
        } else if ("completed".equals(e.state())) {
            if (e.completedAt() == null || e.status() == null || e.status() < 100 || e.status() > 599 || e.responseCipher() == null
                    || e.responseCipher().length() > IdempotencyLimits.cipherBytes(limits.maxResponseBytes())
                    || e.reservedBytes() != IdempotencyLimits.RECORD_OVERHEAD + e.responseCipher().length()) throw new IOException("result invalid");
        } else throw new IOException("record state invalid");
    }

    private static boolean hash(String value) { return value != null && value.matches("[0-9a-f]{64}"); }

    private void rewrite(Scan previous, Entry replacement, Header header) throws Exception {
        rewrite(previous, replacement, header, false);
    }

    private void rewrite(Scan previous, Entry replacement, Header header, boolean remove) throws Exception {
        rewrite(previous, replacement, header, remove, entry -> false);
    }

    /** {@code drop} removes further existing entries; the written entries must add up to the new header. */
    private void rewrite(Scan previous, Entry replacement, Header header, boolean remove, Predicate<Entry> drop) throws Exception {
        if (replacement != null && !remove) validate(replacement);
        Path temporary = directory.resolve("records.next");
        if (Files.isSymbolicLink(temporary)) throw new IOException("invalid temporary file");
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long[] written = new long[2];
            try (BufferedWriter writer = Files.newBufferedWriter(temporary, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
                privatePermissions(temporary, false);
                writeLine(writer, digest, JSON.writeValueAsString(header));
                if (previous != null) scan(null, null, entry -> {
                    boolean match = replacement != null && entry.scopeHash().equals(replacement.scopeHash()) && entry.keyHash().equals(replacement.keyHash());
                    if (remove && match || drop.test(entry)) return;
                    Entry selected = !remove && match ? replacement : entry;
                    writeLine(writer, digest, JSON.writeValueAsString(selected));
                    written[0]++; written[1] += selected.reservedBytes();
                });
                if (!remove && replacement != null && (previous == null || previous.found() == null)) {
                    writeLine(writer, digest, JSON.writeValueAsString(replacement));
                    written[0]++; written[1] += replacement.reservedBytes();
                }
                writer.write("sha256:" + HexFormat.of().formatHex(digest.digest())); writer.write('\n');
            }
            // Never replace a valid snapshot with one whose header disagrees with its records: that would fail closed later.
            if (written[0] != header.count() || written[1] != header.reservedBytes()) throw new IOException("snapshot totals mismatch");
            if (Files.size(temporary) > limits.maxStoredBytes() + 4096) throw new IOException("snapshot exceeds disk budget");
            try (FileChannel file = FileChannel.open(temporary, StandardOpenOption.WRITE)) { file.force(true); }
            Files.move(temporary, snapshot, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            forceDirectory();
        } finally { Files.deleteIfExists(temporary); }
    }

    private static void writeLine(BufferedWriter writer, MessageDigest digest, String value) throws IOException {
        writer.write(value); writer.write('\n'); update(digest, value);
    }
    private static void update(MessageDigest digest, String value) { digest.update(value.getBytes(StandardCharsets.UTF_8)); digest.update((byte)'\n'); }

    private String line(BufferedReader reader) throws IOException {
        StringBuilder text = new StringBuilder();
        for (int ch; (ch = reader.read()) != -1;) {
            if (ch == '\n') return text.toString();
            if (text.length() >= limits.maxLineChars()) throw new IOException("record line too large");
            text.append((char)ch);
        }
        throw new IOException("truncated snapshot");
    }

    private <T> T locked(Operation<T> operation) {
        if (Files.isSymbolicLink(lockPath)) throw InvocationIdempotency.unavailable();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(limits.lockTimeoutMillis());
        try (FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            privatePermissions(lockPath, false);
            while (true) {
                FileLock lock = null;
                try { lock = channel.tryLock(); } catch (OverlappingFileLockException busy) { /* another store in this JVM */ }
                if (lock != null) { try (FileLock held = lock) { return operation.run(); } }
                if (System.nanoTime() >= deadline) throw InvocationIdempotency.unavailable();
                Thread.sleep(Math.min(5, limits.lockTimeoutMillis()));
            }
        } catch (RuleException error) { throw error; }
        catch (InterruptedException error) { Thread.currentThread().interrupt(); throw InvocationIdempotency.unavailable(); }
        catch (Exception error) { throw InvocationIdempotency.unavailable(); }
    }

    private void forceDirectory() throws IOException { try (var channel = FileChannel.open(directory, StandardOpenOption.READ)) { channel.force(true); } }
    private static void privatePermissions(Path path, boolean directory) throws IOException {
        try { Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(directory ? "rwx------" : "rw-------")); }
        catch (UnsupportedOperationException unsupported) { throw new IOException("private filesystem permissions required", unsupported); }
    }
}
