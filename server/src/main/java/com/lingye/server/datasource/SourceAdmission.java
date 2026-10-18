package com.lingye.server.datasource;

import com.lingye.server.RuleException;
import com.lingye.server.sql.SqlSession;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/** A stable source budget shared by current, published and historical configurations. */
public final class SourceAdmission implements AutoCloseable {
    public enum Kind { PUBLISHED, TEST }

    public record Limits(int total, int published, int test, int publishedWaiters, Duration publishedWaitTimeout) {
        public Limits {
            if (total < 3 || published < 1 || test < 1 || published > total - 1 || test > total - 2)
                throw new IllegalArgumentException("Source limits must reserve two execution slots for published calls and one for tests");
            if (publishedWaiters < 0 || publishedWaitTimeout == null || publishedWaitTimeout.isNegative()
                    || publishedWaitTimeout.compareTo(Duration.ofSeconds(30)) > 0)
                throw new IllegalArgumentException("Invalid bounded source wait");
        }

        public static Limits configured() {
            return new Limits(BusinessExecutionSettings.setting("sourceTotal", "SOURCE_TOTAL", 6),
                    BusinessExecutionSettings.setting("sourcePublished", "SOURCE_PUBLISHED", 4),
                    BusinessExecutionSettings.setting("sourceTest", "SOURCE_TEST", 2),
                    BusinessExecutionSettings.setting("sourcePublishedWaiters", "SOURCE_PUBLISHED_WAITERS", 2),
                    Duration.ofMillis(BusinessExecutionSettings.setting("sourcePublishedWaitMs", "SOURCE_PUBLISHED_WAIT_MS", 200)));
        }

        public void validatePublishedCapacity(int capacity) {
            if (capacity < 1) throw new IllegalArgumentException("Published HTTP capacity must be positive");
            if (published + publishedWaiters >= capacity)
                throw new IllegalArgumentException("A source's published executions and waiters must leave another HTTP slot available");
        }
    }

    public record Snapshot(int active, int published, int test, int waiting) {}
    private static final class State {
        int active, published, test;
        final ArrayDeque<Object> waiting = new ArrayDeque<>();
    }

    private final Limits limits;
    private final Map<String, State> sources = new HashMap<>();
    private int publishedLimit;
    private int publishedWaiters;
    private boolean closed;

    public SourceAdmission(Limits limits) {
        this.limits = limits;
        setPublishedHttpCapacity(16);
    }

    /** Applied by each HTTP entry point at startup; existing leases keep their accounting. */
    public synchronized void setPublishedHttpCapacity(int capacity) {
        if (capacity < 1) throw new IllegalArgumentException("Published HTTP capacity must be positive");
        publishedLimit = Math.min(limits.published(), Math.max(1, capacity - 1));
        publishedWaiters = Math.min(limits.publishedWaiters(), Math.max(0, capacity - publishedLimit - 1));
        notifyAll();
    }

    public synchronized int effectivePublishedLimit() { return publishedLimit; }
    public synchronized int effectivePublishedWaiters() { return publishedWaiters; }
    public Limits limits() { return limits; }

