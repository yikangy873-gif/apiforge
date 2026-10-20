package com.lingye.server.cache;

import com.lingye.server.store.CatalogRepository;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/** Serial, bounded config-only recovery. Runtime invocations never enter this coordinator or the catalog. */
public final class RouteCacheRecoveryCoordinator implements AutoCloseable {
    private final CatalogRepository repository;
    private final PublishedRouteCache cache;
    private final AtomicBoolean started = new AtomicBoolean(), closed = new AtomicBoolean();
    private final ReentrantLock recovering = new ReentrantLock();
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "lingye-route-cache-recovery"); thread.setDaemon(true); return thread;
    });

    public RouteCacheRecoveryCoordinator(CatalogRepository repository, PublishedRouteCache cache) {
        this.repository = java.util.Objects.requireNonNull(repository);
        this.cache = java.util.Objects.requireNonNull(cache);
        if (cache.enabled()) cache.markRecoveryRequired();
    }
    /** Starts one fixed-delay task; no unbounded queue, and construction never performs recovery I/O. */
    public void start() {
        if (!cache.enabled() || closed.get() || !started.compareAndSet(false, true)) return;
        worker.scheduleWithFixedDelay(this::tick, 0, Math.max(1, cache.recoveryInterval().toMillis()), TimeUnit.MILLISECONDS);
    }
    /** Must run inside the caller's writer transaction, after validation/save and before commit. */
    public void beforeCommit(CatalogRepository.Session session, RouteCacheMutationJournal journal) {
        if (!cache.enabled() || journal == null || journal.isEmpty()) return;
        if (closed.get()) throw new IllegalStateException("缓存恢复协调器已关闭");
        String token = UUID.randomUUID().toString();
        session.enqueueRouteCacheSync(token);
        // Any timeout (including an ambiguous Redis write) fails the catalog operation before commit.
        // Never clear here on rollback: recovery takes the writer lock and reads committed authority.
        cache.establishSynchronizationFence(token);
    }
    public PublishedRouteCache.RefreshResult recoverNow() { return recover(true); }
    private PublishedRouteCache.RefreshResult recover(boolean force) {
        if (closed.get()) return failed();
        if (!cache.enabled()) return new PublishedRouteCache.RefreshResult(true, 0, 0, null);
        if (!recovering.tryLock()) return failed();
        try {
            if (closed.get()) return failed();
            try (var session = repository.begin()) {
                if (!force && !session.routeCacheSyncPending() && !cache.recoveryPending()) {
                    session.commit(); return new PublishedRouteCache.RefreshResult(true, 0, 0, null);
                }
                if (closed.get() || Thread.currentThread().isInterrupted()) return failed();
                return cache.reconcileLocked(session::readInvocationBuckets, () -> {
                    if (closed.get() || Thread.currentThread().isInterrupted()) throw new IllegalStateException("缓存恢复已关闭");
                    session.acknowledgeRouteCacheSync(); session.commit();
                });
            }
        } catch (RuntimeException error) {
            cache.markRecoveryRequired(); return failed();
        } finally { recovering.unlock(); }
    }
    private void tick() {
        if (closed.get()) return;
        recover(false);
        if (!closed.get()) {
            try { cache.cleanupNamespaces(); }
            catch (RuntimeException ignored) { /* Retry one bounded cleanup page on the next tick. */ }
        }
    }
    private static PublishedRouteCache.RefreshResult failed() { return new PublishedRouteCache.RefreshResult(false, 0, 1, null); }
    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        worker.shutdownNow();
        try {
            // Catalog/Redis deadlines and per-batch interruption make this a bounded ownership barrier.
            if (!worker.awaitTermination(8, TimeUnit.SECONDS)) throw new IllegalStateException("缓存恢复线程未在关闭期限内退出");
        } catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new IllegalStateException("缓存恢复关闭被中断", error); }
    }
}
