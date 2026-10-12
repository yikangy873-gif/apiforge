package com.lingye.server.api;

import com.lingye.server.RuleException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

public final class JsonParams {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private JsonParams() {}

    public record Param(String name, String type, boolean required) {}

    public record Generated(List<Param> parameters, List<String> ignored) {}

    public static JsonNode parseObject(String raw) {
        if (raw == null || raw.isBlank()) return MAPPER.createObjectNode();
        try {
            JsonNode node = MAPPER.readTree(raw);
            if (!node.isObject()) throw RuleException.bad("无法按 JSON 解析");
            return node;
        } catch (RuleException e) {
            throw e;
        } catch (RuntimeException e) {
            throw RuleException.bad("无法按 JSON 解析");
        }
    }

    public static Generated fromExample(JsonNode node) {
        if (node == null || !node.isObject()) throw RuleException.bad("无法按 JSON 解析");
        List<Param> parameters = new ArrayList<>();
        List<String> ignored = new ArrayList<>();
        node.properties().forEach(entry -> {
            JsonNode value = entry.getValue();
            if (value.isObject() || value.isArray()) {
                ignored.add(entry.getKey());
                return;
            }
            boolean required = !value.isNull();
            String type = value.isBoolean() ? "boolean" : value.isNumber() ? (value.isIntegralNumber() ? "integer" : "number") : "string";
            parameters.add(new Param(entry.getKey(), type, required));
        });
        return new Generated(parameters, ignored);
    }

    public static List<Param> readParams(JsonNode node) {
        if (node == null || node.isNull()) return List.of();
        if (!node.isArray()) throw RuleException.bad("参数表必须是数组");
        List<Param> parameters = new ArrayList<>();
        for (JsonNode item : node) {
            String name = item.path("name").asString("");
            String type = item.path("type").asString("");
            if (!name.matches("[A-Za-z_][A-Za-z0-9_]{0,62}")) throw RuleException.bad("参数名不合法");
            if (!type.equals("string") && !type.equals("number") && !type.equals("integer") && !type.equals("boolean")) {
                throw RuleException.bad("参数类型只支持 string、number、integer、boolean");
            }
            parameters.add(new Param(name, type, item.path("required").asBoolean(false)));
        }
        return parameters;
    }

    public static Map<String, Object> values(List<Param> parameters, JsonNode body) {
        if (body == null || !body.isObject()) throw RuleException.bad("无法按 JSON 解析");
        Map<String, Object> values = new LinkedHashMap<>();
        for (Param param : parameters) {
            JsonNode value = body.get(param.name());
            if (value == null || value.isNull()) {
                if (param.required()) throw RuleException.field(param.name(), "字段 " + param.name() + " 必填");
                values.put(param.name(), null);
                continue;
            }
            if (value.isObject() || value.isArray()) {
                throw RuleException.field(param.name(), "嵌套对象或数组不能直接当作 SQL 片段执行");
            }
            values.put(param.name(), cast(param, value));
        }
        return values;
    }

    private static Object cast(Param param, JsonNode value) {
        try {
            return switch (param.type()) {
                case "string" -> {
                    if (!value.isTextual()) throw type(param);
                    yield value.asString();
                }
                case "boolean" -> {
                    if (!value.isBoolean()) throw type(param);
                    yield value.asBoolean();
                }
                case "integer" -> {
                    if (!value.isIntegralNumber()) throw type(param);
                    yield value.bigIntegerValue();
                }
                case "number" -> {
                    if (!value.isNumber()) throw type(param);
                    yield value.decimalValue();
                }
                default -> throw type(param);
            };
        } catch (RuleException e) {
            throw e;
        } catch (RuntimeException e) {
            throw type(param);
        }
    }

    private static RuleException type(Param param) {
        return RuleException.field(param.name(), "字段 " + param.name() + " 类型不符");
    }

    public static ObjectNode paramNode(ObjectMapper mapper, Param param) {
        ObjectNode node = mapper.createObjectNode();
        node.put("name", param.name());
        node.put("type", param.type());
        node.put("required", param.required());
        return node;
    }

    public static BigDecimal asDecimal(Object value) {
        if (value instanceof BigDecimal decimal) return decimal;
        if (value instanceof Number number) return new BigDecimal(number.toString());
        return null;
    }
}
