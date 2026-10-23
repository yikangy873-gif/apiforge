package com.lingye.server.calllog;

import java.util.Map;

/** 文件日志记录的判定规则，日志页（文件模式）与旧日志导入共用，保证导入的正是页面会显示的那些记录。 */
public final class CallLogRecords {
    private CallLogRecords() {}

    /** 正式调用的完整记录：非测试、有应用 / 接口 / 版本；新格式（source = published）还要求名称、方法、路径与结果齐全。 */
    public static boolean confirmable(Map<String, Object> row) {
        if (row == null || truthy(row.get("test"))) return false;
        if (blank(row.get("appId")) || blank(row.get("endpointId")) || blank(row.get("revisionId"))) return false;
        Object source = row.get("source");
        if (source == null || String.valueOf(source).isBlank()) return true;
        if (!"published".equals(String.valueOf(source))) return false;
        return !blank(row.get("appCode")) && !blank(row.get("appName")) && !blank(row.get("endpointName"))
                && !blank(row.get("method")) && !blank(row.get("path")) && !blank(row.get("outcome"));
    }

    private static boolean truthy(Object value) {
        if (value instanceof Boolean flag) return flag;
        if (value instanceof String text) return "true".equalsIgnoreCase(text.trim());
        if (value instanceof Number number) return number.intValue() != 0;
        return false;
    }

    private static boolean blank(Object value) { return value == null || String.valueOf(value).isBlank(); }
}
