package com.lingye.server.contract;

import com.lingye.server.RuleException;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class RevisionTrialRequestTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void acceptsOnlyRequestInputsAndNeverConfiguration() throws Exception {
        RevisionTrial.Request empty = RevisionTrial.parseRequest(null);
        assertEquals(Map.of(), empty.payload());
        assertFalse(empty.allowExternalCalls());

        RevisionTrial.Request request = RevisionTrial.parseRequest(json.readTree(
                "{\"payload\":{\"id\":7},\"query\":{\"q\":\"x\"},\"headers\":{\"X-A\":\"1\"},\"allowExternalCalls\":true}"));
        assertEquals("7", String.valueOf(request.payload().get("id")));
        assertEquals(Map.of("q", "x"), request.query());
        assertEquals(Map.of("X-A", "1"), request.headers());
        assertTrue(request.allowExternalCalls());

        RuleException override = assertThrows(RuleException.class, () -> RevisionTrial.parseRequest(json.readTree("{\"sql\":\"SELECT 9\"}")));
        assertEquals("sql", override.field);
        assertThrows(RuleException.class, () -> RevisionTrial.parseRequest(json.readTree("[1]")));
        assertThrows(RuleException.class, () -> RevisionTrial.parseRequest(json.readTree("{\"headers\":{\"X-A\":1}}")));
        assertThrows(RuleException.class, () -> RevisionTrial.parseRequest(json.readTree("{\"payload\":[1]}")));
        assertThrows(RuleException.class, () -> RevisionTrial.parseRequest(json.readTree("{\"allowExternalCalls\":\"yes\"}")));
    }
}
