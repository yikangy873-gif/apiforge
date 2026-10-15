package com.lingye.server.store;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Independent, forced JSON-lines invocation journal. Cooperating writers lock a stable sidecar
 * file, including during atomic replacement; no journal channel remains open between operations.
 * An incomplete final line is recoverable. Complete malformed lines are never discarded.
 *
 * <p>Failures never escape into the business response. Pending records remain in this process
 * and are retried by append, snapshot and close; status exposes the loss of durability. The retry
 * queue retains at most min(maxCount, 100) records; evictions are counted and that loss marker is
 * forced on recovery. Pending records cannot survive a crash while storage is unavailable. Disk
 * operations never hold the state monitor; a blocked force cannot stall later callers beyond their
 * lock budget, although the caller already inside the operating-system force must wait for it.</p>
 */
public final class DurableCallLogStore implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(DurableCallLogStore.class);
    private static final TypeReference<LinkedHashMap<String, Object>> OBJECT_MAP = new TypeReference<>() {};
    private static final ReentrantLock[] JVM_LOCKS = new ReentrantLock[64];
    private static final Duration COMPACTION_INTERVAL = Duration.ofMinutes(1);
    private static final long LOCK_WAIT_NANOS = Duration.ofMillis(250).toNanos();
    static { for (int i = 0; i < JVM_LOCKS.length; i++) JVM_LOCKS[i] = new ReentrantLock(true); }

    private final ObjectMapper json = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private final Path directory;
    private final Path journal;
    private final Path lockFile;
    private final Path legacy;
    private final int maxCount;
    private final int pendingLimit;
    private final Duration maxAge;
    private final Clock clock;
    private final ForceOperation force;
    private final Object state = new Object(); // Only bounded memory bookkeeping; never filesystem IO.
    private final ReentrantLock io = new ReentrantLock(true);
    private final LinkedHashMap<String, Entry> pending = new LinkedHashMap<>();
    private List<Entry> visibleRecords = List.of();
    private Map<String, Long> visibleLosses = Map.of();
    private final String lossOwner = UUID.randomUUID().toString();
    private Map<String, Long> persistedLosses = new LinkedHashMap<>();
    private long localDroppedCount;
    private List<Entry> records = new ArrayList<>(); // Journal order: oldest first.
    private Object fileKey;
    private FileTime modified;
    private String generation = "";
    private long readOffset;
    private boolean cached;
    private boolean healthy;
    private boolean verificationPending;
    private long failureCount;
    private long recoveredTailCount;
    private String lastFailureAt = "";
    private Instant compactedAt;

    /** A zero age disables expiry; positive count and nonnegative age are required. */
    public DurableCallLogStore(Path directory, int maxCount, Duration maxAge) {
        this(directory, maxCount, maxAge, Clock.systemUTC());
    }

    DurableCallLogStore(Path directory, int maxCount, Duration maxAge, Clock clock) {
        this(directory, maxCount, maxAge, clock, channel -> channel.force(true));
    }

    DurableCallLogStore(Path directory, int maxCount, Duration maxAge, Clock clock, ForceOperation force) {
        if (maxCount < 1 || maxAge == null || maxAge.isNegative()) throw new IllegalArgumentException("Invalid call-log retention");
        this.directory = Objects.requireNonNull(directory).toAbsolutePath().normalize();
        this.journal = this.directory.resolve("open-calls.jsonl");
        this.lockFile = this.directory.resolve("open-calls.lock");
        this.legacy = this.directory.resolve("open-calls.json");
        this.maxCount = maxCount;
        this.pendingLimit = Math.min(maxCount, 100);
        this.maxAge = maxAge;
        this.clock = Objects.requireNonNull(clock);
        this.force = Objects.requireNonNull(force);
        this.compactedAt = clock.instant();
        synchronizeJournal();
    }

    /** Returns true only after the complete record has been forced to storage. */
    public boolean append(Map<String, Object> record) {
        Entry entry;
        boolean warnDropped = false;
        try {
            Map<String, Object> copy = json.convertValue(record, OBJECT_MAP);
            copy.remove("durable");
            entry = new Entry(UUID.randomUUID().toString(), recordTime(copy), copy);
            synchronized (state) {
                pending.put(entry.token, entry);
                if (pending.size() > pendingLimit) {
                    pending.remove(pending.keySet().iterator().next());
                    warnDropped = dropped();
                }
            }
        } catch (RuntimeException failure) {
            synchronized (state) { warnDropped = dropped(); }
            warnDropped(warnDropped);
            failed();
            return false;
        }
        warnDropped(warnDropped);
        synchronizeJournal();
        return entry.forced.get();
    }

    /** Refreshes other writers' records and retries pending writes; callers may freely edit copies. */
    public List<Map<String, Object>> snapshot() {
        synchronizeJournal();
        var combined = new LinkedHashMap<String, Entry>();
        Set<String> pendingTokens;
        boolean durable;
        synchronized (state) {
            for (Entry entry : visibleRecords) combined.put(entry.token, entry);
            combined.putAll(pending);
            pendingTokens = Set.copyOf(pending.keySet());
            durable = healthy && !verificationPending;
        }
        List<Entry> retained = retained(new ArrayList<>(combined.values()));
        var result = new ArrayList<Map<String, Object>>(retained.size());
        for (int i = retained.size() - 1; i >= 0; i--) {
            Entry entry = retained.get(i);
            Map<String, Object> copy = json.convertValue(entry.record, OBJECT_MAP);
            copy.put("durable", durable && !pendingTokens.contains(entry.token));
            result.add(copy);
        }
        return result;
    }

    /** Safe, payload-free state of the latest persistence attempt; historical failure count is cumulative. */
    public Map<String, Object> status() {
        synchronized (state) {
            var status = new LinkedHashMap<String, Object>();
            long droppedCount = droppedCount();
            status.put("durable", healthy && !verificationPending && pending.isEmpty() && droppedCount == 0);
            status.put("failureCount", failureCount);
            status.put("pendingCount", pending.size());
            status.put("pendingLimit", pendingLimit);
            status.put("droppedCount", droppedCount);
            status.put("lastFailureAt", lastFailureAt);
            status.put("lastFailureCode", !healthy ? "CALL_LOG_PERSISTENCE_FAILED" : droppedCount > 0 ? "CALL_LOG_RECORDS_DROPPED" : "");
            status.put("recoveredTailCount", recoveredTailCount);
            return status;
        }
    }

    /** No background worker or retained file handles; close makes a final best-effort flush. */
    @Override public void close() { synchronizeJournal(); }

    private boolean synchronizeJournal() {
        long deadline = System.nanoTime() + LOCK_WAIT_NANOS;
        try {
            if (!io.tryLock(LOCK_WAIT_NANOS, TimeUnit.NANOSECONDS)) { failed(); return false; }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            failed();
            return false;
        }
        try {
            Files.createDirectories(directory);
            // Resolve aliases before selecting the JVM lock, to avoid overlapping FileLocks.
            Path realDirectory = directory.toRealPath();
            ReentrantLock local = JVM_LOCKS[Math.floorMod(realDirectory.hashCode(), JVM_LOCKS.length)];
            try {
                if (!local.tryLock(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) throw new IOException("Call-log lock busy");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("Call-log lock interrupted");
            }
            try (FileChannel lockChannel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var ignored = acquireFileLock(lockChannel, deadline)) {
                initializeJournal();
                refresh();
                flushPending();
                compactIfNeeded();
                synchronized (state) { healthy = true; }
                return true;
            } finally { local.unlock(); }
        } catch (IOException | RuntimeException failure) {
            cached = false;
            failed();
            return false;
        } finally { io.unlock(); }
    }

    private static FileLock acquireFileLock(FileChannel channel, long deadline) throws IOException {
        while (true) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Call-log lock interrupted");
            try {
                FileLock lock = channel.tryLock();
                if (lock != null) return lock;
            } catch (OverlappingFileLockException busy) { /* Another class loader may own the lock. */ }
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new IOException("Call-log lock busy");
            LockSupport.parkNanos(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(10)));
        }
    }

    private void failed() {
        boolean warn;
        String at = clock.instant().toString();
        synchronized (state) {
            failureCount++;
            lastFailureAt = at;
            warn = healthy || failureCount == 1;
            healthy = false;
        }
        // Exception messages/stack traces can contain a JSON excerpt or filesystem secrets.
        if (warn) LOG.warn("Call-log persistence unavailable; records remain pending, code=CALL_LOG_PERSISTENCE_FAILED");
    }

    private boolean dropped() {
        localDroppedCount++;
        // Rate-limit repeated eviction warnings while the disk remains unavailable.
        return (localDroppedCount & (localDroppedCount - 1)) == 0;
    }

    private static void warnDropped(boolean warn) {
        if (warn) LOG.warn("Call-log record discarded from bounded retry queue; code=CALL_LOG_RECORDS_DROPPED");
    }

    private long droppedCount() {
        long total = Math.max(localDroppedCount, visibleLosses.getOrDefault(lossOwner, 0L));
        for (var loss : visibleLosses.entrySet()) if (!loss.getKey().equals(lossOwner)) total += loss.getValue();
        return total;
    }

    private void initializeJournal() throws IOException {
        if (Files.exists(journal)) return;
        var imported = new ArrayList<Entry>();
        if (Files.exists(legacy)) {
            JsonNode root = json.readTree(Files.readAllBytes(legacy));
            if (root == null || !root.isArray()) throw new IOException("Invalid legacy call-log format");
            // Legacy arrays are newest first. Leave their bytes untouched, including on failure.
            for (int i = root.size() - 1; i >= 0; i--) {
                JsonNode node = root.get(i);
                if (!node.isObject()) continue;
                Map<String, Object> record = json.convertValue(node, OBJECT_MAP);
                record.remove("durable");
                imported.add(new Entry(UUID.randomUUID().toString(), recordTime(record), record));
            }
        }
        replaceAtomically(retained(imported));
        cached = false;
    }

    private void refresh() throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(journal, BasicFileAttributes.class);
        if (!attributes.isRegularFile()) throw new IOException("Call-log journal is not a regular file");
        // Inodes can be reused after several replacements, so identity/length alone cannot prove
        // the cached prefix belongs to the current compacted journal.
        String currentGeneration = readGeneration();
        boolean increment = cached && attributes.fileKey() != null && Objects.equals(fileKey, attributes.fileKey())
                && !currentGeneration.isEmpty() && currentGeneration.equals(generation)
                && attributes.size() >= readOffset
                && (attributes.size() > readOffset || Objects.equals(modified, attributes.lastModifiedTime()));
        if (increment && attributes.size() == readOffset) return;
        // Complete bytes may come from another writer whose force failed. Keep the previously
        // confirmed visible cache until this operation successfully forces the refreshed journal.
        synchronized (state) { verificationPending = true; }
        List<Entry> loaded = increment ? new ArrayList<>(records) : new ArrayList<>();
        Map<String, Long> losses = increment ? new LinkedHashMap<>(persistedLosses) : new LinkedHashMap<>();
        long completeOffset = increment ? readOffset : 0;
        boolean headerSeen = completeOffset != 0;
        try (FileChannel channel = FileChannel.open(journal, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            channel.position(completeOffset);
            ByteBuffer buffer = ByteBuffer.allocate(16 * 1024);
            var line = new ByteArrayOutputStream();
            long position = completeOffset;
            while (channel.read(buffer) != -1) {
                buffer.flip();
                while (buffer.hasRemaining()) {
                    byte value = buffer.get();
                    position++;
                    if (value == '\n') {
                        JsonNode node = json.readTree(line.toByteArray());
                        if (!headerSeen) {
                            if (node == null || !"lingye-call-log".equals(node.path("format").asString()) || node.path("version").asInt() != 1)
                                throw new IOException("Invalid call-log header");
                            JsonNode savedLosses = node.path("losses");
                            if (savedLosses.isObject()) {
                                for (var loss : savedLosses.properties()) {
                                    if (!loss.getValue().isIntegralNumber() || loss.getValue().asLong() < 0)
                                        throw new IOException("Invalid call-log loss marker");
                                    losses.put(loss.getKey(), loss.getValue().asLong());
                                }
                            }
                            headerSeen = true;
                        } else if (node != null && node.path("lossOwner").isString() && node.path("droppedCount").isIntegralNumber()) {
                            long count = node.path("droppedCount").asLong();
                            if (count < 0) throw new IOException("Invalid call-log loss marker");
                            losses.merge(node.path("lossOwner").asString(), count, Math::max);
                        } else {
                            if (node == null || !node.path("record").isObject() || !node.path("token").isString()
                                    || !node.path("storedAt").isString()) throw new IOException("Invalid complete call-log record");
                            loaded.add(new Entry(node.path("token").asString(), Instant.parse(node.path("storedAt").asString()),
                                    json.convertValue(node.path("record"), OBJECT_MAP)));
                        }
                        completeOffset = position;
                        line.reset();
                    } else line.write(value);
                }
                buffer.clear();
            }
            if (!headerSeen) throw new IOException("Missing complete call-log header");
            if (line.size() > 0) {
                channel.truncate(completeOffset);
                force.force(channel);
                synchronized (state) { recoveredTailCount++; }
                LOG.warn("Recovered an incomplete final call-log append; complete records were preserved");
            }
        }
        records = loaded;
        persistedLosses = losses;
        generation = currentGeneration;
        readOffset = completeOffset;
        rememberFile();
    }

    private void flushPending() throws IOException {
        List<Entry> batch;
        long dropped;
        synchronized (state) {
            batch = List.copyOf(pending.values());
            dropped = localDroppedCount;
        }
        Set<String> existing = new HashSet<>();
        for (Entry entry : records) existing.add(entry.token);
        var written = new ArrayList<Entry>();
        try (FileChannel channel = FileChannel.open(journal, StandardOpenOption.WRITE)) {
            channel.position(readOffset);
            if (dropped > persistedLosses.getOrDefault(lossOwner, 0L)) {
                writeFully(channel, jsonLine(Map.of("lossOwner", lossOwner, "droppedCount", dropped)));
            }
            for (Entry entry : batch) {
                // If force failed after a complete write, retry that force without duplicating it.
                if (existing.add(entry.token)) {
                    writeFully(channel, encode(entry));
                    written.add(entry);
                }
            }
            force.force(channel);
            // This also finishes a prior writer's interrupted create/atomic replacement protocol.
            forceDirectory();
            readOffset = channel.position();
        }
        records.addAll(written);
        if (dropped > 0) persistedLosses.merge(lossOwner, dropped, Math::max);
        rememberFile();
        publishCache(batch);
    }

    private void publishCache() { publishCache(List.of()); }

    private void publishCache(List<Entry> forced) {
        List<Entry> snapshot = List.copyOf(records);
        Map<String, Long> losses = Map.copyOf(persistedLosses);
        synchronized (state) {
            // Appends can arrive while force is blocked. Remove only the batch actually forced,
            // in the same state update that makes its records visible to concurrent snapshots.
            for (Entry entry : forced) {
                entry.forced.set(true);
                pending.remove(entry.token);
            }
            visibleRecords = snapshot;
            visibleLosses = losses;
            verificationPending = false;
        }
    }

    private void compactIfNeeded() throws IOException {
        List<Entry> keep = retained(records);
        if (keep.size() == records.size()) return;
        long threshold = (long) maxCount + Math.max(128, maxCount / 4);
        if (records.size() < threshold && Duration.between(compactedAt, clock.instant()).compareTo(COMPACTION_INTERVAL) < 0) return;
        replaceAtomically(keep);
        cached = false;
        refresh();
        // Replacement data and its directory entry were already forced by replaceAtomically.
        publishCache();
        compactedAt = clock.instant();
    }

    private void replaceAtomically(List<Entry> entries) throws IOException {
        Path temporary = Files.createTempFile(directory, ".open-calls-", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                writeFully(channel, jsonLine(Map.of("format", "lingye-call-log", "version", 1,
                        "generation", UUID.randomUUID().toString(), "losses", persistedLosses)));
                for (Entry entry : entries) writeFully(channel, encode(entry));
                force.force(channel);
            }
            // Never fall back to a non-atomic replace: a failure must preserve the old journal.
            Files.move(temporary, journal, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            forceDirectory();
        } finally { Files.deleteIfExists(temporary); }
    }

    private List<Entry> retained(List<Entry> entries) {
        Instant cutoff = maxAge.isZero() ? null : clock.instant().minus(maxAge);
        var reverse = new ArrayList<Entry>(Math.min(entries.size(), maxCount));
        for (int i = entries.size() - 1; i >= 0 && reverse.size() < maxCount; i--) {
            Entry entry = entries.get(i);
            if (cutoff == null || !entry.storedAt.isBefore(cutoff)) reverse.add(entry);
        }
        return new ArrayList<>(reverse.reversed());
    }

    private Instant recordTime(Map<String, Object> record) {
        Object at = record.get("at");
        if (at instanceof String value) {
            try { return OffsetDateTime.parse(value).toInstant(); }
            catch (RuntimeException ignored) { /* Legacy timestamps without an offset retain import time. */ }
        }
        return clock.instant();
    }

    private byte[] encode(Entry entry) {
        return jsonLine(Map.of("token", entry.token, "storedAt", entry.storedAt.toString(), "record", entry.record));
    }

    private byte[] jsonLine(Map<String, ?> value) {
        return (json.writeValueAsString(value) + "\n").getBytes(StandardCharsets.UTF_8);
    }

    private void rememberFile() throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(journal, BasicFileAttributes.class);
        fileKey = attributes.fileKey();
        modified = attributes.lastModifiedTime();
        cached = true;
    }

    private String readGeneration() throws IOException {
        try (var reader = Files.newBufferedReader(journal, StandardCharsets.UTF_8)) {
            String line = reader.readLine();
            JsonNode header = line == null ? null : json.readTree(line);
            if (header == null || !"lingye-call-log".equals(header.path("format").asString()) || header.path("version").asInt() != 1)
                throw new IOException("Invalid call-log header");
            return header.path("generation").isString() ? header.path("generation").asString() : "";
        }
    }

    private void forceDirectory() throws IOException {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) { force.force(channel); }
    }

    private static void writeFully(FileChannel channel, byte[] bytes) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        while (buffer.hasRemaining()) channel.write(buffer);
    }

    private record Entry(String token, Instant storedAt, Map<String, Object> record, AtomicBoolean forced) {
        Entry(String token, Instant storedAt, Map<String, Object> record) { this(token, storedAt, record, new AtomicBoolean()); }
    }

    @FunctionalInterface interface ForceOperation { void force(FileChannel channel) throws IOException; }
}
