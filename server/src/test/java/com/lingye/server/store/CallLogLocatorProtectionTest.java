package com.lingye.server.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class CallLogLocatorProtectionTest {
    @TempDir Path dir;
    private String previousAppendWait;

    @BeforeEach void allowPersistenceSetupToFinish() {
        previousAppendWait = System.getProperty("lingye.callLog.appendWaitMs");
        // These tests exercise archive integrity, not the production 250 ms response budget.
        System.setProperty("lingye.callLog.appendWaitMs", "5000");
    }

    @AfterEach void restoreAppendWait() {
        if (previousAppendWait == null) System.clearProperty("lingye.callLog.appendWaitMs");
        else System.setProperty("lingye.callLog.appendWaitMs", previousAppendWait);
    }

    @Test void aSelectedPageKeepsItsGenerationAcrossOtherWritersCompactionWithoutPayloadCache() throws Exception {
        String previous = System.getProperty("lingye.callLog.cacheBytes");
        System.setProperty("lingye.callLog.cacheBytes", "0");
        try (var reader = new DurableCallLogStore(dir, 5, Duration.ZERO);
             var writer = new DurableCallLogStore(dir, 5, Duration.ZERO)) {
            for (int i = 0; i < 5; i++) assertTrue(reader.append(Map.of("id", "old-" + i, "responseBody", Map.of("payload", archivalPayload(i)))));
            var page = reader.query(row -> true, 2, 1);
            for (int i = 0; i < 300; i++) assertTrue(writer.append(Map.of("id", "new-" + i)), () -> writer.status().toString());
            var items = new ArrayList<Map<String, Object>>();
            page.items().forEach(items::add);
            assertEquals(5, page.total());
            assertEquals(List.of("old-3", "old-2"), items.stream().map(row -> row.get("id")).toList());
            assertEquals(Map.of("payload", archivalPayload(3)), items.getFirst().get("responseBody"));
            assertEquals(0L, reader.status().get("cacheBytes"));
            @SuppressWarnings("unchecked") var body = (Map<String, Object>) items.getFirst().get("responseBody");
            body.put("payload", "reader-change");
            assertEquals(Map.of("payload", archivalPayload(3)), page.items().iterator().next().get("responseBody"));
        } finally { if (previous == null) System.clearProperty("lingye.callLog.cacheBytes"); else System.setProperty("lingye.callLog.cacheBytes", previous); }
    }

    @Test void cacheByteBudgetEvictsEncodedPayloadsWithoutTruncatingLargeRecords() throws Exception {
        String previous = System.getProperty("lingye.callLog.cacheBytes");
        System.setProperty("lingye.callLog.cacheBytes", "1024");
        try (var store = new DurableCallLogStore(dir, 100, Duration.ZERO)) {
            for (int i = 0; i < 10; i++) assertTrue(store.append(Map.of("id", "small-" + i, "responseBody", "x".repeat(300))));
            assertTrue(((Number) store.status().get("cacheBytes")).longValue() > 0);
            assertTrue(((Number) store.status().get("cacheBytes")).longValue() <= 1024);
            String large = "完整".repeat(4096);
            assertTrue(store.append(Map.of("id", "large", "responseBody", large)));
            assertEquals(large, store.query(row -> "large".equals(row.get("id")), 1, 0).items().iterator().next().get("responseBody"));
            assertTrue(((Number) store.status().get("cacheBytes")).longValue() <= 1024);
            assertEquals(11, store.snapshot().size());
        } finally { if (previous == null) System.clearProperty("lingye.callLog.cacheBytes"); else System.setProperty("lingye.callLog.cacheBytes", previous); }
    }

    @Test void archiveFileAndDirectoryForceFailuresLeaveThePreviousCompleteGenerationAvailable() throws Exception {
        for (int failAt : List.of(4, 5, 6, 7)) {
            Path data = dir.resolve("force-" + failAt);
            var remaining = new java.util.concurrent.atomic.AtomicInteger();
            try (var store = new DurableCallLogStore(data, 5, Duration.ZERO, Clock.systemUTC(), channel -> {
                     if (remaining.get() > 0 && remaining.decrementAndGet() == 0) throw new IOException("isolated archive force failure");
                     channel.force(true);
                 })) {
                for (int i = 0; i < 132; i++) assertTrue(store.append(Map.of("id", "record-" + i)), () -> store.status().toString());
                remaining.set(failAt);
                assertTrue(store.append(Map.of("id", "record-132")), "the business record was forced before maintenance failed");
                assertEquals(false, store.status().get("durable"));
                var ids = new java.util.HashSet<String>();
                var json = new ObjectMapper();
                try (var files = Files.walk(data)) {
                    for (Path file : files.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(".jsonl")).toList()) {
                        for (String line : Files.readAllLines(file)) {
                            var record = json.readTree(line).path("record");
                            if (record.isObject()) ids.add(record.path("id").asString());
                        }
                    }
                }
                assertEquals(133, ids.size(), "archive force phase " + failAt + " must preserve every complete record");
                assertEquals(5, store.snapshot().size());
                assertEquals(true, store.status().get("durable"));
            }
        }
    }

    @Test void anExistingUnrelatedArchiveIsNeverOverwrittenDuringMaintenance() throws Exception {
        try (var store = new DurableCallLogStore(dir, 5, Duration.ZERO)) {
            var json = new ObjectMapper();
            String generation;
            try (var lines = Files.lines(dir.resolve("open-calls.jsonl"))) { generation = json.readTree(lines.findFirst().orElseThrow()).path("generation").asString(); }
            String name = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(generation.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            Path archive = dir.resolve("open-calls-archive").resolve(name + ".jsonl");
            Files.createDirectories(archive.getParent());
            Files.writeString(archive, "unrelated original bytes\n");
            for (int i = 0; i < 133; i++) assertTrue(store.append(Map.of("id", "record-" + i)));
            assertEquals("unrelated original bytes\n", Files.readString(archive));
            assertEquals(134, Files.readAllLines(dir.resolve("open-calls.jsonl")).size());
            assertEquals(false, store.status().get("durable"));
            assertEquals(5, store.snapshot().size());
        }
    }

    @Test void legacyMigrationKeepsTheNewestEligibleWindowAndUsesUtf8ByteOffsets() throws Exception {
        String response = "中文😀\"\n括号[]{}\\尾";
        var sourceRows = new ArrayList<Object>();
        sourceRows.add(null); sourceRows.add(7); sourceRows.add(List.of("ignored", Map.of("id", "nested-ignored")));
        sourceRows.add(Map.of("id", "expired", "at", "2026-10-15T05:00:00+08:00"));
        sourceRows.add(Map.of("id", "newest", "at", "2026-10-15T07:55:00+08:00", "responseBody", response));
        sourceRows.add(Map.of("id", "middle", "at", "2026-10-15T07:45:00+08:00"));
        sourceRows.add(Map.of("id", "oldest", "at", "2026-10-15T07:30:00+08:00"));
        String source = new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(sourceRows);
        Files.writeString(dir.resolve("open-calls.json"), source);
        try (var store = new DurableCallLogStore(dir, 2, Duration.ofHours(1),
                Clock.fixed(java.time.Instant.parse("2026-10-15T00:00:00Z"), java.time.ZoneOffset.UTC))) {
            var rows = store.snapshot();
            assertEquals(List.of("newest", "middle"), rows.stream().map(row -> row.get("id")).toList());
            assertEquals(response, rows.getFirst().get("responseBody"));
            assertEquals(source, Files.readString(dir.resolve("open-calls.json")));
        }
    }

    @Test void legacyMigrationNeverPublishesAPartialArrayOrIgnoresTrailingContent() throws Exception {
        List<String> malformed = List.of("[{\"id\":\"good\"},{\"id\":", "[{\"id\":\"good\"}] {\"extra\":1}");
        for (int i = 0; i < malformed.size(); i++) {
            Path data = Files.createDirectory(dir.resolve("legacy-bad-" + i));
            Path legacy = data.resolve("open-calls.json");
            Files.writeString(legacy, malformed.get(i));
            try (var store = new DurableCallLogStore(data, 5, Duration.ZERO)) {
                assertEquals(false, store.status().get("durable"));
                assertFalse(Files.exists(data.resolve("open-calls.jsonl")));
                assertEquals(malformed.get(i), Files.readString(legacy));
            }
        }
    }

    @Test void completeUnconfirmedRecordIsNotReappendedAfterAnotherWriterArchivesItOutsideTheQueryWindow() throws Exception {
        var fail = new AtomicBoolean();
        try (var pending = new DurableCallLogStore(dir, 5, Duration.ZERO, Clock.systemUTC(), channel -> {
                 if (fail.compareAndSet(true, false)) throw new IOException("isolated force failure");
                 channel.force(true);
             }); var writer = new DurableCallLogStore(dir, 5, Duration.ZERO)) {
            fail.set(true);
            assertFalse(pending.append(Map.of("id", "uncertain")));
            for (int i = 0; i < 300; i++) assertTrue(writer.append(Map.of("id", "new-" + i)));
            assertEquals(List.of("new-299", "new-298", "new-297", "new-296", "new-295"),
                    pending.snapshot().stream().map(row -> row.get("id")).toList());
            assertEquals(0, pending.status().get("pendingCount"));
            var tokens = new java.util.HashSet<String>();
            var json = new ObjectMapper();
            try (var files = Files.walk(dir)) {
                for (Path file : files.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(".jsonl")).toList()) {
                    for (String line : Files.readAllLines(file)) {
                        var node = json.readTree(line);
                        if ("uncertain".equals(node.path("record").path("id").asString())) tokens.add(node.path("token").asString());
                    }
                }
            }
            assertEquals(1, tokens.size());
        }
    }
    private static String archivalPayload(int index) { return "完整😀\"\n[]{}\\尾-" + index; }

}
