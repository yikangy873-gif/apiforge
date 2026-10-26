package com.lingye.server.http;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/** Independent, no-wait admission limits. A permit covers parsing, execution and response writing. */
public final class RequestAdmission {
    public enum Lane {
        MANAGEMENT("MANAGEMENT_BUSY", "管理请求繁忙，请稍后重试"),
        EXECUTION("EXECUTION_BUSY", "测试执行繁忙，请稍后重试"),
        PUBLISHED("PUBLISHED_BUSY", "接口调用繁忙，请稍后重试"),
        METADATA("METADATA_BUSY", "数据表正在加载，请稍后重试");
        private final String code;
        private final String message;
        Lane(String code, String message) { this.code = code; this.message = message; }
        public Map<String, Object> busyBody() { return Map.of("code", code, "message", message); }
    }

    public record Limits(int management, int execution, int published, int metadata, Duration drainTimeout) {
        public Limits {
            if (management < 1 || execution < 1 || published < 1 || metadata < 1)
                throw new IllegalArgumentException("HTTP concurrency limits must be positive");
            if (drainTimeout == null || drainTimeout.isNegative() || drainTimeout.compareTo(Duration.ofMinutes(5)) > 0)
                throw new IllegalArgumentException("HTTP drain timeout must be between 0 and 300 seconds");
        }
        public static Limits configured() {
            return new Limits(setting("managementLimit", "MANAGEMENT_LIMIT", 8),
                    setting("executionLimit", "EXECUTION_LIMIT", 4),
                    setting("publishedLimit", "PUBLISHED_LIMIT", 16),
                    setting("metadataLimit", "METADATA_LIMIT", 4),
                    Duration.ofMillis(setting("drainTimeoutMs", "DRAIN_TIMEOUT_MS", 10_000)));
        }
        private static int setting(String property, String environment, int fallback) {
            String value = System.getProperty("lingye.http." + property);
            if (value == null || value.isBlank()) value = System.getenv("LINGYE_HTTP_" + environment);
            return value == null || value.isBlank() ? fallback : Integer.parseInt(value);
        }
        int capacity(Lane lane) {
            return switch (lane) {
                case MANAGEMENT -> management;
                case EXECUTION -> execution;
                case PUBLISHED -> published;
                case METADATA -> metadata;
            };
        }
    }

    private final Limits limits;
    private final int[] active = new int[Lane.values().length];
    private boolean accepting = true;
    private int total;

    public RequestAdmission(Limits limits) { this.limits = limits; }
    public Limits limits() { return limits; }

    /** Only bookkeeping holds this monitor; never request parsing, SQL or response I/O. */
    public synchronized Permit tryAcquire(Lane lane) {
        if (!accepting || active[lane.ordinal()] >= limits.capacity(lane)) return null;
        active[lane.ordinal()]++;
        total++;
        return new Permit(lane);
    }

    public synchronized void stopAccepting() { accepting = false; }

    public synchronized boolean awaitDrained(Duration timeout) {
        long remaining = timeout.toNanos();
        long end = System.nanoTime() + remaining;
        while (total > 0 && remaining > 0) {
            try { java.util.concurrent.TimeUnit.NANOSECONDS.timedWait(this, remaining); }
            catch (InterruptedException error) { Thread.currentThread().interrupt(); return false; }
            remaining = end - System.nanoTime();
        }
        return total == 0;
    }

    public final class Permit implements AutoCloseable {
        private final Lane lane;
        private final AtomicBoolean released = new AtomicBoolean();
        private Permit(Lane lane) { this.lane = lane; }
        @Override public void close() {
            if (!released.compareAndSet(false, true)) return;
            synchronized (RequestAdmission.this) {
                active[lane.ordinal()]--;
                total--;
                RequestAdmission.this.notifyAll();
            }
        }
    }

    /** Unknown/custom paths must share the published budget too; matching a live route is unnecessary. */
    public static Lane lane(String method, String path) {
        if (path == null) path = "/";
        if ("/api/sql/tables".equals(path) || path.matches("/api/datasources/[^/]+/(tables|table-structure)")) return Lane.METADATA;
        if ("POST".equals(method) && ("/api/datasources/test-connection".equals(path)
                || path.matches("/api/apps/[^/]+/endpoints/[^/]+(/revisions/[^/]+)?/test")
                || path.matches("/api/apps/[^/]+/sql-assets/[^/]+/test"))) return Lane.EXECUTION;
        return management(path) ? Lane.MANAGEMENT : Lane.PUBLISHED;
    }

    public static boolean management(String path) {
        return "/api/sql/agent/status".equals(path) || "/api/sql/analyze".equals(path) || "/api/sql/tables".equals(path)
                || "/api/files".equals(path) || path.startsWith("/api/files/")
                || "/api/apps".equals(path) || path.startsWith("/api/apps/")
                || "/api/datasources".equals(path) || path.startsWith("/api/datasources/")
                || "/api/cache/published/status".equals(path) || "/api/cache/published/refresh-all".equals(path)
                || "/api/admin/call-logs".equals(path) || "/api/admin/invocations/status".equals(path) || "/api/admin/invocations/resolve".equals(path) || path.startsWith("/api/admin/infra/")
                || "/actuator".equals(path) || path.startsWith("/actuator/");
    }
}
