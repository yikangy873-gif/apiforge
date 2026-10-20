package com.lingye.server.contract;

import com.lingye.server.datasource.ConnectionTester;
import com.lingye.server.datasource.VersionRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

class CallLogStreamedPageTest {
    @TempDir Path dir;
    private final ObjectMapper json = new ObjectMapper();

    @Test void httpPageUsesIterableWhileTheDirectApiKeepsDetachedMutableListsAndIdenticalJson() throws Exception {
        var row = new java.util.LinkedHashMap<String, Object>();
        row.put("id", "old"); row.put("at", "2026-10-18T12:00:00+08:00");
        row.put("appId", "app"); row.put("appCode", "app"); row.put("appName", "app");
        row.put("endpointId", "endpoint"); row.put("endpointName", "endpoint");
        row.put("method", "POST"); row.put("path", "/app/query"); row.put("revisionId", "revision");
        row.put("outcome", "success"); row.put("test", false); row.put("source", "published");
        row.put("requestParams", Map.of("secretPassword", "never-expose"));
        row.put("responseBody", Map.of("items", List.of(Map.of("apiToken", "never-expose", "value", "whole"))));
        Files.writeString(dir.resolve("open-calls.json"), json.writeValueAsString(List.of(row)));
        try (var platform = new Platform(dir, req -> ConnectionTester.Probe.ok("16",16,true), new VersionRegistry(dir.resolve("versions.json")), null)) {
            var eager = platform.listCallLogs("", "", "", "1", "0");
            var stream = platform.listCallLogsStreamed("", "", "", "", "", "", "", "", "", "", "1", "0");
            assertInstanceOf(List.class, eager.get("items"));
            assertInstanceOf(Iterable.class, stream.get("items"));
            assertFalse(stream.get("items") instanceof List<?>);
            JsonNode eagerJson = json.readTree(json.writeValueAsString(eager));
            JsonNode streamJson = json.readTree(json.writeValueAsString(stream));
            // Each list re-enters the call-log worker, which samples disk again. These two observations
            // are rewritten every pass: storageSampledAt is the sample instant, and usableSpaceBytes is
            // FileStore.getUsableSpace. They are not part of the page. active/archive bytes stay in the
            // comparison because this journal does not change between the two reads.
            for (String field : List.of("storageSampledAt", "usableSpaceBytes")) {
                assertTrue(eagerJson.path("persistence").has(field), field);
                assertTrue(streamJson.path("persistence").has(field), field);
                ((ObjectNode) eagerJson.get("persistence")).remove(field);
                ((ObjectNode) streamJson.get("persistence")).remove(field);
            }
            assertEquals(eagerJson, streamJson);
            @SuppressWarnings("unchecked") var items = (List<Map<String, Object>>) eager.get("items");
            items.getFirst().put("id", "changed");
            items.clear();
            assertEquals("old", json.valueToTree(platform.listCallLogs("", "", "", "1", "0")).path("items").get(0).path("id").asString());
            assertFalse(json.writeValueAsString(stream).contains("never-expose"));
        }
    }
}