    public synchronized Lease acquire(String sourceId, Kind kind, long operationDeadline) {
        if (sourceId == null || sourceId.isBlank()) throw new IllegalArgumentException("A stable source ID is required");
        if (operationDeadline - System.nanoTime() <= 0) throw timeout();
        if (closed) throw busy();
        State state = sources.computeIfAbsent(sourceId, ignored -> new State());
        if (available(state, kind) && (kind == Kind.TEST || state.waiting.isEmpty())) return admitted(sourceId, state, kind);
        if (kind == Kind.TEST || state.waiting.size() >= publishedWaiters || limits.publishedWaitTimeout().isZero()) {
            discardIdle(sourceId, state);
            throw busy();
        }
        Object waiter = new Object();
        state.waiting.addLast(waiter);
        long waitStarted = System.nanoTime();
        long waitBudget = limits.publishedWaitTimeout().toNanos();
        try {
            while (true) {
                long now = System.nanoTime();
                if (operationDeadline - now <= 0) throw timeout();
                if (closed || state.waiting.size() > publishedWaiters) throw busy();
                long remaining = Math.min(operationDeadline - now, waitBudget - (now - waitStarted));
                if (remaining <= 0) throw busy();
                if (state.waiting.peekFirst() == waiter && available(state, kind)) {
                    state.waiting.removeFirst();
                    return admitted(sourceId, state, kind);
                }
                try { TimeUnit.NANOSECONDS.timedWait(this, remaining); }
                catch (InterruptedException error) { Thread.currentThread().interrupt(); throw timeout(); }
            }
        } finally {
            state.waiting.remove(waiter);
            discardIdle(sourceId, state);
            notifyAll();
        }
    }

    /** Acquisition failures and delegate-close failures both return the source lease. */
    public SqlSession open(String sourceId, Kind kind, long deadline, Supplier<SqlSession> opener) {
        Lease lease = acquire(sourceId, kind, deadline);
        try {
            SqlSession delegate = opener.get();
            return new SqlSession() {
                private final AtomicBoolean sessionClosed = new AtomicBoolean();
                public void setResponseEncoding(String encoding) { delegate.setResponseEncoding(encoding); }
                public void setDeadlineNanos(long deadlineNanos) { delegate.setDeadlineNanos(deadlineNanos); }
                public void begin(int timeoutSeconds) { delegate.begin(timeoutSeconds); }
                public QueryResult execute(String sql, List<Object> params, int timeoutSeconds, int maxRows) { return delegate.execute(sql, params, timeoutSeconds, maxRows); }
                public void commit() { delegate.commit(); }
                public boolean rollback() { return delegate.rollback(); }
                public void close() {
                    if (!sessionClosed.compareAndSet(false, true)) return;
                    try { delegate.close(); } finally { lease.close(); }
                }
            };
        } catch (RuntimeException | Error error) { lease.close(); throw error; }
    }

    private boolean available(State state, Kind kind) {
        return state.active < limits.total() && (kind == Kind.PUBLISHED ? state.published < publishedLimit : state.test < limits.test());
    }

    private Lease admitted(String id, State state, Kind kind) {
        state.active++;
        if (kind == Kind.PUBLISHED) state.published++; else state.test++;
        return new Lease(id, state, kind);
    }

    private void discardIdle(String id, State state) {
        if (state.active == 0 && state.waiting.isEmpty()) sources.remove(id, state);
    }

    public synchronized Snapshot snapshot(String id) {
        State state = sources.get(id);
        return state == null ? new Snapshot(0, 0, 0, 0) : new Snapshot(state.active, state.published, state.test, state.waiting.size());
    }

    public synchronized int trackedSources() { return sources.size(); }
    @Override public synchronized void close() { closed = true; notifyAll(); }

    public static RuleException busy() { return new RuleException(429, "数据源执行繁忙，请稍后重试", null, null, null, null, "SOURCE_BUSY"); }
    private static RuleException timeout() { return new RuleException(504, "等待数据源执行超时或取消，尚未开始事务", null, "超时", null, RuleException.newErrorId(), "TIMEOUT"); }

    public final class Lease implements AutoCloseable {
        private final String id;
        private final State state;
        private final Kind kind;
        private final AtomicBoolean released = new AtomicBoolean();
        private Lease(String id, State state, Kind kind) { this.id = id; this.state = state; this.kind = kind; }
        @Override public void close() {
            if (!released.compareAndSet(false, true)) return;
            synchronized (SourceAdmission.this) {
                state.active--;
                if (kind == Kind.PUBLISHED) state.published--; else state.test--;
                discardIdle(id, state);
                SourceAdmission.this.notifyAll();
            }
        }
    }
}
