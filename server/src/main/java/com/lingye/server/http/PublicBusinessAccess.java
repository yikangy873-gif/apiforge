package com.lingye.server.http;

import com.lingye.server.contract.Platform;
import com.lingye.server.sqlagent.SqlAgentHttp;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** 对外 HTTPS 与对外 HTTP 只放行已发布业务调用。管理、SQL Agent、文件、actuator 和静态资源一律拒绝。 */
public final class PublicBusinessAccess {
    public static final String NOT_FOUND_CODE = "NOT_FOUND";
    public static final String NOT_FOUND_MESSAGE = "没有这个接口";
    private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "DELETE");

    private PublicBusinessAccess() {}

    public static Map<String, Object> notFoundBody() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", NOT_FOUND_CODE);
        body.put("message", NOT_FOUND_MESSAGE);
        return body;
    }

    public static boolean permitted(String method, String path, Platform platform) {
        if (method == null || !METHODS.contains(method) || unsafe(path)) return false;
        if (RequestAdmission.management(path) || SqlAgentHttp.matches(path) || filePath(path)) return false;
        if (path.startsWith("/api/open/")) return true;
        return platform.hasPublishedRoute(method, path);
    }

    /** 编码、反斜杠和点段都不能绕过路径判断。 */
    public static boolean unsafe(String path) {
        if (path == null || path.isBlank() || !path.startsWith("/")) return true;
        return path.indexOf('%') >= 0 || path.indexOf('\\') >= 0 || path.contains("/../") || path.endsWith("/..")
                || path.contains("/./") || path.indexOf('\0') >= 0;
    }

    private static boolean filePath(String path) {
        return path.equals("/api/files") || path.startsWith("/api/files/");
    }
}
