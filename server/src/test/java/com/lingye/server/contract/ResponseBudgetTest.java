package com.lingye.server.contract;

import com.lingye.server.RuleException;
import com.lingye.server.workflow.WorkflowValues;
import java.util.AbstractList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import static org.junit.jupiter.api.Assertions.*;

class ResponseBudgetTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test void boundedSerializationAcceptsExactLimitAndRejectsOneMoreByte() {
        var budget = budget(5);
        assertDoesNotThrow(() -> budget.check(JSON, List.of("x")));
        assertTrue(budget.fits(JSON, List.of("x")));
        var error = assertThrows(RuleException.class, () -> budget.check(JSON, List.of("xx")));
        assertEquals("maxResponseBytes", error.limit);
        assertFalse(budget.fits(JSON, List.of("xx")));
    }

    @Test void escapesAndUnicodeCountAsEncodedJsonBytes() {
        String value = "\"\\\b\t\n\f\r\u0001中文😀";
        // Quotes/backslash 4, five short escapes 10, U+0001 6, CJK 6, emoji 4, outer quotes 2.
        assertEquals(32, JSON.writeValueAsBytes(value).length);
        var exact = budget(32);
        assertDoesNotThrow(() -> exact.check(JSON, value));
        assertThrows(RuleException.class, () -> budget(31).check(JSON, value));
        var counter = exact.counter();
        assertDoesNotThrow(() -> counter.string(value));
        assertThrows(RuleException.class, () -> counter.charge(1));
    }

    @Test @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void emptyArrayTemplateCanReachExactLimitDespiteLongerNullSyntaxPlaceholder() {
        String key = "lingye.result.maxResponseBytes";
        String previous = System.getProperty(key);
        try {
            var renderer = new ResponseRenderer(JSON);
            var config = new ResponseRenderer.Config("array", "{\"data\":{{data}}}",
                    "0000", "成功", "9999", "失败", "structured");
            System.setProperty(key, "11");
            Object rendered = assertDoesNotThrow(() -> renderer.render(config, List.of()));
            assertEquals(JSON.readTree("{\"data\":[]}"), rendered);
            assertEquals(11, JSON.writeValueAsBytes(rendered).length);
            System.setProperty(key, "10");
            assertEquals("maxResponseBytes", assertThrows(RuleException.class,
                    () -> renderer.render(config, List.of())).limit);
        } finally {
            if (previous == null) System.clearProperty(key);
            else System.setProperty(key, previous);
        }
    }

    @Test void repeatedReferencesStopCopyingBeforeTraversingEverySourceAgain() {
        var visits = new AtomicInteger();
        JsonNode item = JSON.valueToTree("x".repeat(64));
        var source = new ArrayNode(JsonNodeFactory.instance, new AbstractList<JsonNode>() {
            @Override public int size() { return 4; }
            @Override public JsonNode get(int index) {
                assertTrue(visits.incrementAndGet() <= 16, "超限后不应继续复制其余引用");
                return item;
            }
        });
        var context = JSON.createObjectNode();
        context.putObject("steps").putObject("source").set("data", source);
        var mapping = JSON.createObjectNode();
        for (int index = 0; index < 8; index++)
            mapping.putObject("copy" + index).put("ref", "/steps/source/data");

        var error = assertThrows(RuleException.class, () -> WorkflowValues.map(mapping, context, budget(1024)));
        assertEquals("maxResponseBytes", error.limit);
        assertTrue(visits.get() <= 16);

        var small = JSON.createObjectNode();
        small.putObject("a").put("ref", "/steps/source/data");
        small.putObject("b").put("ref", "/steps/source/data");
        context.path("steps").path("source").asObject().set("data", JSON.valueToTree(List.of(Map.of("value", "ok"))));
        var copied = assertInstanceOf(Map.class, WorkflowValues.map(small, context, budget(1024)));
        assertEquals(List.of(Map.of("value", "ok")), copied.get("a"));
        assertEquals(copied.get("a"), copied.get("b"));
        assertNotSame(copied.get("a"), copied.get("b"));
    }

    private static ResponseBudget budget(long bytes) {
        return ResponseBudget.of(bytes, "maxResponseBytes", "响应超过字节预算");
    }
}
