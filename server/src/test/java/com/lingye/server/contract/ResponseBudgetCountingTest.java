package com.lingye.server.contract;

import java.util.AbstractList;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class ResponseBudgetCountingTest {
    @Test void omittedPreviewStopsSerializingAtItsExistingByteCap() {
        var visits = new AtomicInteger();
        String value = "x".repeat(32 * 1024);
        var rows = new AbstractList<String>() {
            @Override public int size() { return 1000; }
            @Override public String get(int index) {
                assertTrue(visits.incrementAndGet() <= 12, "不能完整序列化后再判断预览超限");
                return value;
            }
        };
        var preview = new ResponseRenderer(new ObjectMapper()).preview(200, Map.of("rows", rows));
        assertEquals(200, preview.get("status"));
        assertEquals(true, preview.get("omitted"));
        assertNull(preview.get("body"));
        assertTrue(visits.get() <= 12);
    }
}
