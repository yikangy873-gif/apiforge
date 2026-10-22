package com.lingye.server.contract;

import com.lingye.server.RuleException;
import com.lingye.server.sql.ExecutionReport;

/** 执行失败的对外分类：超时、结果预算超限、语法错误、连接失败与客户端可见文案的清洗。 */
final class ExecutionFaults {
    private ExecutionFaults() {}

    static RuleException timeout() {
        return new RuleException(504, "超过总执行超时", null, "超时", null, RuleException.newErrorId(), "TIMEOUT");
    }

    static boolean resultBudgetLimit(String limit) {
        return switch (limit == null ? "" : limit) {
            case "maxFieldBytes", "maxResultBytes", "maxRequestBytes", "maxResultNodes",
                    "maxRequestNodes", "maxDepth", "maxResponseBytes" -> true;
            default -> false;
        };
    }

    static boolean looksLikeSyntax(String err) {
        String lower = err.toLowerCase();
        return lower.contains("syntax") || err.contains("语法") || lower.contains("42601");
    }

    static String sanitizeClientMessage(String message) {
        if (message == null) return "调用失败";
        String cleaned = message.replace('\r', ' ').replace('\n', ' ').replaceAll(" +", " ").trim();
        if (cleaned.length() > 180) cleaned = cleaned.substring(0, 180).trim();
        return cleaned.isBlank() ? "调用失败" : cleaned;
    }

    static RuleException forReport(ExecutionReport report) {
        if ("未知".equals(report.outcome())) return failed(500, "结果未知，没有自动重试。", "TRANSACTION_UNKNOWN");
        if (resultBudgetLimit(report.limit()))
            return RuleException.limit(report.limit(), sanitizeClientMessage(report.error())).withErrorId();
        if (report.limit() != null) {
            return switch (report.limit()) {
                case "超时" -> timeout();
                case "返回条数" -> RuleException.coded(400, report.error());
                case "影响行数" -> RuleException.coded(400, "超过的是写入影响行数");
                default -> failed(500, report.error() == null || report.error().isBlank() ? "调用失败，已回滚" : sanitizeClientMessage(report.error()), "EXECUTION_FAILED");
            };
        }
        String err = report.error() == null ? "" : report.error();
        if (err.contains("连接中断") || err.contains("连接失败") || err.contains("数据库连接")) {
            return RuleException.coded(503, "数据库连接失败");
        }
        if (looksLikeSyntax(err)) return failed(500, "SQL 语法错误", "EXECUTION_FAILED");
        if (err.isBlank()) return failed(500, "SQL 执行失败", "EXECUTION_FAILED");
        return failed(500, sanitizeClientMessage(err), "EXECUTION_FAILED");
    }

    private static RuleException failed(int status, String message, String code) {
        return new RuleException(status, message, null, null, null, RuleException.newErrorId(), code);
    }
}
