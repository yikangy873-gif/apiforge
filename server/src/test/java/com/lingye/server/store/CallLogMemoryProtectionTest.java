package com.lingye.server.store;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class CallLogMemoryProtectionTest {
    @TempDir Path dir;

    @Test void smallHeapReadsAndSearchesAJournalLargerThanItsHeapWithoutTruncatingResponses() throws Exception {
        var json = new ObjectMapper();
        String payload = "x".repeat(1024 * 1024);
        String now = Instant.now().toString();
        Path journal = dir.resolve("open-calls.jsonl");
        try (var writer = Files.newBufferedWriter(journal, StandardCharsets.UTF_8)) {
            writer.write(json.writeValueAsString(Map.of("format", "lingye-call-log", "version", 1,
                    "generation", UUID.randomUUID().toString(), "losses", Map.of()))); writer.newLine();
            for (int i = 0; i < 100; i++) {
                var row = new LinkedHashMap<String, Object>();
                row.put("id", "row-" + i); row.put("at", now); row.put("appId", "app");
                row.put("appCode", "synthetic"); row.put("appName", "synthetic");
                row.put("endpointId", "endpoint"); row.put("endpointName", "synthetic");
                row.put("revisionId", "revision"); row.put("method", "POST"); row.put("path", "/synthetic");
                row.put("outcome", "success"); row.put("test", false); row.put("source", "published");
                row.put("requestParams", Map.of()); row.put("responseBody", Map.of("payload", payload,
                        "marker", i == 0 ? "needle-oldest" : "other"));
                writer.write(json.writeValueAsString(Map.of("token", UUID.randomUUID().toString(), "storedAt", now, "record", row)));
                writer.newLine();
            }
        }
        assertTrue(Files.size(journal) > 100L * 1024 * 1024);
        Path output = dir.resolve("child-output.log"), result = dir.resolve("result.json");
        Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xms32m", "-Xmx64m", "-Dlingye.callLog.cacheBytes=2097152",
                "-cp", System.getProperty("java.class.path"), CallLogHeapProcess.class.getName(), dir.toString(), result.toString())
                .redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertTrue(child.waitFor(40, TimeUnit.SECONDS), "small-heap log query did not finish");
            assertEquals(0, child.exitValue(), Files.readString(output));
            assertTrue(json.readTree(Files.readString(result)).path("completePayload").asBoolean());
        } finally {
            if (child.isAlive()) child.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
        }
    }
    @Test void smallHeapMigratesALegacyArrayLargerThanItsHeapAndPreservesItsOriginalBytes() throws Exception {
        var json = new ObjectMapper();
        String payload = "x".repeat(1024 * 1024);
        String now = Instant.now().toString();
        Path legacy = dir.resolve("open-calls.json");
        try (var writer = Files.newBufferedWriter(legacy, StandardCharsets.UTF_8)) {
            writer.write("[null,7,[]");
            for (int i = 99; i >= 0; i--) {
                var row = new LinkedHashMap<String, Object>();
                row.put("id", "row-" + i); row.put("at", now); row.put("appId", "app");
                row.put("appCode", "synthetic"); row.put("appName", "synthetic");
                row.put("endpointId", "endpoint"); row.put("endpointName", "synthetic");
                row.put("revisionId", "revision"); row.put("method", "POST"); row.put("path", "/synthetic");
                row.put("outcome", "success"); row.put("test", false); row.put("source", "published");
                row.put("requestParams", Map.of()); row.put("responseBody", Map.of("payload", payload,
                        "marker", i == 0 ? "needle-oldest" : "other"));
                writer.write(","); writer.write(json.writeValueAsString(row));
            }
            writer.write("]");
        }
        assertTrue(Files.size(legacy) > 100L * 1024 * 1024);
        String originalHash = sha256(legacy);
        Path output = dir.resolve("legacy-child-output.log"), result = dir.resolve("legacy-result.json");
        Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xms32m", "-Xmx64m", "-Dlingye.callLog.cacheBytes=2097152", "-cp", System.getProperty("java.class.path"),
                CallLogHeapProcess.class.getName(), dir.toString(), result.toString())
                .redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertTrue(child.waitFor(40, TimeUnit.SECONDS), "small-heap legacy migration did not finish");
            assertEquals(0, child.exitValue(), Files.readString(output));
            assertTrue(json.readTree(Files.readString(result)).path("completePayload").asBoolean());
            assertEquals(originalHash, sha256(legacy));
        } finally { if (child.isAlive()) child.destroyForcibly().waitFor(5, TimeUnit.SECONDS); }
    }

    private static String sha256(Path file) throws Exception {
        var digest = java.security.MessageDigest.getInstance("SHA-256");
        try (var input = new java.security.DigestInputStream(Files.newInputStream(file), digest)) {
            input.transferTo(java.io.OutputStream.nullOutputStream());
        }
        return java.util.HexFormat.of().formatHex(digest.digest());
    }

}
