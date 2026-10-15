package com.lingye.server.http;

import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** Transport bounds apply before a request has a route and can enter an application lane. */
public final class HttpTransport {
    private HttpTransport() {}

    public static int setting(String property, String environment, int fallback) {
        String value = System.getProperty("lingye.http." + property);
        if (value == null || value.isBlank()) value = System.getenv("LINGYE_HTTP_" + environment);
        int result = value == null || value.isBlank() ? fallback : Integer.parseInt(value);
        if (result < 1) throw new IllegalArgumentException("HTTP transport limits must be positive: " + property);
        return result;
    }

    /**
     * The JDK captures these process-wide settings when its first HttpServer is constructed.
     * Call before that point (including embedded deployments); configure JVM properties at startup.
     * No drain is safe: incomplete requests close their connection instead of reading peer bytes.
     */
    public static void configureJdk() {
        boundedJdkProperty("jdk.httpserver.maxConnections", setting("maxConnections", "MAX_CONNECTIONS", 256));
        boundedJdkProperty("sun.net.httpserver.maxReqTime", setting("readTimeoutSeconds", "READ_TIMEOUT_SECONDS", 10));
        // JDK response time includes SQL execution. Preserve the supported 3600-second SQL budget.
        boundedJdkProperty("sun.net.httpserver.maxRspTime", 3660);
        System.setProperty("sun.net.httpserver.drainAmount", "0");
    }

    private static void boundedJdkProperty(String name, int fallback) {
        String existing = System.getProperty(name);
        if (existing != null && Long.parseLong(existing) < 1)
            throw new IllegalArgumentException("A finite positive HTTP transport bound is required: " + name);
        if (existing == null) System.setProperty(name, Integer.toString(fallback));
    }

    public static ExecutorService executor(RequestAdmission.Limits limits) {
        int lanes = Math.addExact(Math.addExact(limits.management(), limits.execution()), Math.addExact(limits.published(), limits.metadata()));
        int capacity = setting("transportLimit", "TRANSPORT_LIMIT", Math.addExact(lanes, 32));
        if (capacity <= lanes) throw new IllegalArgumentException("HTTP transport capacity must exceed the sum of lane capacities");
        return new BoundedExecutor(capacity);
    }

    /** No task queue and no caller-runs: HttpServer closes connections rejected before parsing. */
    private static final class BoundedExecutor extends AbstractExecutorService {
        private final Semaphore slots;
        private final ExecutorService workers = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("lingye-http-", 0).factory());
        BoundedExecutor(int capacity) { slots = new Semaphore(capacity); }
        @Override public void execute(Runnable command) {
            if (!slots.tryAcquire()) throw new RejectedExecutionException("HTTP transport busy");
            try { workers.execute(() -> { try { command.run(); } finally { slots.release(); } }); }
            catch (RuntimeException error) { slots.release(); throw error; }
        }
        @Override public void shutdown() { workers.shutdown(); }
        @Override public List<Runnable> shutdownNow() { return workers.shutdownNow(); }
        @Override public boolean isShutdown() { return workers.isShutdown(); }
        @Override public boolean isTerminated() { return workers.isTerminated(); }
        @Override public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException { return workers.awaitTermination(timeout, unit); }
    }
}
