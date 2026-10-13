package com.lingye.server.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import com.lingye.server.RuleException;
import com.lingye.server.contract.Platform;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

public class ParamBinderTest {
    @Test
    void requiredNullRejectedSameForTestAndFormal() {
        List<Platform.Param> params = List.of(new Platform.Param("id", "id", "integer", true));
        java.util.HashMap<String, Object> payload = new java.util.HashMap<>();
        payload.put("id", null);
        RuleException ex = assertThrows(RuleException.class, () -> ParamBinder.bind(params, payload));
        assertEquals(400, ex.status);
    }

    @Test
    void stringMustBeString() {
        List<Platform.Param> params = List.of(new Platform.Param("name", "name", "string", true));
        assertThrows(RuleException.class, () -> ParamBinder.bind(params, Map.of("name", 1)));
    }

    @Test
    void bindsOk() {
        List<Platform.Param> params = List.of(new Platform.Param("id", "id", "integer", true));
        Map<String, Object> values = ParamBinder.bind(params, Map.of("id", 7));
        assertEquals(7, values.get("id"));
    }

    @Test
    void queryBindsStringAndInteger() {
        List<Platform.Param> params = List.of(
                new Platform.Param("staff_id", "staff_id", "string", true),
                new Platform.Param("n", "n", "integer", true));
        Map<String, Object> payload = ParamBinder.payloadFromQuery(params, "staff_id=1&n=42&extra=ignore");
        Map<String, Object> values = ParamBinder.bind(params, payload);
        assertEquals("1", values.get("staff_id"));
        assertEquals(new BigInteger("42"), values.get("n"));
    }

    @Test
    void queryMissingRequired() {
        List<Platform.Param> params = List.of(new Platform.Param("staff_id", "staff_id", "string", true));
        Map<String, Object> payload = ParamBinder.payloadFromQuery(params, "other=1");
        RuleException ex = assertThrows(RuleException.class, () -> ParamBinder.bind(params, payload));
        assertEquals(400, ex.status);
    }

    @Test
    void queryBadInteger() {
        List<Platform.Param> params = List.of(new Platform.Param("n", "n", "integer", true));
        assertThrows(RuleException.class, () -> ParamBinder.payloadFromQuery(params, "n=x"));
    }

    @Test
    void queryUrlDecoded() {
        List<Platform.Param> params = List.of(new Platform.Param("q", "q", "string", true));
        Map<String, Object> payload = ParamBinder.payloadFromQuery(params, "q=a%20b");
        assertEquals("a b", ParamBinder.bind(params, payload).get("q"));
    }

    @Test
    void unsetPathStillReadsTopLevelNameAndIgnoresSourceKey() {
        List<Platform.Param> params = List.of(new Platform.Param("customer_id", "state", "string", true));
        assertEquals("X", ParamBinder.bind(params, Map.of("state", "X")).get("state"));
        RuleException missing = assertThrows(RuleException.class, () -> ParamBinder.bind(params, Map.of("customer_id", "X")));
        assertEquals("state", missing.field);
        assertEquals("缺少参数 state", missing.getMessage());
        assertThrows(RuleException.class, () -> ParamBinder.bind(params, Map.of("data", Map.of("state", "X"))));
    }

    @Test
    void configuredPathReadsNestedValueWithoutTopLevelFallback() {
        List<Platform.Param> params = List.of(path("state", "string", true, false, false, null, "data.state"));
        Map<String, Object> both = new java.util.LinkedHashMap<>();
        both.put("state", "Y");
        both.put("data", Map.of("state", "X"));
        assertEquals("X", ParamBinder.bind(params, both).get("state"));
        RuleException missing = assertThrows(RuleException.class, () -> ParamBinder.bind(params, Map.of("state", "X")));
        assertEquals("state", missing.field);
        assertEquals("缺少参数 state（data.state）", missing.getMessage());
        assertThrows(RuleException.class, () -> ParamBinder.bind(params, Map.of("data", Map.of())));
        assertThrows(RuleException.class, () -> ParamBinder.bind(params, Map.of()));
    }

    @Test
    void explicitNullDoesNotUseDefaultButMissingDoes() {
        Platform.Param param = path("state", "string", false, false, true, "D", "data.state");
        assertEquals("D", ParamBinder.bind(List.of(param), Map.of()).get("state"));
        assertEquals("D", ParamBinder.bind(List.of(param), Map.of("data", Map.of())).get("state"));
        java.util.HashMap<String, Object> leaf = new java.util.HashMap<>();
        leaf.put("state", null);
        RuleException presentNull = assertThrows(RuleException.class, () -> ParamBinder.bind(List.of(param), Map.of("data", leaf)));
        assertEquals("参数不允许为空：state（data.state）", presentNull.getMessage());
        Platform.Param nullable = path("state", "string", false, true, false, null, "data.state");
        assertEquals(null, ParamBinder.bind(List.of(nullable), Map.of("data", leaf)).get("state"));
    }

