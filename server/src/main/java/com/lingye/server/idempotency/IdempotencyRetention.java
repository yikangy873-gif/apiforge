package com.lingye.server.idempotency;

import com.lingye.server.RuleException;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Background purge of completed records past the retention window: one bounded pass shortly after start, then every
 * five minutes. The supplier returns null while no store exists, so this worker never creates an unused store.
 * Unknown claims are never purged.
 */
public final class IdempotencyRetention implements AutoCloseable {
    /** {@code at} is null before the first pass; {@code error} is the last failure, cleared by the next successful pass. */
    public record Run(Long at, int removed, long removedTotal, String error) {}

    static final Duration FIRST_DELAY = Duration.ofSeconds(5), INTERVAL = Duration.ofMinutes(5), PASS_BUDGET = Duration.ofSeconds(60);
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(IdempotencyRetention.class);
    private final Supplier<InvocationIdempotency> existing;
    private final Clock clock;
    private final Duration firstDelay, interval;
    private final AtomicBoolean started = new AtomicBoolean(), closed = new AtomicBoolean();
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "lingye-idempotency-retention"); thread.setDaemon(true); return thread;
    });
    private long removedTotal;
    private volatile Run last = new Run(null, 0, 0, null);

    public IdempotencyRetention(Supplier<InvocationIdempotency> existing) { this(existing, Clock.systemUTC(), FIRST_DELAY, INTERVAL); }

    IdempotencyRetention(Supplier<InvocationIdempotency> existing, Clock clock, Duration firstDelay, Duration interval) {
        this.existing = java.util.Objects.requireNonNull(existing); this.clock = java.util.Objects.requireNonNull(clock);
        this.firstDelay = firstDelay; this.interval = interval;
    }

    public void start() {
        if (closed.get() || !started.compareAndSet(false, true)) return;
        worker.scheduleWithFixedDelay(this::runOnce, firstDelay.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** One pass now. Never throws: a failure is kept for the status endpoint and retried by the next pass. */
    public synchronized Run runOnce() {
        long at = clock.millis();
        try {
            InvocationIdempotency guard = existing.get();
            int removed = guard == null ? 0 : guard.purgeExpired(at, System.nanoTime() + PASS_BUDGET.toNanos());
            removedTotal += removed;
            last = new Run(at, removed, removedTotal, null);
        } catch (RuntimeException failure) {
            LOG.warn("idempotency retention pass failed; retrying in {} s", interval.toSeconds(), failure);
            String reason = failure instanceof RuleException rule ? rule.resolvedCode() + ": " + rule.getMessage()
                    : failure.getClass().getSimpleName() + ": " + String.valueOf(failure.getMessage()).lines().findFirst().orElse("");
            last = new Run(at, 0, removedTotal, reason);
        }
        return last;
    }

    public Run lastRun() { return last; }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        worker.shutdownNow();
        try {
            // Batches stop at the next interrupt check; a statement in flight is bounded by the store's own timeouts.
            if (!worker.awaitTermination(8, TimeUnit.SECONDS)) LOG.warn("idempotency retention worker did not stop within 8 s");
        } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }
}
