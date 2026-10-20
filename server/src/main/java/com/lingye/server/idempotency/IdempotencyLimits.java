package com.lingye.server.idempotency;

import com.lingye.server.contract.ResponseBudget;

/** Capacity includes permanent key tombstones and reservations for all admitted attempts. */
public record IdempotencyLimits(int maxRecords, long maxStoredBytes, int maxResponseBytes, int lockTimeoutMillis) {
    static final long RECORD_OVERHEAD = 1024;

    public IdempotencyLimits {
        if (maxRecords < 1 || maxRecords > 1_000_000 || maxStoredBytes < 1024 || maxStoredBytes > (1L << 40)
                || maxResponseBytes < 1 || maxResponseBytes > 16 * 1024 * 1024 || lockTimeoutMillis < 1 || lockTimeoutMillis > 5000)
            throw new IllegalArgumentException("幂等容量或等待配置超出允许范围");
    }

    public static IdempotencyLimits configured() {
        return new IdempotencyLimits(integerSetting("maxRecords", "LINGYE_IDEMPOTENCY_MAX_RECORDS", 10_000),
                setting("maxStoredBytes", "LINGYE_IDEMPOTENCY_MAX_STORED_BYTES", 256L * 1024 * 1024),
                integerSetting("maxResponseBytes", "LINGYE_IDEMPOTENCY_MAX_RESPONSE_BYTES", ResponseBudget.configured().maxBytes()),
                integerSetting("lockTimeoutMillis", "LINGYE_IDEMPOTENCY_LOCK_TIMEOUT_MS", 250));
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

    long reservationBytes() { return RECORD_OVERHEAD + cipherBytes(maxResponseBytes); }
    static long cipherBytes(long plainBytes) { return ((plainBytes + 28 + 2) / 3) * 4; }
    int maxLineChars() { return (int) (cipherBytes(maxResponseBytes) + RECORD_OVERHEAD); }
}