    @Test
    void brokenParentIsStructureErrorEvenWhenOptional() {
        Platform.Param param = path("state", "string", false, true, true, "D", "data.state");
        for (Object parent : java.util.Arrays.asList(null, List.of(), "X")) {
            java.util.HashMap<String, Object> body = new java.util.HashMap<>();
            body.put("data", parent);
            RuleException error = assertThrows(RuleException.class, () -> ParamBinder.bind(List.of(param), body));
            assertEquals("state", error.field);
            assertEquals("请求结构错误：state（data.state）", error.getMessage());
        }
    }

    @Test
    void leafTypeIsCheckedAndFalseZeroEmptyStayPresent() {
        Platform.Param text = path("state", "string", true, false, false, null, "data.state");
        RuleException number = assertThrows(RuleException.class, () -> ParamBinder.bind(List.of(text), Map.of("data", Map.of("state", 1))));
        assertEquals("参数类型不对：state（data.state）", number.getMessage());
        assertEquals("", ParamBinder.bind(List.of(text), Map.of("data", Map.of("state", ""))).get("state"));
        Platform.Param flag = path("state", "boolean", true, false, false, null, "data.state");
        assertEquals(false, ParamBinder.bind(List.of(flag), Map.of("data", Map.of("state", false))).get("state"));
        Platform.Param count = path("state", "integer", true, false, false, null, "data.state");
        assertEquals(0, ParamBinder.bind(List.of(count), Map.of("data", Map.of("state", 0))).get("state"));
    }

    @Test
    void ownKeysOnlyAndSharedOrOverlappingPaths() {
        java.util.HashMap<String, Object> body = new java.util.HashMap<>();
        body.put("__proto__", "owned");
        body.put("data", Map.of("state", "X", "other", 1));
        assertEquals("owned", ParamBinder.bind(List.of(path("state", "string", true, false, false, null, "__proto__")), body).get("state"));
        RuleException missing = assertThrows(RuleException.class, () -> ParamBinder.bind(List.of(path("state", "string", true, false, false, null, "__proto__")), Map.of("data", Map.of("state", "X"))));
        assertEquals("缺少参数 state（__proto__）", missing.getMessage());
        List<Platform.Param> overlapping = List.of(
                path("doc", "jsonb", true, false, false, null, "data"),
                path("state", "string", true, false, false, null, "data.state"),
                path("again", "string", true, false, false, null, "data.state"));
        Map<String, Object> values = ParamBinder.bind(overlapping, body);
        assertEquals("X", values.get("state"));
        assertEquals("X", values.get("again"));
        assertEquals(Map.of("state", "X", "other", 1), ((ParamBinder.TypedValue) values.get("doc")).value());
    }

    @Test
    void blankPathMatchesHistoricalFingerprintAndIllegalPathsFail() {
        Platform.Param unset = new Platform.Param("state", "state", "string", true);
        Platform.Param blank = new Platform.Param("state", "state", "string", true, false, false, null, "", null, null, "  ");
        assertEquals(unset, blank);
        assertEquals("Param[sourceKey=state, name=state, type=string, required=true, nullable=false, hasDefault=false, defaultValue=null, description=, exampleValue=null, itemType=null]", unset.toString());
        assertEquals(unset.toString(), blank.toString());
        Platform.Param explicit = path("state", "string", true, false, false, null, "state");
        org.junit.jupiter.api.Assertions.assertNotEquals(unset.toString(), explicit.toString());
        tools.jackson.databind.node.ObjectNode bad = new tools.jackson.databind.ObjectMapper().createObjectNode().put("requestPath", 1);
        RuleException type = assertThrows(RuleException.class, () -> RequestPath.normalize(bad.get("requestPath"), "state"));
        assertEquals("state", type.field);
        for (String path : List.of("data..state", "$.data.state", "data[0].state", "data.state.", ".data", "data.*.state")) {
            RuleException error = assertThrows(RuleException.class, () -> RequestPath.validate(path, "state"), path);
            assertEquals("state", error.field);
        }
        assertEquals(List.of("data", "state"), RequestPath.validate("data.state", "state"));
        RuleException get = assertThrows(RuleException.class, () -> ParamBinder.payloadFromQuery(List.of(explicit("data.state")), "state=X"));
        assertEquals("state", get.field);
        assertEquals(true, get.getMessage().contains("data.state"));
    }

    private static Platform.Param path(String name, String type, boolean required, boolean nullable, boolean hasDefault, Object defaultValue, String requestPath) {
        return new Platform.Param("imported", name, type, required, nullable, hasDefault, defaultValue, "", null, null, requestPath);
    }

    private static Platform.Param explicit(String requestPath) {
        return path("state", "string", true, false, false, null, requestPath);
    }
}
