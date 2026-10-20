package com.lingye.server.store;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.Channels;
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
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.function.Predicate;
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
 * <p>One daemon worker owns filesystem mutations. Callers only wait a finite append budget;
 * an incomplete force remains visible as pending and can be lost on process crash. Pending
 * records and executing business reservations share count and encoded-byte budgets. Accepted
 * pending records are never evicted. A close timeout reports the worker honestly and does not
 * interrupt an operating-system force or pretend that it completed.</p>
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
    private final long cacheByteLimit;
    private final long pendingByteLimit;
    private final long appendWaitNanos;
    private final long closeWaitNanos;
    private long pendingBytes;
    private long reservedBytes;
    private int reservedCount;
    private long rejectedCount;
    private long reservationRejectedCount;
    private final Thread worker;
    private boolean workerRunning = true;
    private boolean closeRequested;
    private long requestedSequence;
    private long completedSequence;
    private long activeFileBytes;
    private long archiveFileBytes;
    private long usableSpaceBytes;
    private Instant storageSampledAt;
    private final CallLogStoragePolicy storagePolicy;
    private final UsableSpace usableSpace;
    private boolean archiveRetentionBlocked;
    private boolean archiveStatsKnown;
    private long protectedByReaders;
    private long removedArchiveCount;
    private final LinkedHashMap<Locator, byte[]> payloadCache = new LinkedHashMap<>(16, 0.75f, true);
    private long cacheBytes;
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
    private List<Entry> records = new ArrayList<>(); // Bounded retained locators, oldest first.
    private Map<String, Entry> unconfirmedRecords = new LinkedHashMap<>();
    private long journalRecordCount;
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
        this(directory, maxCount, maxAge, clock, force, null);
    }

    /** {@code usableSpace} overrides only the worker's disk sample. Null uses the log directory's file store. */
    DurableCallLogStore(Path directory, int maxCount, Duration maxAge, Clock clock, ForceOperation force, UsableSpace usableSpace) {
        if (maxCount < 1 || maxAge == null || maxAge.isNegative()) throw new IllegalArgumentException("Invalid call-log retention");
        this.directory = Objects.requireNonNull(directory).toAbsolutePath().normalize();
        this.journal = this.directory.resolve("open-calls.jsonl");
        this.lockFile = this.directory.resolve("open-calls.lock");
        this.legacy = this.directory.resolve("open-calls.json");
        this.maxCount = maxCount;
        this.pendingLimit = Math.min(maxCount, 100);
        this.cacheByteLimit = cacheByteLimit();
        this.pendingByteLimit = setting("pendingBytes", "LINGYE_CALL_LOG_PENDING_BYTES", 224L * 1024 * 1024, false);
        this.appendWaitNanos = TimeUnit.MILLISECONDS.toNanos(setting("appendWaitMs", "LINGYE_CALL_LOG_APPEND_WAIT_MS", 250, false));
        this.closeWaitNanos = TimeUnit.MILLISECONDS.toNanos(setting("closeWaitMs", "LINGYE_CALL_LOG_CLOSE_WAIT_MS", 1000, false));
        this.maxAge = maxAge;
        this.clock = Objects.requireNonNull(clock);
        this.storagePolicy = new CallLogStoragePolicy(this.directory, clock);
        this.usableSpace = usableSpace == null ? this.storagePolicy::usableSpace : usableSpace;
        this.force = Objects.requireNonNull(force);
        this.compactedAt = clock.instant();
        this.worker = new Thread(this::drain, "lingye-call-log-" + UUID.randomUUID());
        this.worker.setDaemon(true);
        this.worker.start();
        // Complete the initial retained view before this store can serve queries. Startup is
        // outside HTTP admission; a large cold journal must not look like an empty history.
        synchronized (state) {
            long ticket = ++requestedSequence;
            state.notifyAll();
            while (completedSequence < ticket && workerRunning) {
                try { state.wait(); }
                catch (InterruptedException interrupted) {
                    closeRequested = true; state.notifyAll();
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Call-log initialization interrupted", interrupted);
                }
            }
        }
    }

    /** A capacity handle held across SQL execution; close and consumption are idempotent. */
    public final class Reservation implements AutoCloseable {
        private final DurableCallLogStore owner = DurableCallLogStore.this;
        private final long bytes;
        private boolean active = true;
        private Reservation(long bytes) { this.bytes = bytes; }
        @Override public void close() {
            synchronized (state) { releaseReservation(this); state.notifyAll(); }
        }
    }

    /** Returns null before business work when pending plus executing work would exceed capacity. */
    public Reservation reserve(long encodedBytes) {
        if (encodedBytes < 1) throw new IllegalArgumentException("Invalid call-log reservation");
        synchronized (state) {
            if (closeRequested || storagePressure(encodedBytes) || pending.size() + reservedCount >= pendingLimit
                    || encodedBytes > pendingByteLimit - pendingBytes - reservedBytes) {
                reservationRejectedCount++;
                return null;
            }
            reservedCount++;
            reservedBytes += encodedBytes;
            return new Reservation(encodedBytes);
        }
    }

    /** Measures the exact masked request/envelope and adds conservative response capacity. */
    public Reservation reserve(Map<String, Object> skeleton, long additionalBytes) {
        if (additionalBytes < 0) throw new IllegalArgumentException("Invalid call-log reservation");
        long envelope = newEntry(skeleton).bytes.length;
        long bytes;
        try { bytes = Math.addExact(envelope, additionalBytes); }
        catch (ArithmeticException tooLarge) { bytes = Long.MAX_VALUE; }
        return reserve(bytes);
    }

    private void releaseReservation(Reservation reservation) {
        if (reservation != null && reservation.owner == this && reservation.active) {
            reservation.active = false;
            reservedCount--;
            reservedBytes -= reservation.bytes;
        }
    }

    private Entry newEntry(Map<String, Object> record) {
        Map<String, Object> copy = json.convertValue(record, OBJECT_MAP);
        copy.remove("durable");
        String token = UUID.randomUUID().toString();
        Instant storedAt = recordTime(copy);
        return new Entry(token, storedAt, jsonLine(Map.of("token", token, "storedAt", storedAt.toString(), "record", copy)));
    }

    /** Returns true only after the complete record has been forced to storage. */
    public boolean append(Map<String, Object> record) { return append(record, null); }

    public boolean append(Map<String, Object> record, Reservation reservation) {
        Entry entry;
        boolean warnDropped = false;
        try {
            entry = newEntry(record);
            synchronized (state) {
                boolean owned = reservation != null && reservation.owner == this && reservation.active;
                if (reservation != null && !owned) return false;
                releaseReservation(reservation);
                if ((!owned && closeRequested) || pending.size() + reservedCount >= pendingLimit
                        || entry.bytes.length > pendingByteLimit - pendingBytes - reservedBytes) {
                    rejectedCount++;
                    warnDropped = dropped();
                    entry = null;
                } else {
                    pending.put(entry.token, entry);
                    pendingBytes += entry.bytes.length;
                }
            }
        } catch (RuntimeException failure) {
            synchronized (state) { releaseReservation(reservation); warnDropped = dropped(); state.notifyAll(); }
            warnDropped(warnDropped);
            failed();
            return false;
        }
        warnDropped(warnDropped);
        synchronizeJournal();
        return entry != null && entry.forced.get();
    }

    /** Compatibility API: returns detached eager maps. Platform pagination uses query instead. */
    public List<Map<String, Object>> snapshot() {
        var result = new ArrayList<Map<String, Object>>();
        query(row -> true, maxCount, 0).items().forEach(result::add);
        return result;
    }

    /** A frozen selection. Iteration decodes only the selected page, one detached map at a time. */
    public record QueryPage(Iterable<Map<String, Object>> items, int total) {}

    public QueryPage query(Predicate<Map<String, Object>> predicate, int limit, int offset) {
        Objects.requireNonNull(predicate);
        if (limit < 0 || offset < 0) throw new IllegalArgumentException("Invalid call-log page");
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
        var selected = new ArrayList<Entry>(Math.min(limit, retained.size()));
        int total = 0;
        for (int i = retained.size() - 1; i >= 0; i--) {
            Entry entry = retained.get(i);
            if (!predicate.test(present(entry, durable && !pendingTokens.contains(entry.token)))) continue;
            if (total >= offset && selected.size() < limit) selected.add(entry);
            total++;
        }
        boolean confirmed = durable;
        return new QueryPage(() -> new Iterator<>() {
            private final Iterator<Entry> entries = selected.iterator();
            public boolean hasNext() { return entries.hasNext(); }
            public Map<String, Object> next() {
                Entry entry = entries.next();
                return present(entry, confirmed && !pendingTokens.contains(entry.token));
            }
        }, total);
    }

    private Map<String, Object> present(Entry entry, boolean durable) {
        try {
            JsonNode envelope = json.readTree(encoded(entry));
            if (envelope == null || !entry.token.equals(envelope.path("token").asString()) || !envelope.path("record").isObject())
                throw new IOException("Call-log locator did not match its record");
            Map<String, Object> copy = json.convertValue(envelope.path("record"), OBJECT_MAP);
            copy.put("durable", durable);
            return copy;
        } catch (IOException failure) {
            failed();
            throw new UncheckedIOException("Call-log record unavailable", failure);
        }
    }

    private byte[] encoded(Entry entry) throws IOException {
        byte[] pendingPayload = entry.bytes;
        if (pendingPayload != null) return pendingPayload;
        synchronized (state) {
            byte[] cached = payloadCache.get(entry.locator);
            if (cached != null) return cached;
        }
        byte[] bytes;
        try { bytes = readLocated(journal, entry); }
        catch (IOException | RuntimeException unavailable) {
            try { bytes = readLocated(archivePath(entry.locator.generation), entry); }
            catch (IOException | RuntimeException missingArchive) {
                throw new IOException("Call-log generation unavailable");
            }
        }
        cache(entry.locator, bytes);
        return bytes;
    }

    private byte[] readLocated(Path path, Entry entry) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            if (!entry.locator.generation.equals(readGeneration(channel))) throw new IOException("Call-log generation changed");
            channel.position(entry.locator.offset);
            byte[] bytes = new byte[Math.toIntExact(entry.locator.length)];
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) if (channel.read(buffer) < 0) throw new IOException("Incomplete call-log locator");
            JsonNode node = json.readTree(bytes);
            if (node == null || !entry.token.equals(node.path("token").asString())) throw new IOException("Call-log token changed");
            return bytes;
        }
    }

    private void cache(Locator locator, byte[] bytes) {
        if (bytes.length > cacheByteLimit) return;
        synchronized (state) {
            byte[] previous = payloadCache.put(locator, bytes);
            if (previous != null) cacheBytes -= previous.length;
            cacheBytes += bytes.length;
            while (cacheBytes > cacheByteLimit) {
                var oldest = payloadCache.entrySet().iterator();
                cacheBytes -= oldest.next().getValue().length;
                oldest.remove();
            }
        }
    }

    private static long cacheByteLimit() {
        String raw = System.getProperty("lingye.callLog.cacheBytes", System.getenv("LINGYE_CALL_LOG_CACHE_BYTES"));
        if (raw == null || raw.isBlank()) return 8L * 1024 * 1024;
        try {
            long bytes = Long.parseLong(raw.trim());
            if (bytes < 0) throw new NumberFormatException();
            return bytes;
        } catch (NumberFormatException failure) { throw new IllegalArgumentException("Invalid call-log cache byte budget"); }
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
            status.put("pendingBytes", pendingBytes);
            status.put("pendingByteLimit", pendingByteLimit);
            status.put("reservedCount", reservedCount);
            status.put("reservedBytes", reservedBytes);
            status.put("rejectedCount", rejectedCount);
            status.put("reservationRejectedCount", reservationRejectedCount);
            status.put("appendWaitMs", TimeUnit.NANOSECONDS.toMillis(appendWaitNanos));
            status.put("closeWaitMs", TimeUnit.NANOSECONDS.toMillis(closeWaitNanos));
            status.put("workerRunning", workerRunning);
            status.put("closed", closeRequested);
            status.put("activeFileBytes", activeFileBytes);
            status.put("archiveFileBytes", archiveFileBytes);
            status.put("usableSpaceBytes", usableSpaceBytes);
            status.put("storagePressure", storagePressure(0));
            status.put("storagePressureReason", storagePressureReason());
            status.put("minFreeBytes", storagePolicy.minFreeBytes);
            status.put("archiveMaxAgeSeconds", storagePolicy.maxAgeSeconds);
            status.put("archiveMaxBytes", storagePolicy.maxBytes);
            status.put("archiveGraceSeconds", storagePolicy.graceSeconds);
            status.put("archiveRetentionEnabled", storagePolicy.enabled());
            status.put("archiveRetentionBlocked", archiveRetentionBlocked);
            status.put("protectedByReaders", protectedByReaders);
            status.put("removedArchiveCount", removedArchiveCount);
            status.put("storageSampledAt", storageSampledAt == null ? "" : storageSampledAt.toString());
            status.put("cacheBytes", cacheBytes);
            status.put("cacheByteLimit", cacheByteLimit);
            status.put("droppedCount", droppedCount);
            status.put("lastFailureAt", lastFailureAt);
            status.put("lastFailureCode", !healthy ? "CALL_LOG_PERSISTENCE_FAILED" : droppedCount > 0 ? "CALL_LOG_RECORDS_DROPPED" : "");
            status.put("recoveredTailCount", recoveredTailCount);
            return status;
        }
    }

    /** Waits at most closeWaitMs; a blocked OS operation may outlive this call on the daemon. */
    @Override public void close() {
        long deadline = System.nanoTime() + closeWaitNanos;
        synchronized (state) {
            if (!closeRequested) { closeRequested = true; requestedSequence++; state.notifyAll(); }
            while (workerRunning) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) break;
                try { TimeUnit.NANOSECONDS.timedWait(state, remaining); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); break; }
            }
        }
    }

    /** A single coalescing ticket: no per-record tasks or caller-thread filesystem mutations. */
    private boolean synchronizeJournal() {
        long deadline = System.nanoTime() + appendWaitNanos;
        synchronized (state) {
            if (!workerRunning) return false;
            long ticket = ++requestedSequence;
            state.notifyAll();
            while (completedSequence < ticket && workerRunning) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) return false;
                try { TimeUnit.NANOSECONDS.timedWait(state, remaining); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return false; }
            }
            return healthy && !verificationPending;
        }
    }

    private void drain() {
        try {
            while (true) {
                long ticket;
                synchronized (state) {
                    while (requestedSequence == completedSequence) {
                        if (closeRequested && pending.isEmpty() && reservedCount == 0) return;
                        if (!pending.isEmpty()) {
                            try { state.wait(100); }
                            catch (InterruptedException ignored) { /* The worker is not externally interrupted. */ }
                            if (requestedSequence == completedSequence) requestedSequence++;
                        } else {
                            try { state.wait(1000); }
                            catch (InterruptedException ignored) { /* See above. */ }
                            // Refresh capacity off the request path, including while the store is idle.
                            if (requestedSequence == completedSequence) requestedSequence++;
                        }
                    }
                    ticket = requestedSequence;
                }
                boolean succeeded = synchronizeJournalOnWorker();
                synchronized (state) {
                    completedSequence = ticket;
                    state.notifyAll();
                    if (closeRequested && reservedCount == 0 && (!succeeded || pending.isEmpty())
                            && requestedSequence == ticket) return;
                }
            }
        } finally {
            synchronized (state) { workerRunning = false; state.notifyAll(); }
        }
    }

    private boolean synchronizeJournalOnWorker() {
        boolean synced = false;
        try {
            synced = synchronizeJournalLocked();
        } finally {
            // Disk freshness is independent of journal health. A bad open-calls file must not freeze the sample.
            sampleUsableSpace();
        }
        return synced;
    }

    private boolean synchronizeJournalLocked() {
        long deadline = System.nanoTime() + LOCK_WAIT_NANOS;
        try {
            if (!io.tryLock(LOCK_WAIT_NANOS, TimeUnit.NANOSECONDS)) { failed(); return false; }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            failed();
            return false;
        }
        try {
            if (Files.isSymbolicLink(directory) || Files.isSymbolicLink(journal) || Files.isSymbolicLink(legacy))
                throw new IOException("Unsafe call-log storage");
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
            try (FileChannel lockChannel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE, java.nio.file.LinkOption.NOFOLLOW_LINKS);
                 var ignored = acquireFileLock(lockChannel, deadline)) {
                storagePolicy.registerReader();
                initializeJournal();
                refresh();
                boolean needsForce;
                synchronized (state) { needsForce = verificationPending || !pending.isEmpty()
                        || localDroppedCount > persistedLosses.getOrDefault(lossOwner, 0L); }
                if (needsForce) flushPending();
                String beforeCompaction = generation;
                compactIfNeeded();
                sampleArchives(!beforeCompaction.equals(generation));
                synchronized (state) { healthy = true; }
                return true;
            } finally { local.unlock(); }
        } catch (IOException | RuntimeException failure) {
            cached = false;
            failed();
            return false;
        } finally { io.unlock(); }
    }

    /** Archive bytes, reader protection, and deletion counts. Only after a locked sync succeeds. */
    private void sampleArchives(boolean archiveChanged) throws IOException {
        var sample = storagePolicy.sample(journal, generation, archiveChanged);
        synchronized (state) {
            activeFileBytes = sample.active(); archiveFileBytes = sample.archived();
            archiveRetentionBlocked = sample.blocked(); protectedByReaders = sample.protectedByReaders();
            removedArchiveCount = sample.removed();
            archiveStatsKnown = true;
        }
    }

    /** Worker-only. A failed read keeps the previous disk snapshot; admission never calls this. */
    private void sampleUsableSpace() {
        try {
            Instant at = clock.instant();
            long free = usableSpace.bytes();
            synchronized (state) { usableSpaceBytes = free; storageSampledAt = at; }
        } catch (IOException | RuntimeException unavailable) {
            // Missing directory or file-store failure stays unknown until a later sample succeeds.
        }
    }

    // Invoked only under state; no filesystem call or worker wait on the business admission path.
    private String storagePressureReason() {
        if (storageSampledAt == null) return "STORAGE_UNKNOWN";
        if (clock.instant().isAfter(storageSampledAt.plusSeconds(5))) return "STORAGE_SAMPLE_STALE";
        if (usableSpaceBytes < storagePolicy.minFreeBytes) return "DISK_LOW";
        // Byte retention cannot prove it is under the cap until one locked scan succeeds.
        // Age-only retention and the default (both limits zero) do not reject for missing archive stats.
        if (storagePolicy.maxBytes > 0 && !archiveStatsKnown) return "ARCHIVE_READER_STATE_UNKNOWN";
        if (storagePolicy.maxBytes > 0 && archiveFileBytes > storagePolicy.maxBytes)
            return archiveRetentionBlocked ? "ARCHIVE_READER_STATE_UNKNOWN" : protectedByReaders > 0 ? "ARCHIVES_PROTECTED_BY_READERS" : "ARCHIVE_CAP";
        return "";
    }

    private boolean storagePressure(long additionalBytes) {
        if (!storagePressureReason().isEmpty()) return true;
        long available = usableSpaceBytes - storagePolicy.minFreeBytes;
        return pendingBytes > available || reservedBytes > available - pendingBytes
                || additionalBytes > available - pendingBytes - reservedBytes;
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
        if (warn) LOG.warn("Call-log new record rejected by bounded pending capacity; code=CALL_LOG_RECORDS_DROPPED");
    }

    private long droppedCount() {
        long total = Math.max(localDroppedCount, visibleLosses.getOrDefault(lossOwner, 0L));
        for (var loss : visibleLosses.entrySet()) if (!loss.getKey().equals(lossOwner)) total += loss.getValue();
        return total;
    }

    private void initializeJournal() throws IOException {
        if (Files.exists(journal)) return;
        Iterable<Entry> imported = List.of();
        if (Files.exists(legacy)) {
            List<LegacyLocator> selected = selectLegacyWindow();
            // Legacy arrays are newest first. Validate the whole source before creating
            // a journal, then decode the selected window in reverse without retaining it.
            imported = () -> new Iterator<>() {
                private int index = selected.size() - 1;
                public boolean hasNext() { return index >= 0; }
                public Entry next() {
                    if (!hasNext()) throw new java.util.NoSuchElementException();
                    try { return importLegacy(selected.get(index--)); }
                    catch (IOException failure) { throw new UncheckedIOException(failure); }
                }
            };
        }
        replaceAtomically(imported);
        cached = false;
    }

    private List<LegacyLocator> selectLegacyWindow() throws IOException {
        var selected = new ArrayList<LegacyLocator>();
        Instant cutoff = maxAge.isZero() ? null : clock.instant().minus(maxAge);
        // The source is a single array, so trailing-token validation is explicit below.
        ObjectMapper decoder = JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
        try (var parser = decoder.createParser(legacy)) {
            if (parser.nextToken() != tools.jackson.core.JsonToken.START_ARRAY) throw new IOException("Invalid legacy call-log format");
            while (true) {
                var token = parser.nextToken();
                if (token == tools.jackson.core.JsonToken.END_ARRAY) break;
                if (token == null) throw new IOException("Incomplete legacy call-log array");
                if (token != tools.jackson.core.JsonToken.START_OBJECT) { parser.skipChildren(); continue; }
                long offset = parser.currentTokenLocation().getByteOffset();
                JsonNode node = decoder.readTree(parser);
                long length = parser.currentLocation().getByteOffset() - offset;
                JsonNode at = node.path("at");
                Instant storedAt = recordTime(at.isString() ? Map.of("at", at.asString()) : Map.of());
                if (selected.size() < maxCount && (cutoff == null || !storedAt.isBefore(cutoff)))
                    selected.add(new LegacyLocator(offset, length, storedAt));
            }
            if (parser.nextToken() != null) throw new IOException("Trailing legacy call-log content");
        }
        return selected;
    }

    private Entry importLegacy(LegacyLocator locator) throws IOException {
        byte[] bytes = new byte[Math.toIntExact(locator.length)];
        try (FileChannel channel = FileChannel.open(legacy, StandardOpenOption.READ)) {
            channel.position(locator.offset);
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) if (channel.read(buffer) < 0) throw new IOException("Incomplete legacy call-log record");
        }
        Map<String, Object> record = json.readValue(bytes, OBJECT_MAP);
        record.remove("durable");
        String token = UUID.randomUUID().toString();
        return new Entry(token, locator.storedAt, jsonLine(Map.of("token", token, "storedAt", locator.storedAt.toString(), "record", record)));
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
        var loaded = new ArrayDeque<Entry>();
        if (increment) loaded.addAll(retained(records));
        long recordCount = increment ? journalRecordCount : 0;
        Set<String> pendingTokens;
        synchronized (state) { pendingTokens = Set.copyOf(pending.keySet()); }
        var awaiting = new LinkedHashMap<String, Entry>();
        for (var known : unconfirmedRecords.entrySet()) {
            if (pendingTokens.contains(known.getKey()) && locatedExists(known.getValue())) awaiting.put(known.getKey(), known.getValue());
        }
        Instant cutoff = maxAge.isZero() ? null : clock.instant().minus(maxAge);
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
                            Entry entry = new Entry(node.path("token").asString(), Instant.parse(node.path("storedAt").asString()),
                                    new Locator(currentGeneration, completeOffset, position - completeOffset), null, new AtomicBoolean());
                            recordCount++;
                            if (pendingTokens.contains(entry.token)) awaiting.put(entry.token, entry);
                            if (cutoff == null || !entry.storedAt.isBefore(cutoff)) {
                                loaded.addLast(entry);
                                if (loaded.size() > maxCount) loaded.removeFirst();
                            }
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
        records = new ArrayList<>(loaded);
        journalRecordCount = recordCount;
        unconfirmedRecords = awaiting;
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
        existing.addAll(unconfirmedRecords.keySet());
        // Another writer may already have forced and archived one of our uncertain
        // complete lines outside the current retention window. Confirm that immutable
        // generation rather than appending its token again at the end of the journal.
        for (Entry entry : batch) {
            Entry known = unconfirmedRecords.get(entry.token);
            if (known != null && !known.locator.generation.equals(generation)) {
                Path archive = archivePath(known.locator.generation);
                try (FileChannel channel = FileChannel.open(archive, StandardOpenOption.WRITE)) { force.force(channel); }
                try (FileChannel channel = FileChannel.open(archive.getParent(), StandardOpenOption.READ)) { force.force(channel); }
            }
        }
        var written = new ArrayList<Entry>();
        try (FileChannel channel = FileChannel.open(journal, StandardOpenOption.WRITE)) {
            channel.position(readOffset);
            if (dropped > persistedLosses.getOrDefault(lossOwner, 0L)) {
                writeFully(channel, jsonLine(Map.of("lossOwner", lossOwner, "droppedCount", dropped)));
            }
            for (Entry entry : batch) {
                // If force failed after a complete write, retry that force without duplicating it.
                if (existing.add(entry.token)) {
                    long offset = channel.position();
                    byte[] bytes = encode(entry);
                    writeFully(channel, bytes);
                    Entry located = new Entry(entry.token, entry.storedAt, new Locator(generation, offset, bytes.length), null, new AtomicBoolean());
                    written.add(located);
                    unconfirmedRecords.put(entry.token, located);
                    cache(located.locator, bytes);
                }
            }
            force.force(channel);
            // This also finishes a prior writer's interrupted create/atomic replacement protocol.
            forceDirectory();
            readOffset = channel.position();
        }
        records.addAll(written);
        journalRecordCount += written.size();
        records = retained(records);
        if (dropped > 0) persistedLosses.merge(lossOwner, dropped, Math::max);
        rememberFile();
        publishCache(batch);
        for (Entry entry : batch) unconfirmedRecords.remove(entry.token);
    }

    private boolean locatedExists(Entry entry) {
        try { readLocated(journal, entry); return true; }
        catch (IOException | RuntimeException unavailable) {
            try { readLocated(archivePath(entry.locator.generation), entry); return true; }
            catch (IOException | RuntimeException missingArchive) { return false; }
        }
    }

    private void publishCache() { publishCache(List.of()); }

    private void publishCache(List<Entry> forced) {
        List<Entry> snapshot = List.copyOf(records);
        Map<String, Long> losses = Map.copyOf(persistedLosses);
        synchronized (state) {
            // Appends can arrive while force is blocked. Remove only the batch actually forced,
            // in the same state update that makes its records visible to concurrent snapshots.
            for (Entry entry : forced) {
                Entry located = unconfirmedRecords.get(entry.token);
                if (located == null) throw new IllegalStateException("Forced call-log locator missing");
                // Locator publication precedes clearing bytes. Readers capture bytes once; any
                // reader that observes null also sees the stable locator, including frozen pages.
                entry.locator = located.locator;
                long charged = entry.bytes == null ? 0 : entry.bytes.length;
                entry.bytes = null;
                entry.forced.set(true);
                if (pending.remove(entry.token) != null) pendingBytes -= charged;
            }
            visibleRecords = snapshot;
            visibleLosses = losses;
            verificationPending = false;
        }
    }

    private void compactIfNeeded() throws IOException {
        List<Entry> keep = retained(records);
        if (keep.size() == journalRecordCount) return;
        long threshold = (long) maxCount + Math.max(128, maxCount / 4);
        if (journalRecordCount < threshold && Duration.between(compactedAt, clock.instant()).compareTo(COMPACTION_INTERVAL) < 0) return;
        replaceAtomically(keep);
        cached = false;
        refresh();
        // Replacement data and its directory entry were already forced by replaceAtomically.
        publishCache();
        compactedAt = clock.instant();
    }

    private void replaceAtomically(Iterable<Entry> entries) throws IOException {
        Path temporary = Files.createTempFile(directory, ".open-calls-", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                writeFully(channel, jsonLine(Map.of("format", "lingye-call-log", "version", 1,
                        "generation", UUID.randomUUID().toString(), "losses", persistedLosses)));
                for (Entry entry : entries) writeFully(channel, encode(entry));
                force.force(channel);
            }
            // Preserve the previous inode before replacement. Locators held by concurrent readers
            // can then resolve that generation after the active path has changed.
            if (Files.exists(journal)) archiveCurrentJournal();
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

    private byte[] encode(Entry entry) throws IOException { return encoded(entry); }

    private Path archivePath(String generation) {
        try {
            byte[] hash = java.security.MessageDigest.getInstance("SHA-256").digest(generation.getBytes(StandardCharsets.UTF_8));
            return directory.resolve("open-calls-archive").resolve(java.util.HexFormat.of().formatHex(hash) + ".jsonl");
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private void archiveCurrentJournal() throws IOException {
        Path archive = archivePath(readGeneration());
        if (Files.isSymbolicLink(archive.getParent()) || Files.isSymbolicLink(archive)) throw new IOException("Unsafe archive path");
        Files.createDirectories(archive.getParent());
        if (!Files.exists(archive)) {
            try { Files.createLink(archive, journal); }
            catch (UnsupportedOperationException | IOException noHardLinks) { copyArchive(archive); }
        } else if (!Files.isSameFile(archive, journal)) {
            // A copy left by an interrupted replacement may be a shorter prefix. Never
            // overwrite unrelated existing bytes, even if a header generation was reused.
            requirePrefix(archive, journal);
            if (Files.size(archive) != Files.size(journal)) copyArchive(archive);
        }
        // Retention age is the archival moment, not the older content creation time. With
        // hard links this also updates the old journal inode, which is replaced immediately.
        Files.setLastModifiedTime(archive, FileTime.from(storagePolicy.archivalTime()));
        try (FileChannel channel = FileChannel.open(archive, StandardOpenOption.WRITE)) { force.force(channel); }
        try (FileChannel channel = FileChannel.open(archive.getParent(), StandardOpenOption.READ)) { force.force(channel); }
        forceDirectory();
    }

    private void copyArchive(Path archive) throws IOException {
        Path temporary = Files.createTempFile(archive.getParent(), ".archive-", ".tmp");
        try {
            Files.copy(journal, temporary, StandardCopyOption.REPLACE_EXISTING);
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) { force.force(channel); }
            Files.move(temporary, archive, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temporary); }
    }

    private static void requirePrefix(Path prefix, Path complete) throws IOException {
        if (Files.size(prefix) > Files.size(complete)) throw new IOException("Call-log archive generation collision");
        try (var left = Files.newInputStream(prefix); var right = Files.newInputStream(complete)) {
            byte[] buffer = new byte[16 * 1024];
            int count;
            while ((count = left.read(buffer)) >= 0) {
                byte[] other = right.readNBytes(count);
                if (other.length != count || !java.util.Arrays.equals(buffer, 0, count, other, 0, count))
                    throw new IOException("Call-log archive generation collision");
            }
        }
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
        try (FileChannel channel = FileChannel.open(journal, StandardOpenOption.READ)) { return readGeneration(channel); }
    }

    private String readGeneration(FileChannel channel) throws IOException {
        channel.position(0);
        var reader = new java.io.BufferedReader(new java.io.InputStreamReader(Channels.newInputStream(channel), StandardCharsets.UTF_8));
        String line = reader.readLine();
        JsonNode header = line == null ? null : json.readTree(line);
        if (header == null || !"lingye-call-log".equals(header.path("format").asString()) || header.path("version").asInt() != 1)
            throw new IOException("Invalid call-log header");
        return header.path("generation").isString() ? header.path("generation").asString() : "";
    }

    private void forceDirectory() throws IOException {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) { force.force(channel); }
    }

    private static void writeFully(FileChannel channel, byte[] bytes) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        while (buffer.hasRemaining()) channel.write(buffer);
    }

    private record LegacyLocator(long offset, long length, Instant storedAt) {}
    private record Locator(String generation, long offset, long length) {}
    private static final class Entry {
        final String token;
        final Instant storedAt;
        volatile Locator locator;
        volatile byte[] bytes;
        final AtomicBoolean forced;
        Entry(String token, Instant storedAt, Locator locator, byte[] bytes, AtomicBoolean forced) {
            this.token = token; this.storedAt = storedAt; this.locator = locator; this.bytes = bytes; this.forced = forced;
        }
        Entry(String token, Instant storedAt, byte[] bytes) { this(token, storedAt, null, bytes, new AtomicBoolean()); }
    }

    private static long setting(String property, String environment, long fallback, boolean allowZero) {
        String raw = System.getProperty("lingye.callLog." + property, System.getenv(environment));
        if (raw == null || raw.isBlank()) return fallback;
        try {
            long value = Long.parseLong(raw.trim());
            if (value < (allowZero ? 0 : 1)) throw new NumberFormatException();
            return value;
        } catch (NumberFormatException failure) { throw new IllegalArgumentException("Invalid call-log " + property); }
    }

    @FunctionalInterface interface ForceOperation { void force(FileChannel channel) throws IOException; }

    /** Worker-thread disk sample. Tests inject a failure without filling the filesystem. */
    @FunctionalInterface interface UsableSpace { long bytes() throws IOException; }
}
