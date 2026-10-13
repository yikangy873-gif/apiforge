package com.lingye.server.engine;

import com.lingye.server.RuleException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * 请求取值路径。未配置时按 SQL 参数名读顶层；配置后只读该点分路径。
 * 查找只使用 Map 自身的键，不把缺失和显式 null 当成同一种结果。
 */
public final class RequestPath {
    public static final int MAX_LENGTH = 1024;
    public static final int MAX_SEGMENTS = 32;
    private static final java.util.regex.Pattern SEGMENT = java.util.regex.Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,62}");

    private RequestPath() {}

    public record Lookup(boolean present, Object value) {}

    /** 未传、null、空白都是未配置。非字符串或非法路径在保存时拒绝。 */
    public static String normalize(JsonNode node, String field) {
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        if (!node.isString()) throw RuleException.bad("请求取值路径必须是文本", field);
        String trimmed = node.asString().trim();
        if (trimmed.isEmpty()) return null;
        validate(trimmed, field);
        return trimmed;
    }

    public static List<String> validate(String path, String field) {
        if (path.length() > MAX_LENGTH) throw RuleException.bad("请求取值路径超过 " + MAX_LENGTH + " 字符", field);
        String[] parts = path.split("\\.", -1);
        if (parts.length == 0 || parts.length > MAX_SEGMENTS) throw RuleException.bad("请求取值路径最多 " + MAX_SEGMENTS + " 段", field);
        List<String> segments = new ArrayList<>();
        for (String part : parts) {
            if (!SEGMENT.matcher(part).matches()) throw RuleException.bad("请求取值路径不合法：" + path, field);
            segments.add(part);
        }
        return List.copyOf(segments);
    }

    public static String label(String name, String requestPath) {
        if (requestPath == null || requestPath.isBlank()) return name;
        return name + "（" + requestPath + "）";
    }

    public static void rejectGet(String name, String requestPath) {
        if (requestPath == null || requestPath.isBlank()) return;
        throw RuleException.bad("GET 不支持请求取值路径：" + label(name, requestPath), name);
    }

    /**
     * present=false 表示路径上某个对象键不存在。路径没走完就遇到 null、数组或标量，则是结构错误，不能当成缺失。
     */
    public static Lookup resolve(Object payload, String name, String requestPath) {
        String configured = requestPath == null || requestPath.isBlank() ? null : requestPath;
        List<String> segments = configured == null ? List.of(name) : validate(configured, name);
        Object cursor = payload == null ? Map.of() : payload;
        for (String key : segments) {
            if (!(cursor instanceof Map<?, ?> map)) {
                throw RuleException.bad("请求结构错误：" + label(name, configured), name);
            }
            if (!map.containsKey(key)) return new Lookup(false, null);
            cursor = map.get(key);
        }
        return new Lookup(true, cursor);
    }
}
