package com.lingye.server.store;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class CallLogArchiveProtectionTest {
    @TempDir Path dir;

    @Test void retentionKeepsTheExistingQueryWindowAndPreservesEveryRecordInActiveOrArchivedFiles() throws Exception {
        try (var store = new DurableCallLogStore(dir, 5, Duration.ZERO)) {
            for (int i = 0; i < 300; i++) assertTrue(store.append(Map.of("id", "original-" + i)));
            assertEquals(5, store.snapshot().size(), "the existing count retention window must be preserved");
        }
        var ids = new HashSet<String>();
        var json = new ObjectMapper();
        try (var files = Files.walk(dir)) {
            for (Path file : files.filter(Files::isRegularFile).filter(p -> p.getFileName().toString().endsWith(".jsonl")).toList()) {
                try (var lines = Files.lines(file)) {
                    lines.forEach(line -> {
                        var record = json.readTree(line).path("record");
                        if (record.isObject()) ids.add(record.path("id").asString());
                    });
                }
            }
        }
        assertEquals(300, ids.size(), "log maintenance must archive existing records before replacing the active journal");
        for (int i = 0; i < 300; i++) assertTrue(ids.contains("original-" + i));
    }
}
