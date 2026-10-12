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
}
