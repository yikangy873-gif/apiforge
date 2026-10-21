package com.lingye.server.contract;

import com.lingye.server.RuleException;
import com.lingye.server.engine.TransactionStatus;
import com.lingye.server.sql.ResultSelector;
import com.lingye.server.sql.SqlText;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 测试与执行结果的正文形状：失败结果（逐条语句状态）、脚本请求上下文与流程上下文。 */
final class ExecutionResults {
    private ExecutionResults() {}

    static Map<String, Object> failedBody(String sql, String method, String message) {
        List<String> statements;
        try { statements = SqlText.split(sql); }
        catch (RuleException e) { statements = List.of(); }
        List<Map<String, Object>> rows = new ArrayList<>();
        if (statements.isEmpty()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("index", 1); row.put("kind", "read"); row.put("status", "failed"); row.put("affectedRows", null); row.put("returnedFields", List.of()); row.put("message", message);
            rows.add(row);
        } else {
            for (int i = 0; i < statements.size(); i++) {
                String keyword = SqlText.firstKeyword(statements.get(i));
                boolean write = keyword.equals("INSERT") || keyword.equals("UPDATE") || keyword.equals("DELETE");
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("index", i + 1);
                row.put("kind", write ? "write" : "read");
                row.put("status", i == 0 ? "failed" : "skipped");
                row.put("affectedRows", null);
                row.put("returnedFields", List.of());
                row.put("message", i == 0 ? message : "前面的语句失败，本句未执行");
                rows.add(row);
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("outcome", "failed");
        body.put("committed", false);
        body.put("rolledBack", false);
        body.put("transactionStatus", TransactionStatus.notStarted());
        body.put("limitExceeded", null);
        body.put("message", message);
        body.put("statements", rows);
        body.put("outputFields", List.of());
        body.put("result", ResultSelector.empty().preview());
        body.put("responsePreview", Map.of("status", 400, "body", Map.of("message", message), "omitted", false));
        body.put("testedAt", Platform.now());
        body.put("method", method);
        return body;
    }

    static Map<String, Object> requestContext(Map<String, Object> body, Map<String, Object> query, Map<String, Object> headers) {
        return Map.of("body", body, "query", query, "headers", headers == null ? Map.of() : headers);
    }

    static Map<String,Object> workflowContext(String requestId,String method,String path) {
        return Map.of("requestId",com.lingye.server.support.RequestIds.resolve(requestId),"method",method,"path",path,"serverTime",Instant.now().toString());
    }
}
