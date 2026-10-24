package com.lingye.server.calllog;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;

/**
 * 按天分区的创建与删除（PostgreSQL 12 兼容）：每个 DDL 单独一个事务，先取 advisory 锁（多实例只有一个执行），
 * 再设 lock_timeout，拿不到表锁就放弃、下次再试。12 没有 DETACH CONCURRENTLY，过期分区先 DETACH 再 DROP。
 */
final class CallLogPartitions {
    static final List<String> TABLES = List.of("invocation", "payload", "rejection_minute");
    private static final long ADVISORY_KEY = 0x6c696e6779654c47L; // "lingyeLG"
    private static final DateTimeFormatter SUFFIX = DateTimeFormatter.BASIC_ISO_DATE;

    private final CallLogDatabaseSettings settings;
    private final DataSource dataSource;

    CallLogPartitions(CallLogDatabaseSettings settings, DataSource dataSource) {
        this.settings = settings;
        this.dataSource = dataSource;
    }

    /** 确保 [from, to] 每天都有分区；返回新建的分区数。另一实例正在维护时不做任何事。 */
    int ensure(LocalDate from, LocalDate to) throws SQLException {
        int created = 0;
        for (LocalDate day = from; !day.isAfter(to); day = day.plusDays(1)) {
            for (String table : TABLES) {
                String partition = partitionName(table, day);
                String sql = "CREATE TABLE IF NOT EXISTS " + qualified(partition) + " PARTITION OF " + qualified(table)
                        + " FOR VALUES FROM ('" + day.atStartOfDay(settings.zone()).toOffsetDateTime()
                        + "') TO ('" + day.plusDays(1).atStartOfDay(settings.zone()).toOffsetDateTime() + "')";
                Boolean done = locked(statement -> {
                    if (exists(statement.getConnection(), partition)) return false;
                    statement.execute(sql);
                    return true;
                });
                if (done == null) return created;
                if (done) created++;
            }
        }
        return created;
    }

    /**
     * 删除超过保留期的分区；返回删除的分区名。拿不到锁的分区留到下次。
     * 先单独一个事务 DETACH（只这一步锁父表，毫秒级），再单独一个事务 DROP 已脱离的表：直接 DROP 分区会在删文件期间
     * 一直持有父表排他锁（第 4 批压测：一天 500 万条的摘要分区 3.6 秒），挡住写库与查询。
     * 两步之间崩溃留下的已脱离旧表按表名也能找到，下次一并删除。
     */
    List<String> dropExpired(LocalDate today) throws SQLException {
        List<String> dropped = new ArrayList<>();
        for (String table : TABLES) {
            int keep = "payload".equals(table) ? settings.payloadRetentionDays() : settings.retentionDays();
            LocalDate cutoff = today.minusDays(keep);
            List<String> attached = partitions(table);
            for (String partition : dailyTables(table)) {
                LocalDate day = dayOf(table, partition);
                if (day == null || !day.isBefore(cutoff)) continue;
                if (attached.contains(partition)) {
                    Boolean detached = locked(statement -> {
                        statement.execute("ALTER TABLE " + qualified(table) + " DETACH PARTITION " + qualified(partition));
                        return true;
                    });
                    if (!Boolean.TRUE.equals(detached)) continue;
                }
                Boolean done = locked(statement -> {
                    statement.execute("DROP TABLE IF EXISTS " + qualified(partition));
                    return true;
                });
                if (Boolean.TRUE.equals(done)) dropped.add(partition);
            }
        }
        return dropped;
    }

    /** 模式里按“表名_yyyyMMdd”命名的普通表，含仍挂在父表上的分区与已脱离未删的旧表。 */
    private List<String> dailyTables(String table) throws SQLException {
        List<String> names = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
                             + "WHERE n.nspname = ? AND c.relkind = 'r' AND c.relname ~ ? ORDER BY c.relname")) {
            statement.setString(1, settings.schema());
            statement.setString(2, "^" + table + "_[0-9]{8}$");
            try (ResultSet rows = statement.executeQuery()) { while (rows.next()) names.add(rows.getString(1)); }
        }
        return names;
    }

    List<String> partitions(String table) throws SQLException {
        List<String> names = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT c.relname FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid JOIN pg_class p ON p.oid = i.inhparent "
                             + "JOIN pg_namespace n ON n.oid = p.relnamespace WHERE n.nspname = ? AND p.relname = ? ORDER BY c.relname")) {
            statement.setString(1, settings.schema());
            statement.setString(2, table);
            try (ResultSet rows = statement.executeQuery()) { while (rows.next()) names.add(rows.getString(1)); }
        }
        return names;
    }

    static String partitionName(String table, LocalDate day) { return table + "_" + SUFFIX.format(day); }

    static LocalDate dayOf(String table, String partition) {
        Matcher matcher = Pattern.compile(Pattern.quote(table) + "_(\\d{8})").matcher(partition);
        if (!matcher.matches()) return null;
        try { return LocalDate.parse(matcher.group(1), SUFFIX); }
        catch (RuntimeException invalid) { return null; }
    }

    private boolean exists(Connection connection, String partition) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = ? AND c.relname = ?")) {
            statement.setString(1, settings.schema());
            statement.setString(2, partition);
            try (ResultSet rows = statement.executeQuery()) { return rows.next(); }
        }
    }

    private String qualified(String name) { return settings.schema() + "." + name; }

    private interface Work { boolean run(Statement statement) throws SQLException; }

    /** 返回 null 表示另一实例持有维护锁；拿不到表锁（lock_timeout）按失败抛出。 */
    private Boolean locked(Work work) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement()) {
                try (ResultSet lock = statement.executeQuery("SELECT pg_try_advisory_xact_lock(" + ADVISORY_KEY + ")")) {
                    lock.next();
                    if (!lock.getBoolean(1)) { connection.rollback(); return null; }
                }
                statement.execute("SET LOCAL lock_timeout = '" + settings.lockTimeout().toMillis() + "ms'");
                boolean done = work.run(statement);
                connection.commit();
                return done;
            } catch (SQLException | RuntimeException failure) {
                connection.rollback();
                throw failure;
            }
        }
    }
}
