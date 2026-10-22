package com.lingye.server.contract;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.junit.jupiter.api.Assertions.*;

/** 锁定 docs/设计/2026-10-22-对外调用错误规范.md 中调用方能自己触发的状态码与错误码。 */
class OpenCallErrorContractTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void callerFacingStatusesAndCodes(@TempDir Path dir) {
        Platform platform = Platform.open(dir.resolve("catalog"));
        String app = (String) platform.createApp(json.valueToTree(Map.of("name", "spec", "code", "spec"))).get("id");
        ObjectNode body = json.createObjectNode().put("name", "echo").put("path", "/echo").put("method", "POST")
                .put("sql", "").put("responseScript", "return [ok: true]");
        body.set("params", json.valueToTree(List.of(Map.of("sourceKey", "id", "name", "id", "type", "integer", "required", false, "nullable", true))));
        String id = (String) platform.createEndpoint(app, body).get("id");
        assertEquals("passed", String.valueOf(platform.testEndpoint(app, id, json.createObjectNode()).get("outcome")));
        assertEquals(Boolean.TRUE, platform.publish(app, id).get("ok"));
        platform.createEndpoint(app, json.createObjectNode().put("name", "draft").put("path", "/draft").put("method", "POST")
                .put("sql", "").put("responseScript", "return [ok: true]"));

        assertEquals(200, platform.openHttp("POST", "/api/open/spec/echo", "{\"id\":7}", null, Map.of(), "local", "ok").status());
        assertError(platform.openHttp("POST", "/api/open/spec/missing", "{}", null, Map.of(), "local", "missing"), 404, "NOT_FOUND");
        assertError(platform.openHttp("POST", "/api/open/nope/echo", "{}", null, Map.of(), "local", "no-app"), 404, "NOT_FOUND");
        assertError(platform.openHttp("POST", "/api/open/spec/draft", "{}", null, Map.of(), "local", "draft"), 404, "NOT_FOUND");
        JsonNode wrongMethod = assertError(platform.openHttp("GET", "/api/open/spec/echo", null, null, Map.of(), "local", "get"), 405, "METHOD_NOT_ALLOWED");
        assertTrue(wrongMethod.path("message").asString().contains("POST"), wrongMethod.toString());
        assertError(platform.openHttp("POST", "/api/open/spec/echo", "{not json", null, Map.of(), "local", "json"), 400, "VALIDATION");
        JsonNode badType = assertError(platform.openHttp("POST", "/api/open/spec/echo", "{\"id\":\"abc\"}", null, Map.of(), "local", "type"), 400, "VALIDATION");
        assertEquals("id", badType.path("field").asString(), badType.toString());
        String oversized = "{\"id\":1,\"pad\":\"" + "x".repeat(1_000_001) + "\"}";
        assertError(platform.openHttp("POST", "/api/open/spec/echo", oversized, null, Map.of(), "local", "large"), 413, "PAYLOAD_TOO_LARGE");
    }

    @Test void statusDefaultsNeverLabelServerFaultsAsValidation() {
        assertEquals("NOT_FOUND", new com.lingye.server.RuleException(404, "x", null, null, null).resolvedCode());
        assertEquals("METHOD_NOT_ALLOWED", new com.lingye.server.RuleException(405, "x", null, null, null).resolvedCode());
        assertEquals("PAYLOAD_TOO_LARGE", new com.lingye.server.RuleException(413, "x", null, null, null).resolvedCode());
        assertEquals("INTERNAL", new com.lingye.server.RuleException(500, "x", null, null, null).resolvedCode());
        assertEquals("TIMEOUT", new com.lingye.server.RuleException(504, "x", null, null, null).resolvedCode());
        assertEquals("VALIDATION", new com.lingye.server.RuleException(422, "x", null, null, null).resolvedCode());
        assertEquals(500, InvocationService.workflowStatus("EXECUTION_FAILED", "rolled_back"));
        assertEquals(503, InvocationService.workflowStatus("DATASOURCE_UNAVAILABLE", "rolled_back"));
        assertEquals(400, InvocationService.workflowStatus("ASSERTION_FAILED", "rolled_back"));
        assertEquals(500, InvocationService.workflowStatus("ASSERTION_FAILED", "unknown"));
    }

    private JsonNode assertError(Platform.InvocationResponse response, int status, String code) {
        JsonNode body = json.valueToTree(response.body());
        assertEquals(status, response.status(), body.toString());
        assertEquals(code, body.path("code").asString(), body.toString());
        assertFalse(body.path("errorId").asString().isBlank(), body.toString());
        return body;
    }
}
