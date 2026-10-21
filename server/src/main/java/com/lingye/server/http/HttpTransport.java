package com.lingye.server.http;


/** 传输层上限的读取规则：系统属性 lingye.http.* 优先，其次环境变量 LINGYE_HTTP_*。 */
public final class HttpTransport {
    private HttpTransport() {}

    public static int setting(String property, String environment, int fallback) {
        String value = System.getProperty("lingye.http." + property);
        if (value == null || value.isBlank()) value = System.getenv("LINGYE_HTTP_" + environment);
        int result = value == null || value.isBlank() ? fallback : Integer.parseInt(value);
        if (result < 1) throw new IllegalArgumentException("HTTP transport limits must be positive: " + property);
        return result;
    }
}
