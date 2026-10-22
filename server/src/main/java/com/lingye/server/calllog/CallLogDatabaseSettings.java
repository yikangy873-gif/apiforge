package com.lingye.server.calllog;

import java.net.InetAddress;
import java.time.Duration;
import java.time.ZoneId;
import java.util.regex.Pattern;

/**
 * 调用日志写入 PostgreSQL 的配置（docs/设计/2026-10-22-调用日志存储方案.md）。
 * 每项先读系统属性 lingye.callLog.*，再读环境变量；连接默认复用元库 LINGYE_META_*。
 * LINGYE_CALL_LOG_STORE 不是 postgres 时返回 null，调用日志只写现有文件。
 */
public record CallLogDatabaseSettings(String url, String user, String password, String schema, int poolSize,
                                      int retentionDays, int payloadRetentionDays, long spoolMaxBytes,
                                      boolean rejectWhenFull, int maintenanceHour, int futureDays, ZoneId zone,
                                      Duration lockTimeout, String instance) {
    private static final Pattern IDENTIFIER = Pattern.compile("[a-z_][a-z0-9_]{0,62}");

    public CallLogDatabaseSettings {
        if (url == null || url.isBlank()) throw new IllegalArgumentException("调用日志库缺少连接地址");
        if (schema == null || !IDENTIFIER.matcher(schema).matches()) throw new IllegalArgumentException("调用日志模式名只能是小写字母、数字和下划线");
        if (poolSize < 1 || poolSize > 32) throw new IllegalArgumentException("调用日志连接池大小必须在 1–32");
        if (retentionDays < 1 || retentionDays > 3650) throw new IllegalArgumentException("调用日志保留天数必须在 1–3650");
        if (payloadRetentionDays < 1 || payloadRetentionDays > retentionDays) throw new IllegalArgumentException("报文保留天数必须在 1 到日志保留天数之间");
        if (spoolMaxBytes < 1024 * 1024) throw new IllegalArgumentException("调用日志本地缓冲至少 1 MiB");
        if (maintenanceHour < 0 || maintenanceHour > 23) throw new IllegalArgumentException("分区清理时刻必须在 0–23");
        if (futureDays < 1 || futureDays > 31) throw new IllegalArgumentException("提前建分区天数必须在 1–31");
        if (lockTimeout.isNegative() || lockTimeout.isZero()) throw new IllegalArgumentException("分区维护锁等待必须大于 0");
    }

    public static CallLogDatabaseSettings configured() {
        if (!"postgres".equalsIgnoreCase(value("store", "LINGYE_CALL_LOG_STORE", ""))) return null;
        String onFull = value("onBufferFull", "LINGYE_CALL_LOG_ON_BUFFER_FULL", "drop");
        if (!onFull.equals("drop") && !onFull.equals("reject")) throw new IllegalArgumentException("LINGYE_CALL_LOG_ON_BUFFER_FULL 只能是 drop 或 reject");
        int retention = (int) number("retentionDays", "LINGYE_CALL_LOG_RETENTION_DAYS", 60);
        return new CallLogDatabaseSettings(
                value("dbUrl", "LINGYE_CALL_LOG_DB_URL", value("metaUrl", "LINGYE_META_URL", "")),
                value("dbUser", "LINGYE_CALL_LOG_DB_USER", value("metaUser", "LINGYE_META_USER", "")),
                value("dbPassword", "LINGYE_CALL_LOG_DB_PASSWORD", value("metaPassword", "LINGYE_META_PASSWORD", "")),
                value("schema", "LINGYE_CALL_LOG_SCHEMA", "call_log"),
                (int) number("poolSize", "LINGYE_CALL_LOG_POOL_SIZE", 4),
                retention,
                (int) number("payloadRetentionDays", "LINGYE_CALL_LOG_PAYLOAD_RETENTION_DAYS", retention),
                number("spoolMaxBytes", "LINGYE_CALL_LOG_SPOOL_MAX_BYTES", 10L * 1024 * 1024 * 1024),
                onFull.equals("reject"),
                (int) number("maintenanceHour", "LINGYE_CALL_LOG_MAINTENANCE_HOUR", 3),
                (int) number("futureDays", "LINGYE_CALL_LOG_FUTURE_DAYS", 7),
                ZoneId.of(value("zone", "LINGYE_CALL_LOG_ZONE", "Asia/Shanghai")),
                Duration.ofMillis(number("lockTimeoutMs", "LINGYE_CALL_LOG_LOCK_TIMEOUT_MS", 2000)),
                value("instance", "LINGYE_INSTANCE_ID", hostName()));
    }

    private static String value(String property, String environment, String fallback) {
        String raw = System.getProperty("lingye.callLog." + property, System.getenv(environment));
        return raw == null || raw.isBlank() ? fallback : raw.trim();
    }

    private static long number(String property, String environment, long fallback) {
        String raw = value(property, environment, "");
        if (raw.isEmpty()) return fallback;
        try { return Long.parseLong(raw); }
        catch (NumberFormatException error) { throw new IllegalArgumentException(environment + " 必须为整数", error); }
    }

    private static String hostName() {
        try { return InetAddress.getLocalHost().getHostName(); }
        catch (Exception unknown) { return "unknown"; }
    }

    @Override public String toString() {
        return "CallLogDatabaseSettings[url=" + url + ", user=" + user + ", schema=" + schema + ", poolSize=" + poolSize + "]";
    }
}
