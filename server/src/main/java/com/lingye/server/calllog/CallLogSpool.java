package com.lingye.server.calllog;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 写库前的本地发送缓冲：按顺序追加的分段文件（每行一条 JSON）+ 已发送位置 checkpoint。
 * 写入线程独占追加与强制落盘（多条合并一次落盘），调用方入队后可以等到本条落盘；发送线程只读已落盘的完整行，
 * 提交成功后推进位置并删除已发完的分段。
 * 未发送字节数超过上限、或内存中等待落盘的字节超过 queueByteLimit 时新记录丢弃并计数（由调用方决定是否改为拒绝调用）。
 */
final class CallLogSpool implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(CallLogSpool.class);
    private static final Pattern SEGMENT = Pattern.compile("\\d{20}\\.seg");
    private static final int QUEUE_LIMIT = 20_000;
    private static final int DRAIN_LIMIT = 2_000;
    static final long DEFAULT_QUEUE_BYTES = 64L * 1024 * 1024;

    record Position(long segment, long offset) {}
    record Batch(List<byte[]> lines, Position end) {}
    /** 一条待落盘的记录；写入线程落盘后（或丢弃时）完成 done。 */
    private record Pending(byte[] line, CompletableFuture<Boolean> done) {}
    private static final CompletableFuture<Boolean> REFUSED = CompletableFuture.completedFuture(false);

    private final Path directory;
    private final Path checkpointFile;
    private final long maxBytes;
    private final long segmentBytes;
    private final long queueByteLimit;
    private final Clock clock;
    private final ArrayBlockingQueue<Pending> queue = new ArrayBlockingQueue<>(QUEUE_LIMIT);
    private final Object lock = new Object();
    /** 各分段已落盘的字节数；发送线程只读到这里，分界总在行尾。 */
    private final TreeMap<Long, Long> durableSizes = new TreeMap<>();
    private Position checkpoint;
    private long queuedBytes;
    /** 因容量丢弃过记录后置为 true，写库把占用消化到上限的 90% 以下才解除，避免在临界点来回切换。 */
    private boolean saturated;
    private long dropped;
    private long writeFailures;
    private Instant firstDroppedAt;
    private Instant lastDroppedAt;
    private Instant lastDropWarning;
    private FileChannel current;
    private long currentSegment;
    private volatile boolean closing;
    private final Thread writer;

    CallLogSpool(Path directory, long maxBytes, long segmentBytes, Clock clock) throws IOException {
        this(directory, maxBytes, segmentBytes, DEFAULT_QUEUE_BYTES, clock);
    }

    CallLogSpool(Path directory, long maxBytes, long segmentBytes, long queueByteLimit, Clock clock) throws IOException {
        this.directory = directory;
        this.queueByteLimit = queueByteLimit;
        this.checkpointFile = directory.resolve("checkpoint");
        this.maxBytes = maxBytes;
        this.segmentBytes = segmentBytes;
        this.clock = clock;
        Files.createDirectories(directory);
        recover();
        writer = Thread.ofPlatform().daemon().name("lingye-call-log-spool").start(this::writeLoop);
    }

    /** 非阻塞入队；超过容量或队列已满时丢弃并计数，返回 false。 */
    boolean offer(byte[] line) {
        return enqueue(line) != REFUSED;
    }

    /**
     * 入队并返回落盘结果：true 表示本条已强制写入本地分段文件；被丢弃或写盘失败为 false。
     * 调用方可以有上限地等待它，让业务响应在日志落到本地磁盘之后返回。
     */
    CompletableFuture<Boolean> enqueue(byte[] line) {
        synchronized (lock) {
            if (closing) { recordDropLocked(); return REFUSED; }
            if (unshippedLocked() + queuedBytes + line.length + 1 > maxBytes) {
                saturated = true;
                recordDropLocked();
                return REFUSED;
            }
            // 写盘跟不上时不让等待落盘的日志占满内存。
            if (queuedBytes > 0 && queuedBytes + line.length + 1 > queueByteLimit) { recordDropLocked(); return REFUSED; }
            Pending pending = new Pending(line, new CompletableFuture<>());
            if (!queue.offer(pending)) { recordDropLocked(); return REFUSED; }
            queuedBytes += line.length + 1L;
            return pending.done();
        }
    }

    /** 是否已满：因容量丢弃过记录且尚未消化到上限的 90% 以下，或内存中等待落盘的记录已到上限。 */
    boolean full() {
        synchronized (lock) { return saturated || unshippedLocked() + queuedBytes >= maxBytes || queuedBytes >= queueByteLimit; }
    }

    boolean idle() {
        synchronized (lock) { return queue.isEmpty() && queuedBytes == 0 && unshippedLocked() == 0; }
    }

    /** 从已发送位置起读取最多 maxLines 行、约 maxBatchBytes 字节的完整行；没有新数据时最多等待 waitMillis。 */
    Batch read(int maxLines, long maxBatchBytes, long waitMillis) throws IOException, InterruptedException {
        Position position;
        TreeMap<Long, Long> sizes;
        synchronized (lock) {
            if (unshippedLocked() == 0 && waitMillis > 0) lock.wait(waitMillis);
            position = checkpoint;
            sizes = new TreeMap<>(durableSizes);
        }
        List<byte[]> lines = new ArrayList<>();
        long batchBytes = 0;
        while (lines.size() < maxLines && batchBytes < maxBatchBytes) {
            Long size = sizes.get(position.segment());
            if (size == null || position.offset() >= size) {
                Long next = sizes.higherKey(position.segment());
                if (next == null) break;
                position = new Position(next, 0);
                continue;
            }
            try (FileChannel channel = FileChannel.open(segmentPath(position.segment()), StandardOpenOption.READ)) {
                channel.position(position.offset());
                InputStream in = new BufferedInputStream(Channels.newInputStream(channel), 1 << 16);
                long offset = position.offset();
                ByteArrayOutputStream line = new ByteArrayOutputStream();
                while (offset < size && lines.size() < maxLines && batchBytes < maxBatchBytes) {
                    int b = in.read();
                    if (b < 0) break;
                    offset++;
                    if (b == '\n') {
                        byte[] bytes = line.toByteArray();
                        line.reset();
                        if (bytes.length > 0) { lines.add(bytes); batchBytes += bytes.length; }
                    } else line.write(b);
                }
                position = new Position(position.segment(), offset - line.size());
            }
        }
        return new Batch(lines, position);
    }

    /** 这一批已写入数据库：持久化新位置，删除之前已发完的分段。 */
    void commit(Position end) throws IOException {
        Path temporary = directory.resolve("checkpoint.tmp");
        try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer bytes = ByteBuffer.wrap((end.segment() + " " + end.offset() + "\n").getBytes(StandardCharsets.US_ASCII));
            while (bytes.hasRemaining()) channel.write(bytes);
            channel.force(true);
        }
        Files.move(temporary, checkpointFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        forceDirectory();
        List<Long> finished = new ArrayList<>();
        synchronized (lock) {
            checkpoint = end;
            if (saturated && unshippedLocked() + queuedBytes < maxBytes * 9 / 10) saturated = false;
            for (Long segment : durableSizes.headMap(end.segment(), false).keySet()) if (segment != currentSegment) finished.add(segment);
            for (Long segment : finished) durableSizes.remove(segment);
        }
        for (Long segment : finished) Files.deleteIfExists(segmentPath(segment));
    }

    Map<String, Object> status() {
        synchronized (lock) {
            Map<String, Object> status = new LinkedHashMap<>();
            status.put("unshippedBytes", unshippedLocked() + queuedBytes);
            status.put("maxBytes", maxBytes);
            status.put("full", saturated || unshippedLocked() + queuedBytes >= maxBytes);
            status.put("droppedCount", dropped);
            status.put("firstDroppedAt", firstDroppedAt == null ? null : firstDroppedAt.toString());
            status.put("lastDroppedAt", lastDroppedAt == null ? null : lastDroppedAt.toString());
            status.put("writeFailures", writeFailures);
            status.put("segments", durableSizes.size());
            return status;
        }
    }

    @Override public void close() {
        synchronized (lock) { closing = true; lock.notifyAll(); }
        try { writer.join(TimeUnit.SECONDS.toMillis(10)); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        synchronized (lock) {
            try { if (current != null) current.close(); }
            catch (IOException ignored) { /* 已强制落盘的内容不受影响 */ }
        }
    }

    private void writeLoop() {
        List<Pending> drained = new ArrayList<>(DRAIN_LIMIT);
        while (true) {
            try {
                Pending first = queue.poll(200, TimeUnit.MILLISECONDS);
                if (first == null) {
                    if (closing) return;
                    continue;
                }
                drained.clear();
                drained.add(first);
                queue.drainTo(drained, DRAIN_LIMIT - 1);
                long bytes = 0;
                for (Pending pending : drained) bytes += pending.line().length + 1L;
                boolean written = false;
                try {
                    append(drained);
                    written = true;
                } catch (IOException failure) {
                    synchronized (lock) {
                        writeFailures++;
                        dropped += drained.size();
                        lastDroppedAt = clock.instant();
                        if (firstDroppedAt == null) firstDroppedAt = lastDroppedAt;
                    }
                    LOG.error("call-log spool write failed; {} records dropped", drained.size(), failure);
                    reopenAfterFailure();
                } finally {
                    synchronized (lock) { queuedBytes -= bytes; lock.notifyAll(); }
                    for (Pending pending : drained) pending.done().complete(written);
                }
            } catch (InterruptedException interrupted) {
                if (closing) return;
            }
        }
    }

    private void append(List<Pending> lines) throws IOException {
        synchronized (lock) {
            if (current == null) openSegment(currentSegment);
        }
        for (Pending pending : lines) {
            byte[] line = pending.line();
            long size = current.size();
            if (size > 0 && size + line.length + 1 > segmentBytes) {
                current.force(false);
                long finishedSize = current.size();
                synchronized (lock) { durableSizes.put(currentSegment, finishedSize); }
                current.close();
                synchronized (lock) { openSegment(currentSegment + 1); }
            }
            ByteBuffer buffer = ByteBuffer.allocate(line.length + 1).put(line).put((byte) '\n').flip();
            while (buffer.hasRemaining()) current.write(buffer);
        }
        current.force(false);
        long size = current.size();
        synchronized (lock) { durableSizes.put(currentSegment, size); }
    }

    private void openSegment(long segment) throws IOException {
        currentSegment = segment;
        current = FileChannel.open(segmentPath(segment), StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
        durableSizes.putIfAbsent(segment, current.size());
        forceDirectory();
    }

    private void reopenAfterFailure() {
        synchronized (lock) {
            try { if (current != null) current.close(); } catch (IOException ignored) { /* 下面换新分段 */ }
            current = null;
            currentSegment = currentSegment + 1;
        }
    }

    private void recover() throws IOException {
        List<Long> segments = new ArrayList<>();
        try (var files = Files.list(directory)) {
            files.filter(path -> SEGMENT.matcher(path.getFileName().toString()).matches())
                    .forEach(path -> segments.add(Long.parseLong(path.getFileName().toString().substring(0, 20))));
        }
        segments.sort(null);
        Position saved = readCheckpoint();
        long first = segments.isEmpty() ? 0 : segments.getFirst();
        if (saved == null || saved.segment() < first) saved = new Position(first, 0);
        for (long segment : segments) {
            Path path = segmentPath(segment);
            if (segment < saved.segment()) { Files.deleteIfExists(path); continue; }
            durableSizes.put(segment, truncateIncompleteLine(path));
        }
        // 每次启动从新分段开始追加，旧分段保持只读。
        currentSegment = segments.isEmpty() ? Math.max(saved.segment(), 0) : segments.getLast() + 1;
        // commit 从不删除位置所在的分段；它不在了只能是被外部删除，从现存最早的分段开头重发（写库按主键去重）。
        if (!durableSizes.containsKey(saved.segment()))
            saved = new Position(durableSizes.isEmpty() ? currentSegment : durableSizes.firstKey(), 0);
        checkpoint = saved;
    }

    /** 进程崩溃时最后一行可能只写了一半：截到最后一个换行。 */
    private static long truncateIncompleteLine(Path path) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            long size = channel.size();
            long end = size;
            ByteBuffer one = ByteBuffer.allocate(1);
            while (end > 0) {
                one.clear();
                channel.read(one, end - 1);
                if (one.get(0) == '\n') break;
                end--;
            }
            if (end < size) { channel.truncate(end); channel.force(true); }
            return end;
        }
    }

    private Position readCheckpoint() throws IOException {
        if (!Files.exists(checkpointFile)) return null;
        String[] parts = Files.readString(checkpointFile, StandardCharsets.US_ASCII).trim().split(" ");
        if (parts.length != 2) return null;
        try { return new Position(Long.parseLong(parts[0]), Long.parseLong(parts[1])); }
        catch (NumberFormatException damaged) { return null; }
    }

    private long unshippedLocked() {
        long total = 0;
        for (Map.Entry<Long, Long> entry : durableSizes.tailMap(checkpoint.segment(), true).entrySet()) {
            total += entry.getValue();
            if (entry.getKey() == checkpoint.segment()) total -= checkpoint.offset();
        }
        return Math.max(0, total);
    }

    private void recordDropLocked() {
        dropped++;
        lastDroppedAt = clock.instant();
        if (firstDroppedAt == null) firstDroppedAt = lastDroppedAt;
        if (lastDropWarning == null || lastDroppedAt.isAfter(lastDropWarning.plusSeconds(60))) {
            lastDropWarning = lastDroppedAt;
            LOG.warn("call-log spool is full ({} bytes); dropping call logs, {} dropped so far", maxBytes, dropped);
        }
    }

    private Path segmentPath(long segment) { return directory.resolve(String.format("%020d.seg", segment)); }

    private void forceDirectory() {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) { channel.force(true); }
        catch (IOException unsupported) { /* 部分文件系统不支持目录 fsync */ }
    }
}
