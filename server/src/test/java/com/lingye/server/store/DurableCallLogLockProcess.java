package com.lingye.server.store;

import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;

/** Holds the production lock from another JVM until the regression releases it. */
public final class DurableCallLogLockProcess {
    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        try (var channel = FileChannel.open(dir.resolve("open-calls.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var ignored = channel.lock()) {
            Files.writeString(dir.resolve("lock-ready"), "ready");
            long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
            while (!Files.exists(dir.resolve("release-lock"))) {
                if (System.nanoTime() > deadline) throw new IllegalStateException("lock release timed out");
                Thread.sleep(10);
            }
        }
    }
}
