package com.lingye.server.http;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Elapsed response I/O limits. An unarmed scope never starts a timer while business SQL runs. */
public final class ResponseIoGuard implements AutoCloseable {
    public record Settings(int writeTimeoutMs, int rejectedDrainTimeoutMs, int rejectedDrainBytes, int capacity) {
        public Settings {
            if (writeTimeoutMs < 1 || rejectedDrainTimeoutMs < 1 || rejectedDrainBytes < 1 || capacity < 1)
                throw new IllegalArgumentException("HTTP response I/O limits must be positive");
        }
        public static Settings configured() {
            return new Settings(HttpTransport.setting("writeTimeoutMs", "WRITE_TIMEOUT_MS", 15_000),
                    HttpTransport.setting("rejectedDrainTimeoutMs", "REJECTED_DRAIN_TIMEOUT_MS", 250),
                    HttpTransport.setting("rejectedDrainBytes", "REJECTED_DRAIN_BYTES", 1_000_001),
                    HttpTransport.setting("maxConnections", "MAX_CONNECTIONS", 256));
        }
    }

    private final Settings settings;
    private final Semaphore slots;
    private final Set<Scope> active = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().daemon().name("lingye-http-deadlines-", 0).factory());
    // One abort per active scope; there is no queue of request work or periodic timeout job per connection.
    private final ExecutorService aborts = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("lingye-http-abort-", 0).factory());

    public ResponseIoGuard(Settings settings) {
        this.settings = settings;
        slots = new Semaphore(settings.capacity());
        timer.setRemoveOnCancelPolicy(true);
        timer.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    }

    public Scope scope(Runnable abort) { return new Scope(abort); }

    /** Flush response bytes first, then shorten the same scope for bounded raw input discard. */
    public void discardRejectedBody(InputStream input, Scope scope) {
        try {
            scope.armDrain();
            byte[] buffer = new byte[Math.min(8192, settings.rejectedDrainBytes())];
            int remaining = settings.rejectedDrainBytes();
            while (remaining > 0) {
                scope.check();
                int read = input.read(buffer, 0, Math.min(remaining, buffer.length));
                if (read < 0) return;
                remaining -= read;
            }
        } catch (IOException ignored) {
            // The peer may be incomplete or keep uploading. Its connection is closed by the caller.
        }
    }

    public final class Scope implements AutoCloseable {
        private final Runnable abort;
        private final Thread owner = Thread.currentThread();
        private final boolean previouslyInterrupted = owner.isInterrupted();
        private ScheduledFuture<?> future;
        private boolean armed;
        private volatile boolean done;
        private long deadline;
        private volatile boolean expired;
        private final AtomicBoolean abortScheduled = new AtomicBoolean();

        private Scope(Runnable abort) { this.abort = java.util.Objects.requireNonNull(abort); }

        public void armWrite() throws IOException { arm(settings.writeTimeoutMs()); }

        private synchronized void arm(int timeoutMs) throws IOException {
            check();
            if (armed) return;
            if (closed.get() || !slots.tryAcquire()) throw new IOException("HTTP response I/O capacity unavailable");
            armed = true;
            active.add(this);
            try {
                if (closed.get()) throw new java.util.concurrent.RejectedExecutionException("HTTP response I/O stopped");
                deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
                future = timer.schedule(this::dispatchAbort, timeoutMs, TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.RejectedExecutionException error) {
                active.remove(this); slots.release(); armed = false;
                throw new IOException("HTTP response I/O stopped", error);
            }
        }

        private synchronized void armDrain() throws IOException {
            check();
            if (!armed) { arm(settings.rejectedDrainTimeoutMs()); return; }
            deadline = Math.min(deadline, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(settings.rejectedDrainTimeoutMs()));
            if (future != null) future.cancel(false);
            try { future = timer.schedule(this::dispatchAbort, Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS); }
            catch (java.util.concurrent.RejectedExecutionException error) { throw new IOException("HTTP response I/O stopped", error); }
        }

        public void check() throws IOException {
            if (expired) throw new IOException("HTTP response I/O deadline exceeded");
            if (done) throw new IOException("HTTP response I/O scope finished");
        }
        public boolean expired() { return expired; }

        public OutputStream output(OutputStream delegate) {
            return new FilterOutputStream(delegate) {
                private void before() throws IOException { armWrite(); check(); }
                @Override public void write(int value) throws IOException { before(); out.write(value); check(); }
                @Override public void write(byte[] bytes, int offset, int length) throws IOException { before(); out.write(bytes, offset, length); check(); }
                @Override public void flush() throws IOException { before(); out.flush(); check(); }
            };
        }

        private void dispatchAbort() {
            if (!abortScheduled.compareAndSet(false, true)) return;
            try { aborts.execute(this::expire); }
            catch (java.util.concurrent.RejectedExecutionException stopping) { expire(); }
        }

        /** Finish and abort use the same monitor, so no late interrupt reaches a reused servlet thread. */
        private synchronized void expire() {
            if (done || expired) return;
            expired = true;
            // Close can need an input lock held by the request's blocked read. Wake that read first.
            owner.interrupt();
            try { abort.run(); }
            catch (RuntimeException ignored) { /* Still wake the request and let its normal finally release resources. */ }
            // Tomcat's blocking I/O treats an interrupt as spurious: it retries and waits again with its own timeout.
            // If that retry ran before the close above, wake it once more so it fails on the closed connection.
            owner.interrupt();
        }

        @Override public synchronized void close() {
            if (done) return;
            done = true;
            if (future != null) future.cancel(false);
            if (armed) { active.remove(this); slots.release(); }
            if (expired && Thread.currentThread() == owner && !previouslyInterrupted) Thread.interrupted();
        }
    }

    int activeCount() { return active.size(); }
    int queuedTimeouts() { return timer.getQueue().size(); }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        for (Scope scope : active) scope.dispatchAbort();
        timer.shutdownNow();
        aborts.shutdown();
        try { aborts.awaitTermination(1, TimeUnit.SECONDS); timer.awaitTermination(1, TimeUnit.SECONDS); }
        catch (InterruptedException error) { Thread.currentThread().interrupt(); }
    }
}
