package com.lingye.server.idempotency;

import com.lingye.server.contract.ResponseBudget;

/**
 * Capacity includes unknown claims and completed keys still inside the retention window.
 * The first three values seed a new store only: once it exists, the persisted capacity governs every process and changes
 * only through {@link InvocationIdempotency#reconfigure}. {@code maxResponseBytes} is also this process's own response
 * ceiling and must not exceed the persisted one. Retention, lock wait and resolve age are per process.
 */
public record IdempotencyLimits(int maxRecords, long maxStoredBytes, int maxResponseBytes, int lockTimeoutMillis, int retentionHours,
                                int resolveMinAgeMinutes) {
    static final long RECORD_OVERHEAD = 1024;
    public static final int DEFAULT_RETENTION_HOURS = 24;
    /** Longer than the largest endpoint timeout (3600 s), so a claim old enough to resolve is no longer executing. */
    public static final int DEFAULT_RESOLVE_MIN_AGE_MINUTES = 65;

    public IdempotencyLimits {
        if (!validCapacity(maxRecords, maxStoredBytes, maxResponseBytes) || lockTimeoutMillis < 1 || lockTimeoutMillis > 5000
                || retentionHours < 1 || retentionHours > 8760 || resolveMinAgeMinutes < 1 || resolveMinAgeMinutes > 10080)
            throw new IllegalArgumentException("幂等容量、等待、保留期或人工处置间隔配置超出允许范围");
    }

    public IdempotencyLimits(int maxRecords, long maxStoredBytes, int maxResponseBytes, int lockTimeoutMillis, int retentionHours) {
        this(maxRecords, maxStoredBytes, maxResponseBytes, lockTimeoutMillis, retentionHours, DEFAULT_RESOLVE_MIN_AGE_MINUTES);
    }

    public IdempotencyLimits(int maxRecords, long maxStoredBytes, int maxResponseBytes, int lockTimeoutMillis) {
        this(maxRecords, maxStoredBytes, maxResponseBytes, lockTimeoutMillis, DEFAULT_RETENTION_HOURS);
    }

    static boolean validCapacity(long maxRecords, long maxStoredBytes, long maxResponseBytes) {
        return maxRecords >= 1 && maxRecords <= 1_000_000 && maxStoredBytes >= 1024 && maxStoredBytes <= (1L << 40)
                && maxResponseBytes >= 1 && maxResponseBytes <= 16 * 1024 * 1024;
    }

    public static IdempotencyLimits configured() {
        return new IdempotencyLimits(integerSetting("maxRecords", "LINGYE_IDEMPOTENCY_MAX_RECORDS", 10_000),
                setting("maxStoredBytes", "LINGYE_IDEMPOTENCY_MAX_STORED_BYTES", 256L * 1024 * 1024),
                integerSetting("maxResponseBytes", "LINGYE_IDEMPOTENCY_MAX_RESPONSE_BYTES", ResponseBudget.configured().maxBytes()),
                integerSetting("lockTimeoutMillis", "LINGYE_IDEMPOTENCY_LOCK_TIMEOUT_MS", 250),
                integerSetting("retentionHours", "LINGYE_IDEMPOTENCY_RETENTION_HOURS", DEFAULT_RETENTION_HOURS),
                integerSetting("resolveMinAgeMinutes", "LINGYE_IDEMPOTENCY_RESOLVE_MIN_AGE_MINUTES", DEFAULT_RESOLVE_MIN_AGE_MINUTES));
    }

    private static long setting(String property, String environment, long fallback) {
        String raw = System.getProperty("lingye.idempotency." + property, System.getenv(environment));
        if (raw == null || raw.isBlank()) return fallback;
        try { return Long.parseLong(raw); } catch (NumberFormatException error) { throw new IllegalArgumentException(environment + " 必须为整数"); }
    }

    private static int integerSetting(String property, String environment, long fallback) {
        long value = setting(property, environment, fallback);
        if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) throw new IllegalArgumentException(environment + " 超出整数范围");
        return (int)value;
    }

    /** A completed record may be purged once it is older than this, measured from its completion time. */
    long retentionMillis() { return retentionHours * 3_600_000L; }
    long resolveMinAgeMillis() { return resolveMinAgeMinutes * 60_000L; }
    long reservationBytes() { return reservationBytes(maxResponseBytes); }
    /** Worst-case bytes of one claim when the store allows responses of {@code maxResponseBytes}. */
    static long reservationBytes(long maxResponseBytes) { return RECORD_OVERHEAD + cipherBytes(maxResponseBytes); }
    static long cipherBytes(long plainBytes) { return ((plainBytes + 28 + 2) / 3) * 4; }
}
