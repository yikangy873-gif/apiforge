package com.lingye.server.contract;

import com.lingye.server.RuleException;
import com.lingye.server.http.EndpointTransport;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/** 路径模式、成功状态和完整请求路径。requestPath 只由 appCode 与所属配置派生。 */
public final class EndpointRoutePolicy {
    public static final String PREFIXED = "prefixed";
    public static final String CUSTOM = "custom";
    private static final Pattern PREFIXED_PATH = Pattern.compile("/[A-Za-z0-9/_\\-]{0,120}");
    private static final Pattern SEGMENT = Pattern.compile("[A-Za-z0-9._~-]+");
    private static final String[] RESERVED_TREES = {
            "/api/files", "/api/apps", "/api/datasources", "/api/sql", "/api/admin", "/error", "/actuator",
            "/apps", "/datasources", "/assets", "/src", "/node_modules", "/@vite", "/@id", "/@fs",
            "/@react-refresh", "/__vite", "/__open-in-editor", "/index.html", "/favicon.ico", "/call-logs", "/sql-specification", "/model-services", "/models", "/admin"
    };

    private EndpointRoutePolicy() {}

    public static String requestPath(String appCode, String mode, String path) {
        return CUSTOM.equals(mode) ? path : "/api/open/" + appCode + path;
    }

    /** 缺省 prefixed + 200 必须是空串，避免改写既有配置指纹。 */
    public static String routeStamp(String mode, int status) {
        return PREFIXED.equals(mode) && status == 200 ? "" : "\nhttp-route:" + mode + ":" + status;
    }

    /** 默认 https 不追加任何内容，保证已有 published/tested stamp 逐字不变。 */
    public static String routeStamp(String mode, int status, String transport) {
        String route = routeStamp(mode, status);
        String value = EndpointTransport.stored(transport);
        return EndpointTransport.HTTPS.equals(value) ? route : route + "\nhttp-transport:" + value;
    }

    public static String mode(JsonNode body, String current) {
        if (body == null || !body.has("pathMode")) return current == null || current.isBlank() ? PREFIXED : current;
        return requireMode(body.get("pathMode"));
    }

    public static int status(JsonNode body, int current) {
        if (body == null || !body.has("successHttpStatus")) return current;
        return requireStatus(body.get("successHttpStatus"));
    }

    public static String requireMode(JsonNode node) {
        if (node == null || node.isNull() || !node.isTextual() || (!PREFIXED.equals(node.asString()) && !CUSTOM.equals(node.asString()))) {
            throw RuleException.bad("路径模式只能是 prefixed 或 custom", "pathMode");
        }
        return node.asString();
    }

    public static int requireStatus(JsonNode node) {
        if (node == null || !node.isIntegralNumber()) {
            throw RuleException.bad("成功 HTTP 状态码必须是 200 到 299 的整数，且不能是 204 或 205", "successHttpStatus");
        }
        long value = node.asLong();
        if (value < 200 || value > 299 || value == 204 || value == 205) {
            throw RuleException.bad("成功 HTTP 状态码必须是 200 到 299 的整数，且不能是 204 或 205", "successHttpStatus");
        }
        return (int) value;
    }

    public static void validatePath(String mode, String path) {
        if (CUSTOM.equals(mode)) validateCustom(path);
        else if (path == null || !PREFIXED_PATH.matcher(path).matches()) {
            throw RuleException.bad("路径要以 / 开头，并且只含字母、数字、/、_、-", "path");
        }
    }

    /** 保留原始路径。含编码、空白或 . / .. 段时返回 null，避免别名命中。 */
    public static String routingKey(String rawPath) {
        if (rawPath == null || rawPath.length() < 2 || !rawPath.startsWith("/")) return null;
        for (int i = 0; i < rawPath.length(); i++) {
            char ch = rawPath.charAt(i);
            if (ch == '%' || ch == '\\' || ch == '?' || ch == '#' || Character.isWhitespace(ch)) return null;
        }
        String[] parts = rawPath.split("/", -1);
        for (int i = 1; i < parts.length; i++) {
            // Legacy prefixed paths permit empty segments. Keep their exact spelling;
            // custom paths are validated strictly when configured, never normalized here.
            if (".".equals(parts[i]) || "..".equals(parts[i])) return null;
        }
        return rawPath;
    }

    private static void validateCustom(String path) {
        if (path == null || path.length() < 2 || path.length() > 256 || !path.startsWith("/") || path.endsWith("/") || path.contains("//")) {
            throw RuleException.bad("自定义路径要以 / 开头，长度 2 到 256，不能以 / 结尾或包含重复斜杠", "path");
        }
        if (reserved(path)) throw RuleException.bad("这个路径已被管理接口或站点资源保留", "path");
        String[] parts = path.split("/", -1);
        for (int i = 1; i < parts.length; i++) {
            String segment = parts[i];
            if (!SEGMENT.matcher(segment).matches() || ".".equals(segment) || "..".equals(segment)) {
                throw RuleException.bad("自定义路径只接受字母、数字、_、-、.、~，且不能包含 . 或 .. 段、编码、查询串或通配符", "path");
            }
        }
    }

    private static boolean reserved(String path) {
        if ("/".equals(path) || "/api".equals(path) || "/api/open".equals(path)) return true;
        for (String tree : RESERVED_TREES) {
            if (path.equals(tree) || path.startsWith(tree + "/")) return true;
        }
        return false;
    }
}
