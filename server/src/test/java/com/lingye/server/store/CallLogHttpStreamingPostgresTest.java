package com.lingye.server.store;

import com.lingye.server.support.IsolatedPostgres;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class CallLogHttpStreamingPostgresTest {
    @TempDir Path dir;
    private final ObjectMapper json = new ObjectMapper();

    @Test @Timeout(90) void jdkStreamsACompleteLogPageLargerThanTheServerHeapThenExecutesRealSql() throws Exception { verify("jdk", "64m"); }
    @Test @Timeout(90) void bootStreamsACompleteLogPageLargerThanTheServerHeapThenExecutesRealSql() throws Exception { verify("boot", "192m"); }

    private void verify(String mode, String heap) throws Exception {
        Path data = Files.createDirectory(dir.resolve("logs"));
        writeJournal(data, 200);
        var http = HttpClient.newHttpClient();
        try (var pg = new IsolatedPostgres(dir); var connection = pg.connection()) {
            connection.createStatement().execute("CREATE TABLE log_stream_probe(value integer)");
            Path output = dir.resolve("http-child.log");
            ProcessBuilder builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Xms32m", "-Xmx" + heap, "-Dlingye.callLog.cacheBytes=2097152", "-Dlingye.http.writeTimeoutMs=30000",
                    "-cp", System.getProperty("java.class.path"), CallLogHttpHeapProcess.class.getName(), mode, data.toString(), Integer.toString(pg.port));
            // Every URL is owned by this test; do not inherit an operator's catalog location.
            builder.environment().remove("LINGYE_CATALOG_MODE"); builder.environment().remove("LINGYE_META_URL");
            builder.environment().remove("LINGYE_META_USER"); builder.environment().remove("LINGYE_META_PASSWORD");
            Process child = builder.redirectErrorStream(true).redirectOutput(output.toFile()).start();
            try {
                long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
                while (!Files.exists(data.resolve("http-port")) && child.isAlive() && System.nanoTime() < deadline) Thread.sleep(25);
                assertTrue(Files.exists(data.resolve("http-port")), Files.readString(output));
                int port = Integer.parseInt(Files.readString(data.resolve("http-port")));
                var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/admin/call-logs?limit=200&offset=0"))
                        .timeout(Duration.ofSeconds(60)).GET().build();
                var response = assertDoesNotThrow(() -> http.send(request, HttpResponse.BodyHandlers.ofInputStream()),
                        () -> "a complete log page must be served; child output:\n" + fixtureOutput(output));
                int count = 0, total = -1;
                try (var body = response.body(); var parser = json.createParser(body)) {
                    assertEquals(200, response.statusCode(), () -> "log page response status; child output:\n" + fixtureOutput(output));
                    assertEquals(JsonToken.START_OBJECT, parser.nextToken());
                    while (parser.nextToken() != JsonToken.END_OBJECT) {
                        assertEquals(JsonToken.PROPERTY_NAME, parser.currentToken());
                        String field = parser.currentName(); parser.nextToken();
                        if ("items".equals(field)) {
                            assertEquals(JsonToken.START_ARRAY, parser.currentToken());
                            while (parser.nextToken() != JsonToken.END_ARRAY) {
                                // The enclosing array owns following tokens; its complete structure is checked below.
                                var item = json.reader().without(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(parser);
                                assertEquals("row-" + (199 - count), item.path("id").asString());
                                assertEquals(1024 * 1024, item.path("responseBody").path("payload").asString().length());
                                count++;
                            }
                        } else if ("total".equals(field)) total = parser.getIntValue();
                        else parser.skipChildren();
                    }
                    assertNull(parser.nextToken(), "log response must contain exactly one complete JSON object");
                }
                assertEquals(200, count, "every full historical response must be returned");
                assertEquals(200, total, "pagination total must remain accurate");
                var invoke = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/log-stream-probe"))
                        .timeout(Duration.ofSeconds(5)).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{}")).build();
                var executed = http.send(invoke, HttpResponse.BodyHandlers.ofString());
                assertEquals(200, executed.statusCode(), executed.body());
                try (var rows = connection.createStatement().executeQuery("SELECT count(*) FROM log_stream_probe")) {
                    assertTrue(rows.next()); assertEquals(1, rows.getInt(1), "test must roll back; the one formal invocation commits exactly once");
                }
                assertTrue(child.isAlive(), "small-heap server must still be alive after the complete page");
            } finally {
                Files.writeString(data.resolve("http-stop"), "stop");
                if (!child.waitFor(8, TimeUnit.SECONDS)) child.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
                String evidence = System.getProperty("lingye.acceptance.evidenceDir");
                if (evidence != null) {
                    Path target = Files.createDirectories(Path.of(evidence));
                    Files.copy(output, target.resolve(mode + "-child.log"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
        } finally { http.shutdownNow(); assertTrue(http.awaitTermination(Duration.ofSeconds(5)), "the fixture HTTP client must terminate"); }
    }

    private static String fixtureOutput(Path output) {
        try { return Files.readString(output); }
        catch (java.io.IOException failure) { return "fixture output unavailable"; }
    }

    private void writeJournal(Path data, int count) throws Exception {
        String payload = "x".repeat(1024 * 1024), at = Instant.now().toString();
        try (var writer = Files.newBufferedWriter(data.resolve("open-calls.jsonl"))) {
            writer.write(json.writeValueAsString(Map.of("format", "lingye-call-log", "version", 1, "generation", UUID.randomUUID().toString(), "losses", Map.of())));
            writer.newLine();
            for (int i = 0; i < count; i++) {
                var row = new LinkedHashMap<String, Object>();
                row.put("id", "row-" + i); row.put("at", at); row.put("appId", "synthetic-app"); row.put("appCode", "synthetic");
                row.put("appName", "synthetic"); row.put("endpointId", "synthetic-endpoint"); row.put("endpointName", "synthetic");
                row.put("revisionId", "synthetic-revision"); row.put("method", "POST"); row.put("path", "/synthetic");
                row.put("outcome", "success"); row.put("test", false); row.put("source", "published");
                row.put("requestParams", Map.of()); row.put("responseBody", Map.of("payload", payload));
                writer.write(json.writeValueAsString(Map.of("token", UUID.randomUUID().toString(), "storedAt", at, "record", row))); writer.newLine();
            }
        }
    }
}
