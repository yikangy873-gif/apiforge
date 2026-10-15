package com.lingye.server.sqlagent;

import com.lingye.server.RuleException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Set;
import java.util.TreeSet;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

final class AgentJson {
    static final int REQUEST_LIMIT = 144 * 1024;
    static final JsonMapper JSON = JsonMapper.builder()
            .enable(tools.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
    private AgentJson() {}
    static ObjectNode object() { return JSON.createObjectNode(); }
    static JsonNode read(InputStream input) throws IOException {
        byte[] bytes = input.readNBytes(REQUEST_LIMIT + 1);
        require(bytes.length <= REQUEST_LIMIT, "请求不能超过 144 KiB");
        return parse(bytes);
    }
    static JsonNode parse(byte[] bytes) {
        try {
            JsonNode value = JSON.readTree(bytes);
            require(value != null && value.isObject(), "请求必须是 JSON 对象");
            depth(value, 0); return value;
        } catch (RuleException error) { throw error; }
        catch (RuntimeException error) { throw RuleException.bad("无法按严格 JSON 对象解析"); }
    }
    static void depth(JsonNode value, int depth) {
        require(depth <= 32, "JSON 嵌套不能超过 32 层");
        if (value.isArray() || value.isObject()) for (JsonNode child : value) depth(child, depth + 1);
    }
    static int bytes(JsonNode n) { return JSON.writeValueAsBytes(n).length; }
    static String text(JsonNode n, String key, int limit) {
        JsonNode v = n.path(key);
        require(v.isString() && !v.asString().isBlank() && v.asString().length() <= limit && v.asString().chars().noneMatch(c -> c < 32 || c == 127), key + " 不合法");
        return v.asString();
    }
    static void fields(JsonNode value, String... names) {
        require(value.isObject(), "必须为对象"); Set<String> allowed = Set.of(names);
        for (String key : value.propertyNames()) require(allowed.contains(key), "包含不支持的字段");
    }
    static void require(boolean test, String message) { if (!test) throw RuleException.bad(message); }
    static RuleException unavailable() { return new RuleException(503, "SQL Agent 暂不可用，请稍后重试", null, null, null, null, "SQL_AGENT_UNAVAILABLE"); }
    static RuleException busy() { return new RuleException(429, "SQL Agent 正忙，请稍后重试", null, null, null, null, "SQL_AGENT_BUSY"); }
    static JsonNode canonical(JsonNode value) {
        if (value.isObject()) { ObjectNode n = object(); new TreeSet<>(value.propertyNames()).forEach(k -> n.set(k, canonical(value.path(k)))); return n; }
        if (value.isArray()) { var n = JSON.createArrayNode(); value.forEach(v -> n.add(canonical(v))); return n; }
        return value;
    }
    static String hash(JsonNode value) { return hash(canonical(value).toString()); }
    static String hash(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
