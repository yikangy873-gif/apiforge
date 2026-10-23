package com.lingye.server.calllog;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import javax.sql.DataSource;

/**
 * 拒绝计数（方案第 8 节）：404 / 405 / 协议不符 / 429 繁忙等不逐条记录，在内存里按“分钟 × 入口 × 原因 × 接口”累计，
 * 由写库线程定期 upsert 到 call_log.rejection_minute。只写已经过去一分钟以上的分钟，避免与正在累加的计数争用；
 * 写库失败时计数放回内存下次再写。内存最多保留 MAX_KEYS 个组合，超出的只计入 overflow。
 */
final class CallLogRejections {
    private static final int MAX_KEYS = 50_000;

    record Key(Instant minute, String channel, String reason, String endpointId) {}

    private final ConcurrentHashMap<Key, LongAdder> counts = new ConcurrentHashMap<>();
    private final AtomicLong overflow = new AtomicLong();
    private final AtomicLong flushed = new AtomicLong();

    void record(Instant at, String channel, String reason, String endpointId) {
        if (reason == null || reason.isBlank()) return;
        Key key = new Key(at.truncatedTo(ChronoUnit.MINUTES), channel == null ? "" : channel, reason,
                endpointId == null ? "" : endpointId);
        LongAdder adder = counts.get(key);
        if (adder == null) {
            if (counts.size() >= MAX_KEYS) { overflow.incrementAndGet(); return; }
            adder = counts.computeIfAbsent(key, ignored -> new LongAdder());
        }
        adder.increment();
    }

    /** 取出 minute 早于 before 的计数（从内存移除）。 */
    Map<Key, Long> drain(Instant before) {
        Map<Key, Long> taken = new LinkedHashMap<>();
        for (Key key : counts.keySet()) {
            if (!key.minute().isBefore(before)) continue;
            LongAdder adder = counts.remove(key);
            if (adder != null && adder.sum() > 0) taken.put(key, adder.sum());
        }
        return taken;
    }

    /** 写库失败：放回内存，下次再写。 */
    void restore(Map<Key, Long> taken) {
        taken.forEach((key, count) -> counts.computeIfAbsent(key, ignored -> new LongAdder()).add(count));
    }

    /**
     * 写入一批计数：同一主键累加（多次写同一分钟、多实例各自一行）。分区缺失时补建后重试；
     * 超过保留期的分钟直接丢弃。
     */
    void write(Map<Key, Long> taken, DataSource dataSource, CallLogPartitions partitions, CallLogDatabaseSettings settings,
               LocalDate oldest) throws SQLException {
        Map<Key, Long> kept = new LinkedHashMap<>();
        taken.forEach((key, count) -> { if (!day(key, settings).isBefore(oldest)) kept.put(key, count); });
        if (kept.isEmpty()) return;
        try {
            upsert(kept, dataSource, settings);
        } catch (SQLException failure) {
            if (!"23514".equals(failure.getSQLState())) throw failure;
            TreeSet<LocalDate> days = new TreeSet<>();
            for (Key key : kept.keySet()) days.add(day(key, settings));
            partitions.ensure(days.first(), days.last());
            upsert(kept, dataSource, settings);
        }
        long total = 0;
        for (long count : kept.values()) total += count;
        flushed.addAndGet(total);
    }

    long overflow() { return overflow.get(); }

    long flushed() { return flushed.get(); }

    int pendingKeys() { return counts.size(); }

    private static LocalDate day(Key key, CallLogDatabaseSettings settings) {
        return LocalDate.ofInstant(key.minute(), settings.zone());
    }

    private static void upsert(Map<Key, Long> kept, DataSource dataSource, CallLogDatabaseSettings settings) throws SQLException {
        String table = settings.schema() + ".rejection_minute";
        String sql = "INSERT INTO " + table + " (minute, channel, reason, endpoint_id, server_instance, count) VALUES (?,?,?,?,?,?) "
                + "ON CONFLICT (minute, channel, reason, endpoint_id, server_instance) DO UPDATE SET count = " + "rejection_minute.count + EXCLUDED.count";
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setQueryTimeout(60);
                for (Map.Entry<Key, Long> entry : kept.entrySet()) {
                    Key key = entry.getKey();
                    statement.setObject(1, OffsetDateTime.ofInstant(key.minute(), ZoneOffset.UTC));
                    statement.setString(2, key.channel());
                    statement.setString(3, key.reason());
                    statement.setString(4, key.endpointId());
                    statement.setString(5, settings.instance());
                    statement.setLong(6, entry.getValue());
                    statement.addBatch();
                }
                statement.executeBatch();
                connection.commit();
            } catch (SQLException | RuntimeException failure) {
                connection.rollback();
                throw failure;
            }
        }
    }
}
