package com.lingye.server.idempotency;

import java.util.concurrent.atomic.AtomicBoolean;

/** One invocation's side-effect marker. It is not stored and must not be reused across requests. */
public final class ExecutionAttempt {
    private final AtomicBoolean started = new AtomicBoolean();

    /** Call immediately before the first action that may have a side effect. */
    public void markStarted() { started.set(true); }

    public boolean started() { return started.get(); }
}
