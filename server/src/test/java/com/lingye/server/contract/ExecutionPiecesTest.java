package com.lingye.server.contract;

import com.lingye.server.sql.SqlSession;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class ExecutionPiecesTest {
    @Test void faultsClassifyAndSanitizeClientMessages() {
        assertEquals(504, ExecutionFaults.timeout().status);
        assertEquals("TIMEOUT", ExecutionFaults.timeout().resolvedCode());
        assertTrue(ExecutionFaults.resultBudgetLimit("maxResponseBytes"));
        assertFalse(ExecutionFaults.resultBudgetLimit(null));
        assertTrue(ExecutionFaults.looksLikeSyntax("ERROR: 42601 near SELEC"));
        assertEquals("a b", ExecutionFaults.sanitizeClientMessage("a\r\n  b"));
        assertEquals("调用失败", ExecutionFaults.sanitizeClientMessage("   "));
        assertEquals(180, ExecutionFaults.sanitizeClientMessage("x".repeat(500)).length());
    }

    @Test void failedBodyMarksTheFirstStatementFailedAndTheRestSkipped() {
        Map<String, Object> body = ExecutionResults.failedBody("SELECT 1; UPDATE t SET a = 1", "POST", "坏了");
        List<?> statements = (List<?>) body.get("statements");
        assertEquals("failed", ((Map<?, ?>) statements.get(0)).get("status"));
        assertEquals("skipped", ((Map<?, ?>) statements.get(1)).get("status"));
        assertEquals("write", ((Map<?, ?>) statements.get(1)).get("kind"));
        assertEquals(Map.of("body", Map.of(), "query", Map.of(), "headers", Map.of()), ExecutionResults.requestContext(Map.of(), Map.of(), null));
    }

    @Test void unconfirmedRollbackTurnsAPassingTrialIntoUnknown() {
        RollbackProbe[] holder = new RollbackProbe[1];
        SqlSession wrapped = RollbackProbe.track(new FailingRollback(), holder);
        assertSame(holder[0], wrapped);
        assertThrows(RuntimeException.class, wrapped::rollback);
        Map<String, Object> result = new LinkedHashMap<>(Map.of("outcome", "passed", "responsePreview", Map.of("status", 200, "body", Map.of())));
        RollbackProbe.honor(result, holder[0]);
        assertEquals("unknown", result.get("outcome"));
        assertEquals(500, ((Map<?, ?>) result.get("responsePreview")).get("status"));
        assertSame(wrapped, RollbackProbe.track(wrapped, null), "不需要观察时原样返回");
    }

    @Test void callLogRowMasksSensitiveValues() {
        CallHit hit = new CallHit();
        hit.appCode = "app";
        hit.method = "POST";
        Map<String, Object> row = hit.logRow("10.0.0.1", Map.of("password", "secret", "id", 7), "success", "0000", 200, 3, 1,
                null, null, "req-1", Map.of("token", "abc", "ok", true), new ObjectMapper());
        assertEquals("published", row.get("source"));
        assertNotEquals("secret", ((Map<?, ?>) row.get("requestParams")).get("password"));
        assertNotEquals("abc", ((Map<?, ?>) row.get("responseBody")).get("token"));
        assertEquals(true, ((Map<?, ?>) row.get("responseBody")).get("ok"));
    }

    private static final class FailingRollback implements SqlSession {
        public void setResponseEncoding(String encoding) {}
        public void setDeadlineNanos(long deadline) {}
        public void begin(int timeoutSeconds) {}
        public QueryResult execute(String sql, List<Object> params, int timeoutSeconds, int maxRows) { throw new UnsupportedOperationException(); }
        public void commit() {}
        public boolean rollback() { throw new IllegalStateException("连接中断"); }
        public void close() {}
    }
}
