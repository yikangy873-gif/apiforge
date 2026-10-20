package com.lingye.server.cache;

import java.time.Duration;

/** Environment-backed configuration for the published route cache. */
public final class PublishedRouteCacheConfig {
    public enum Mode { DISABLED, REDIS }

    private final Mode mode;
    private final String url;
    private final String prefix;
    private final Duration ttl;
    private final Duration commandTimeout;
    private final Duration lease;
    private final Duration leaseWait;
    private final Duration failureBackoff;
    private final int batchSize;
    private final Duration cleanupGrace;
    private final int cleanupBatchSize;
    private final Duration recoveryInterval;

    public PublishedRouteCacheConfig(Mode mode, String url, String prefix, Duration ttl,
                                     Duration commandTimeout, Duration lease, Duration leaseWait,
                                     Duration failureBackoff) {
        this(mode, url, prefix, ttl, commandTimeout, lease, leaseWait, failureBackoff, 200);
    }

    public PublishedRouteCacheConfig(Mode mode, String url, String prefix, Duration ttl,
                                     Duration commandTimeout, Duration lease, Duration leaseWait,
                                     Duration failureBackoff, int batchSize) {
        this(mode, url, prefix, ttl, commandTimeout, lease, leaseWait, failureBackoff, batchSize,
                Duration.ofSeconds(60), 128, Duration.ofSeconds(5));
    }

    public PublishedRouteCacheConfig(Mode mode, String url, String prefix, Duration ttl,
                                     Duration commandTimeout, Duration lease, Duration leaseWait,
                                     Duration failureBackoff, int batchSize, Duration cleanupGrace,
                                     int cleanupBatchSize, Duration recoveryInterval) {
        this.cleanupGrace = requireNonNegative(cleanupGrace, "旧缓存读取宽限期");
        if (cleanupBatchSize < 1 || cleanupBatchSize > 2000) throw new IllegalArgumentException("清理批量必须在 1 到 2000 之间");
        this.cleanupBatchSize = cleanupBatchSize;
        this.recoveryInterval = requirePositive(recoveryInterval, "恢复间隔");
        this.mode = mode == null ? Mode.DISABLED : mode;
        this.url = url == null ? "" : url.trim();
        this.prefix = prefix == null || prefix.isBlank() ? "lingye:published-route:v1:" : prefix;
        this.ttl = requireNonNegative(ttl, "TTL");
        this.commandTimeout = requirePositive(commandTimeout, "命令超时");
        this.lease = requirePositive(lease, "租约");
        this.leaseWait = requireNonNegative(leaseWait, "租约等待");
        this.failureBackoff = requireNonNegative(failureBackoff, "失败冷却");
        if (batchSize < 1 || batchSize > 2000) throw new IllegalArgumentException("批量大小必须在 1 到 2000 之间");
        this.batchSize = batchSize;
        if (this.mode == Mode.REDIS && this.url.isBlank()) throw new IllegalStateException("Redis 模式缺少 LINGYE_ROUTE_CACHE_URL");
        if (!this.ttl.isZero() && this.ttl.compareTo(this.lease) < 0) throw new IllegalStateException("缓存 TTL 不能小于租约时长");
    }

    public static PublishedRouteCacheConfig disabled() {
        return new PublishedRouteCacheConfig(Mode.DISABLED, "", "lingye:published-route:v1:",
                Duration.ZERO, Duration.ofMillis(100), Duration.ofSeconds(2), Duration.ofMillis(500), Duration.ofSeconds(5));
    }

    public static PublishedRouteCacheConfig fromEnvironment() {
        String rawMode = env("LINGYE_ROUTE_CACHE_MODE", "disabled");
        Mode mode = "redis".equalsIgnoreCase(rawMode) ? Mode.REDIS : "disabled".equalsIgnoreCase(rawMode) ? Mode.DISABLED : invalidMode(rawMode);
        return new PublishedRouteCacheConfig(mode, env("LINGYE_ROUTE_CACHE_URL", ""),
                env("LINGYE_ROUTE_CACHE_PREFIX", "lingye:published-route:v1:"),
                seconds("LINGYE_ROUTE_CACHE_TTL_SECONDS", 0, true),
                millis("LINGYE_ROUTE_CACHE_COMMAND_TIMEOUT_MS", 100, false),
                seconds("LINGYE_ROUTE_CACHE_LEASE_SECONDS", 2, false),
                millis("LINGYE_ROUTE_CACHE_LEASE_WAIT_MS", 500, true),
                millis("LINGYE_ROUTE_CACHE_FAILURE_BACKOFF_MS", 5000, true),
                integer("LINGYE_ROUTE_CACHE_BATCH_SIZE", 200),
                seconds("LINGYE_ROUTE_CACHE_CLEANUP_GRACE_SECONDS", 60, true),
                integer("LINGYE_ROUTE_CACHE_CLEANUP_BATCH_SIZE", 128),
                millis("LINGYE_ROUTE_CACHE_RECOVERY_INTERVAL_MS", 5000, false));
    }

    private static Mode invalidMode(String value) { throw new IllegalStateException("LINGYE_ROUTE_CACHE_MODE 只能是 disabled 或 redis"); }
    private static String env(String name, String fallback) { String value = System.getenv(name); return value == null || value.isBlank() ? fallback : value.trim(); }
    private static Duration seconds(String name, long fallback, boolean zeroAllowed) { return Duration.ofSeconds(number(name, fallback, zeroAllowed)); }
    private static Duration millis(String name, long fallback, boolean zeroAllowed) { return Duration.ofMillis(number(name, fallback, zeroAllowed)); }
    private static long number(String name, long fallback, boolean zeroAllowed) {
        String raw = System.getenv(name);
        if (raw == null || raw.isBlank()) return fallback;
        try {
            long value = Long.parseLong(raw.trim());
            if (value < 0 || (!zeroAllowed && value == 0)) throw new IllegalStateException(name + " 必须为正数");
            return value;
        } catch (NumberFormatException error) { throw new IllegalStateException(name + " 必须是整数"); }
    }
    private static int integer(String name, int fallback) {
        String raw = System.getenv(name);
        if (raw == null || raw.isBlank()) return fallback;
        try { return Integer.parseInt(raw.trim()); }
        catch (NumberFormatException error) { throw new IllegalStateException(name + " 必须是整数"); }
    }
    private static Duration requirePositive(Duration value, String label) { if (value == null || value.isZero() || value.isNegative()) throw new IllegalArgumentException(label + "必须为正数"); return value; }
    private static Duration requireNonNegative(Duration value, String label) { if (value == null || value.isNegative()) throw new IllegalArgumentException(label + "不能为负数"); return value; }

    public Mode mode() { return mode; }
    public boolean enabled() { return mode == Mode.REDIS; }
    public String url() { return url; }
    public String prefix() { return prefix; }
    public Duration ttl() { return ttl; }
    public Duration commandTimeout() { return commandTimeout; }
    public Duration lease() { return lease; }
    public Duration leaseWait() { return leaseWait; }
    public Duration failureBackoff() { return failureBackoff; }
    public int batchSize() { return batchSize; }
    public Duration cleanupGrace() { return cleanupGrace; }
    public int cleanupBatchSize() { return cleanupBatchSize; }
    public Duration recoveryInterval() { return recoveryInterval; }
}
