package com.lingye.server.sqlagent;

import com.lingye.server.RuleException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import static com.lingye.server.sqlagent.AgentJson.JSON;
import static com.lingye.server.sqlagent.AgentJson.fields;
import static com.lingye.server.sqlagent.AgentJson.require;

/** Validates optional user examples without normalizing or reserializing their JSON text. */
final class SqlAgentExamples {
    private static final int MAX_BYTES = 16 * 1024;
    private static final int MAX_DEPTH = 16;
    private static final int MAX_REQUEST_PATH = 512;
    private static final Pattern REQUEST_KEY = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,62}");
    private static final Set<String> UNSAFE_KEYS = Set.of("__proto__", "prototype", "constructor");

    private SqlAgentExamples() {}

    static ObjectNode validate(JsonNode examples) {
        require(examples != null && examples.isObject(), "examples 必须为对象");
        fields(examples, "requestJson", "responseJson");
        if (examples.has("requestJson")) {
            JsonNode request = parse(examples.path("requestJson"), "requestJson");
            require(request.isObject(), "requestJson 必须为 JSON 对象");
            validateRequest(request, "");
        }
        if (examples.has("responseJson")) {
            JsonNode response = parse(examples.path("responseJson"), "responseJson");
            if (response.isObject()) {
                responseFields(response);
            } else {
                require(response.isArray() && !response.isEmpty(), "responseJson 必须为 JSON 对象或非空对象数组");
                Map<String, String> expected = null;
                for (JsonNode row : response) {
                    Map<String, String> actual = responseFields(row);
                    if (expected == null) expected = actual;
                    else require(expected.equals(actual), "responseJson 数组必须具有相同字段及标量类型");
                }
            }
        }
        return ((ObjectNode) examples).deepCopy();
    }

    private static JsonNode parse(JsonNode value, String field) {
        require(value.isString() && !value.asString().isBlank(), field + " 必须为非空 JSON 文本");
        byte[] raw = value.asString().getBytes(StandardCharsets.UTF_8);
        require(raw.length <= MAX_BYTES, field + " 不能超过 16 KiB");
        try {
            JsonNode parsed = JSON.readTree(raw);
            require(parsed != null, field + " 必须为有效 JSON");
            validateDepth(parsed, 1);
            return parsed;
        } catch (RuleException error) {
            throw error;
        } catch (RuntimeException error) {
            throw RuleException.bad(field + " 无法按严格 JSON 解析");
        }
    }

    private static void validateDepth(JsonNode value, int depth) {
        if (!value.isContainer()) return;
        require(depth <= MAX_DEPTH, "示例 JSON 嵌套不能超过 16 层");
        for (JsonNode child : value) validateDepth(child, depth + 1);
    }

    private static void validateRequest(JsonNode value, String parent) {
        for (String key : value.propertyNames()) {
            require(REQUEST_KEY.matcher(key).matches() && !UNSAFE_KEYS.contains(key), "requestJson 包含不安全或不支持的请求路径字段");
            String path = parent.isEmpty() ? key : parent + "." + key;
            require(path.length() <= MAX_REQUEST_PATH, "requestJson 请求路径不能超过 512 字符");
            JsonNode child = value.path(key);
            if (child.isObject()) validateRequest(child, path);
            else require(isScalar(child), "requestJson 只支持对象及标量字段，不支持数组");
        }
    }

    private static Map<String, String> responseFields(JsonNode row) {
        require(row.isObject(), "responseJson 数组元素必须为对象");
        Map<String, String> fields = new LinkedHashMap<>();
        for (String key : row.propertyNames()) {
            require(!key.isBlank() && key.length() <= 128 && !key.contains(".") && !UNSAFE_KEYS.contains(key)
                    && key.chars().noneMatch(c -> c < 32 || c == 127), "responseJson 包含不安全或不支持的响应字段");
            JsonNode value = row.path(key);
            validateResponseValue(value);
            fields.put(key, value.isObject() ? "object" : value.isArray() ? "array" : value.isNumber() ? "number" : value.isString() ? "string" : value.isBoolean() ? "boolean" : "null");
        }
        return fields;
    }

    private static void validateResponseValue(JsonNode value) {
        if(value.isObject()) responseFields(value);
        else if(value.isArray()) for(JsonNode item:value) validateResponseValue(item);
    }

    private static boolean isScalar(JsonNode value) {
        return value.isString() || value.isNumber() || value.isBoolean() || value.isNull();
    }
}
