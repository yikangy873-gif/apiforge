package com.lingye.server.store;

import com.lingye.server.contract.Platform;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.ObjectMapper;

/** Reads only a parent-created synthetic journal; the child heap is intentionally smaller than it. */
public final class CallLogHeapProcess {
    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        try (Platform platform = Platform.open(Path.of(args[0]))) {
            Map<String, Object> page = platform.listCallLogs("", "", "", "1", "0");
            List<Map<String, Object>> items = (List<Map<String, Object>>) page.get("items");
            if (((Number) page.get("total")).intValue() != 100 || items.size() != 1)
                throw new AssertionError("unfiltered page lost its total or limit");
            Map<String, Object> body = (Map<String, Object>) items.getFirst().get("responseBody");
            if (!"row-99".equals(items.getFirst().get("id")) || ((String) body.get("payload")).length() != 1024 * 1024)
                throw new AssertionError("the newest complete response was not returned");
            page = null; items = null; body = null;
            Map<String, Object> filtered = platform.listCallLogs("", "", "", "", "", "", "", "needle-oldest", "", "", "1", "0");
            List<Map<String, Object>> hits = (List<Map<String, Object>>) filtered.get("items");
            if (((Number) filtered.get("total")).intValue() != 1 || hits.size() != 1 || !"row-0".equals(hits.getFirst().get("id")))
                throw new AssertionError("response search did not scan the complete retained view");
            Map<String, Object> hitBody = (Map<String, Object>) hits.getFirst().get("responseBody");
            if (((String) hitBody.get("payload")).length() != 1024 * 1024)
                throw new AssertionError("historical response was truncated");
            new ObjectMapper().writeValue(Path.of(args[1]).toFile(), Map.of("records", 100, "recordPayloadBytes", 1024 * 1024,
                    "pageLimit", 1, "exactTotal", true, "oldestResponseSearch", true, "completePayload", true,
                    "maxHeapBytes", Runtime.getRuntime().maxMemory()));
        }
    }
}
