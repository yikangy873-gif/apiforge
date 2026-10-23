package com.lingye.server.calllog;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class CallLogSpoolTest {
    private static byte[] line(int i) { return ("{\"n\":" + i + "}").getBytes(StandardCharsets.UTF_8); }

    private static List<String> texts(CallLogSpool.Batch batch) {
        List<String> out = new ArrayList<>();
        for (byte[] bytes : batch.lines()) out.add(new String(bytes, StandardCharsets.UTF_8));
        return out;
    }

    private static void awaitDurable(CallLogSpool spool, int expectedLines) throws Exception {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (spool.read(Integer.MAX_VALUE, Long.MAX_VALUE, 0).lines().size() >= expectedLines) return;
            Thread.sleep(10);
        }
        fail("spool did not persist " + expectedLines + " lines");
    }

    @Test void enqueueCompletesOnceTheLineIsOnDiskAndMemoryIsBounded(@TempDir Path dir) throws Exception {
        try (CallLogSpool spool = new CallLogSpool(dir, 1 << 20, 1 << 20, 100, Clock.systemUTC())) {
            // 单条超过内存上限时，队列为空也照样接收，不会永远写不进。
            byte[] big = ("{\"pad\":\"" + "x".repeat(500) + "\"}").getBytes(StandardCharsets.UTF_8);
            assertTrue(spool.enqueue(big).get(5, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(1, spool.read(Integer.MAX_VALUE, Long.MAX_VALUE, 0).lines().size(), "完成时已经落盘");
            // 写盘跟不上时，内存里等待落盘的字节不超过上限，多出的丢弃并计数。
            List<java.util.concurrent.CompletableFuture<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < 2_000; i++) results.add(spool.enqueue(line(i)));
            int written = 0, refused = 0;
            for (var result : results) { if (result.get(5, java.util.concurrent.TimeUnit.SECONDS)) written++; else refused++; }
            assertTrue(refused > 0, "burst should exceed the 100-byte queue");
            assertEquals(1 + written, spool.read(Integer.MAX_VALUE, Long.MAX_VALUE, 0).lines().size());
            assertEquals((long) refused, spool.status().get("droppedCount"));
        }
    }

    @Test void readsInOrderAndResumesFromTheCommittedPositionAfterRestart(@TempDir Path dir) throws Exception {
        try (CallLogSpool spool = new CallLogSpool(dir, 1 << 20, 1 << 20, Clock.systemUTC())) {
            for (int i = 0; i < 5; i++) assertTrue(spool.offer(line(i)));
            awaitDurable(spool, 5);
            CallLogSpool.Batch first = spool.read(3, Long.MAX_VALUE, 0);
            assertEquals(List.of("{\"n\":0}", "{\"n\":1}", "{\"n\":2}"), texts(first));
            spool.commit(first.end());
            assertFalse(spool.idle());
        }
        try (CallLogSpool reopened = new CallLogSpool(dir, 1 << 20, 1 << 20, Clock.systemUTC())) {
            CallLogSpool.Batch rest = reopened.read(10, Long.MAX_VALUE, 0);
            assertEquals(List.of("{\"n\":3}", "{\"n\":4}"), texts(rest));
            reopened.commit(rest.end());
            assertTrue(reopened.idle());
            assertTrue(reopened.read(10, Long.MAX_VALUE, 0).lines().isEmpty());
        }
    }

    @Test void halfWrittenLastLineFromACrashIsTruncated(@TempDir Path dir) throws Exception {
        try (CallLogSpool spool = new CallLogSpool(dir, 1 << 20, 1 << 20, Clock.systemUTC())) {
            spool.offer(line(1));
            awaitDurable(spool, 1);
        }
        Path segment;
        try (var files = Files.list(dir)) { segment = files.filter(p -> p.toString().endsWith(".seg")).findFirst().orElseThrow(); }
        Files.write(segment, "{\"n\":2".getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
        try (CallLogSpool reopened = new CallLogSpool(dir, 1 << 20, 1 << 20, Clock.systemUTC())) {
            assertEquals(List.of("{\"n\":1}"), texts(reopened.read(10, Long.MAX_VALUE, 0)));
        }
    }

    @Test void rollsSegmentsAndDeletesThemOnceShipped(@TempDir Path dir) throws Exception {
        try (CallLogSpool spool = new CallLogSpool(dir, 1 << 20, 64, Clock.systemUTC())) {
            for (int i = 0; i < 30; i++) assertTrue(spool.offer(line(i)));
            awaitDurable(spool, 30);
            long segments;
            try (var files = Files.list(dir)) { segments = files.filter(p -> p.toString().endsWith(".seg")).count(); }
            assertTrue(segments > 3, "expected several segments, got " + segments);
            CallLogSpool.Batch all = spool.read(100, Long.MAX_VALUE, 0);
            assertEquals(30, all.lines().size());
            assertEquals("{\"n\":29}", texts(all).getLast());
            spool.commit(all.end());
            try (var files = Files.list(dir)) { assertTrue(files.filter(p -> p.toString().endsWith(".seg")).count() <= 1); }
            assertTrue(spool.idle());
        }
    }

    @Test void dropsAndCountsOnceUnshippedBytesReachTheCap(@TempDir Path dir) throws Exception {
        try (CallLogSpool spool = new CallLogSpool(dir, 40, 1 << 20, Clock.systemUTC())) {
            int accepted = 0;
            for (int i = 0; i < 20; i++) if (spool.offer(line(i))) accepted++;
            assertTrue(accepted < 20 && accepted > 0, "accepted " + accepted);
            assertTrue(spool.full());
            assertEquals((long) (20 - accepted), spool.status().get("droppedCount"));
            assertNotNull(spool.status().get("firstDroppedAt"));
            awaitDurable(spool, accepted);
            CallLogSpool.Batch batch = spool.read(100, Long.MAX_VALUE, 0);
            spool.commit(batch.end());
            assertFalse(spool.full());
            assertTrue(spool.offer(line(99)));
        }
    }
}
