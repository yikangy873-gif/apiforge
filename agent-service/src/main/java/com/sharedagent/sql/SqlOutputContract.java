package com.sharedagent.sql;

import static com.sharedagent.sql.SqlProposalValidator.*;
import java.util.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.*;

/** Small strict JSON Schema subset shared by model requests and deterministic validation. */
final class SqlOutputContract {
    private static final List<String> TYPES = List.of("string", "integer", "number", "boolean", "date", "datetime", "uuid", "array");
    private static final JsonNode SCHEMA = build();
    private SqlOutputContract() {}
    static JsonNode schema() { return SCHEMA.deepCopy(); }
    static void check(JsonNode output) {
        check(output, SCHEMA);
    }
    static void check(JsonNode output, JsonNode schema) {
        require(output != null && bytes(output) <= 65_536, "OUTPUT_LIMIT", "模型输出不得超过 64 KiB");
        checkNode(output, schema, "$", 0);
    }
    private static JsonNode build() {
        var parameter = object(
            "name", string(64), "valueType", enumeration(TYPES), "required", type("boolean"), "nullable", type("boolean"), "requestPath", string(512),
            "itemType", nullable(enumeration(TYPES.subList(0, 7))),
            "defaultValue", anyOf(type("null"), string(4096), type("number"), type("boolean"), array(anyOf(string(4096), type("number"), type("boolean")), 100)));
        var jsonObject = object("json", string(16_384));
        var response = object("shape", enumeration(List.of("object", "array", "rows")), "fields", array(object("name", string(128), "valueType", enumeration(TYPES)), 200), "envelope", nullable(jsonObject));
        var proposal = object("sql", string(100_000), "parameters", array(parameter, 100), "requestExample", jsonObject,
            "responseContract", response, "outputFields", array(string(128), 200), "usedTables", array(object("schema", string(128), "name", string(128)), 20), "changeSummary", array(string(2000), 20));
        return object("status", enumeration(List.of("needs_clarification", "proposed")), "questions", array(object("id", string(128), "text", string(2000)), 20),
            "requirements", object("businessLogic", string(16_384), "relations", array(string(2000), 100), "inputs", array(string(2000), 100), "outputs", array(string(2000), 100)),
            "assumptions", array(string(2000), 20), "proposal", nullable(proposal));
    }
    private static ObjectNode object(Object... pairs) {
        ObjectNode node = type("object"); node.put("additionalProperties", false);
        ObjectNode properties = node.putObject("properties"); ArrayNode required = node.putArray("required");
        for (int i=0; i<pairs.length; i+=2) { properties.set((String)pairs[i], (JsonNode)pairs[i+1]); required.add((String)pairs[i]); }
        return node;
    }
    private static ObjectNode type(String name) { return JSON.createObjectNode().put("type", name); }
    private static ObjectNode string(int max) { return type("string").put("maxLength", max); }
    private static ObjectNode array(JsonNode items, int max) { ObjectNode n=type("array").put("maxItems", max); n.set("items", items); return n; }
    private static ObjectNode enumeration(List<String> values) { ObjectNode n=type("string"); ArrayNode a=n.putArray("enum"); values.forEach(a::add); return n; }
    private static ObjectNode nullable(JsonNode value) { return anyOf(value, type("null")); }
    private static ObjectNode anyOf(JsonNode... values) { ObjectNode n=JSON.createObjectNode(); ArrayNode a=n.putArray("anyOf"); for (var v:values) a.add(v); return n; }
    private static void checkNode(JsonNode value, JsonNode schema, String path, int depth) {
        require(depth <= 32, "OUTPUT_LIMIT", "输出嵌套过深");
        if (schema.has("anyOf")) {
            for (JsonNode alternative : schema.path("anyOf")) try { checkNode(value, alternative, path, depth + 1); return; } catch (ValidationFailure ignored) {}
            throw fail("OUTPUT_CONTRACT", path + " 不符合任何允许的结构");
        }
        String type = schema.path("type").asString();
        boolean valid = switch(type) { case "object" -> value.isObject(); case "array" -> value.isArray(); case "string" -> value.isString(); case "number" -> value.isNumber(); case "boolean" -> value.isBoolean(); case "null" -> value.isNull(); default -> false; };
        require(valid, "OUTPUT_CONTRACT", path + " 类型必须为 " + type);
        if (schema.has("enum")) require(strings(schema.path("enum")).contains(value.asString()), "OUTPUT_CONTRACT", path + " 不在允许值中");
        if (value.isString()) require(value.asString().length() <= schema.path("maxLength").asInt(Integer.MAX_VALUE), "OUTPUT_LIMIT", path + " 字符串超长");
        if (value.isArray()) {
            require(value.size() <= schema.path("maxItems").asInt(), "OUTPUT_LIMIT", path + " 数组超长");
            for (int i=0;i<value.size();i++) checkNode(value.get(i), schema.path("items"), path + "[" + i + "]", depth + 1);
        }
        if (value.isObject()) {
            for (String name : strings(schema.path("required"))) require(value.has(name), "OUTPUT_CONTRACT", path + " 缺少字段 " + name);
            for (var field : value.properties()) {
                require(schema.path("properties").has(field.getKey()), "OUTPUT_CONTRACT", path + " 含未知字段 " + field.getKey());
                checkNode(field.getValue(), schema.path("properties").path(field.getKey()), path + "." + field.getKey(), depth + 1);
            }
        }
    }
}
