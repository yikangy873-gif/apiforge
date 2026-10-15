package com.lingye.server.store;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

/** Separate JVM writer used by the real filesystem lock regression. */
public final class DurableCallLogWriterProcess {
    public static void main(String[] args) throws Exception {
        Path start = Path.of(args[1]);
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!Files.exists(start)) {
            if (System.nanoTime() > deadline) throw new IllegalStateException("writer start timed out");
            Thread.sleep(10);
        }
        int maxCount = Integer.parseInt(args[3]);
        int writes = Integer.parseInt(args[4]);
        try (var store = new DurableCallLogStore(Path.of(args[0]), maxCount, Duration.ZERO)) {
            for (int i = 0; i < writes; i++) {
                store.append(DurableCallLogStoreTest.row(args[2] + i));
                // Bounded lock contention may defer a record. Retry the pending write, never append
                // that business record twice, and fail if it cannot become durable after contention.
                long flushDeadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
                while (!Boolean.TRUE.equals(store.status().get("durable")) && System.nanoTime() < flushDeadline) {
                    store.snapshot();
                    Thread.sleep(5);
                }
                if (!Boolean.TRUE.equals(store.status().get("durable"))) throw new IllegalStateException("pending record did not recover");
            }
        }
    }
}
