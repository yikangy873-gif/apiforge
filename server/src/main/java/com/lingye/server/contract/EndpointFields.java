package com.lingye.server.contract;

import com.lingye.server.RuleException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 接口配置字段的解析与规范化。保存（endpointFrom）与测试（testEndpointLocal）必须走同一组函数，
 * 否则同一份配置在两侧得到不同取值，测试证明的配置指纹对不上已保存版本，接口无法发布。
 * 约定：字段缺省或为 JSON null 时沿用当前值（新建时取默认值）。
 */
final class EndpointFields {
    static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "DELETE");
    private static final ObjectMapper JSON = new ObjectMapper();

    private EndpointFields() {}

    static String text(JsonNode body, String field, String fallback) {
        return body.has(field) && !body.path(field).isNull() ? body.path(field).asString(fallback == null ? "" : fallback) : fallback;
    }

    static String blankToNull(String value) { return value == null || value.isBlank() ? null : value; }

    static int number(JsonNode body, String field, int fallback, int min, int max, String label) {
        if (!body.has(field) || body.path(field).isNull()) return fallback;
        if (!body.path(field).isNumber()) throw RuleException.bad(label + "必须是整数", field);
        int value = body.path(field).asInt();
        if (value < min || value > max) throw RuleException.bad(label + "超出允许范围", field);
        return value;
    }

    /** 请求方法：去空白、转大写，只接受 GET/POST/PUT/DELETE。 */
    static String method(JsonNode body, String current) {
        String method = text(body, "method", current == null ? "POST" : current).trim().toUpperCase();
        if (!METHODS.contains(method)) throw RuleException.bad("方法只能是 GET、POST、PUT 或 DELETE", "method");
        return method;
    }

    static String sql(JsonNode body, String current) { return text(body, "sql", current == null ? "" : current); }

    /** 缺省沿用当前值；JSON null 与空白串都视为未选数据源。 */
    static String datasourceId(JsonNode body, String current) {
        return body.path("datasourceId").isNull() ? null : blankToNull(body.path("datasourceId").asString(current));
    }

    static int timeoutSec(JsonNode body, Integer current) { return number(body, "timeoutSec", current == null ? 5 : current, 1, 3600, "超时秒数"); }

    static int maxReturnRows(JsonNode body, Integer current) { return number(body, "maxReturnRows", current == null ? 1000 : current, 1, 100_000, "返回条数"); }

    static int maxAffectedRows(JsonNode body, Integer current) { return number(body, "maxAffectedRows", current == null ? 1 : current, 1, 100_000, "影响行数"); }

    /** Selected table identifiers are editor-only context, not executable configuration. */
    static ArrayNode selectedTables(JsonNode input) {
        ArrayNode normalized = JSON.createArrayNode();
        if (input == null || input.isNull()) return normalized;
        if (!input.isArray() || input.size() > 100) throw RuleException.field("selectedTables", "数据表选择必须是数组，最多 100 张表");
        Set<String> seen = new HashSet<>();
        for (JsonNode table : input) {
            if (!table.isObject() || !table.path("schema").isString() || !table.path("name").isString())
                throw RuleException.field("selectedTables", "每张表需要 schema 和 name");
            String schema = table.path("schema").asString(), name = table.path("name").asString();
            if (schema.isEmpty() || name.isEmpty() || schema.length() > 256 || name.length() > 256 || schema.indexOf('\0') >= 0 || name.indexOf('\0') >= 0)
                throw RuleException.field("selectedTables", "数据表标识不合法");
            if (seen.add(schema + "\0" + name)) normalized.addObject().put("schema", schema).put("name", name);
        }
        return normalized;
    }

    /** Bounded editor-only requirements; never part of a runtime revision or published contract. */
    static ObjectNode agentContext(JsonNode input, String datasourceId) {
        if (input == null || input.isNull() || datasourceId == null) return null;
        if (!input.isObject() || JSON.writeValueAsBytes(input).length > 65536)
            throw RuleException.field("agentContext", "Agent 需求必须为不超过 64 KiB 的对象");
        for (var entry : input.properties()) if (!Set.of("schemaVersion", "datasourceId", "requirements", "relations").contains(entry.getKey()))
            throw RuleException.field("agentContext", "Agent 需求包含不支持的字段");
        if (!input.path("schemaVersion").isIntegralNumber() || input.path("schemaVersion").asInt() != 1 || !input.path("datasourceId").isString())
            throw RuleException.field("agentContext", "Agent 需求版本或数据源不合法");
        if (!datasourceId.equals(input.path("datasourceId").asString())) return null;
        JsonNode requirements = input.path("requirements");
        if (!requirements.isObject()) throw RuleException.field("agentContext", "Agent 需求摘要必须为对象");
        for (var entry : requirements.properties()) if (!Set.of("businessLogic", "inputs", "outputs").contains(entry.getKey()))
            throw RuleException.field("agentContext", "Agent 需求摘要包含不支持的字段");
        if (!requirements.path("businessLogic").isString() || requirements.path("businessLogic").asString().getBytes(StandardCharsets.UTF_8).length > 16384)
            throw RuleException.field("agentContext", "业务逻辑说明不能超过 16 KiB");
        for (JsonNode list : List.of(input.path("relations"), requirements.path("inputs"), requirements.path("outputs"))) {
            if (!list.isArray() || list.size() > 100) throw RuleException.field("agentContext", "需求列表必须是最多 100 项的文本数组");
            for (JsonNode item : list) if (!item.isString() || item.asString().getBytes(StandardCharsets.UTF_8).length > 4096)
                throw RuleException.field("agentContext", "每条需求说明不能超过 4 KiB");
        }
        return ((ObjectNode) input).deepCopy();
    }

    /** Editor input is saved independently of executable configuration and public request examples. */
    static ObjectNode testInput(JsonNode input) {
        if (input == null || input.isNull()) return null;
        if (!input.isObject()) throw RuleException.field("testInput", "测试输入必须是 JSON 对象");
        ObjectNode normalized = JSON.createObjectNode();
        for (String key : List.of("payload", "headers", "query")) {
            JsonNode value = input.get(key);
            if (value == null) value = JSON.createObjectNode();
            if (!value.isObject()) throw RuleException.field("testInput." + key, "测试输入的 " + key + " 必须是 JSON 对象");
            if ("headers".equals(key)) for (var header : value.properties()) {
                if (!header.getValue().isString())
                    throw RuleException.field("testInput.headers." + header.getKey(), "测试请求头的值必须是字符串");
            }
            normalized.set(key, value.deepCopy());
        }
        return normalized;
    }

    static String responseScript(JsonNode body, Endpoint current) {
        String value = current == null ? "" : current.responseScript;
        if(body.has("responseScript")) {
            if(!body.path("responseScript").isString()) throw RuleException.bad("返回脚本必须是文本", "responseScript");
            value=body.path("responseScript").asString();
        }
        com.lingye.server.transform.GroovyResponseTransform.validate(value);
        return value==null?"":value;
    }

    static String responseEncoding(JsonNode body, Endpoint current) {
        String value = text(body, "responseEncoding", current == null ? "legacy" : current.responseEncoding);
        if (!Set.of("legacy", "structured").contains(value)) throw RuleException.bad("响应编码只能是 legacy 或 structured", "responseEncoding");
        return value;
    }

    static String responseShape(JsonNode body, Endpoint current) {
        String fallback = current == null || current.responseShape == null || current.responseShape.isBlank() ? "rows" : current.responseShape;
        if (!body.has("responseShape") || body.path("responseShape").isNull()) return knownShape(fallback);
        JsonNode node = body.path("responseShape");
        if (!node.isString()) throw RuleException.bad("返回外形只能是 rows、array、object", "responseShape");
        return knownShape(node.asString());
    }

    private static String knownShape(String value) {
        String shape = value == null ? "" : value.trim();
        if (shape.equals("rows") || shape.equals("array") || shape.equals("object")) return shape;
        throw RuleException.bad("返回外形只能是 rows、array、object", "responseShape");
    }

    /** 不填或空白用默认。结果码参与草稿修订；发布快照保持原值直到重新测试并发布。 */
    static String resultText(JsonNode body, String field, String current, String fallback, int max, String label) {
        String kept = current == null || current.isBlank() ? fallback : current;
        if (!body.has(field) || body.path(field).isNull()) return kept;
        JsonNode node = body.path(field);
        if (!node.isString()) throw RuleException.bad(label + "必须是文本", field);
        String value = node.asString().trim();
        if (value.isEmpty()) return fallback;
        if (value.length() > max) throw RuleException.bad(label + "超出允许长度", field);
        return value;
    }
}
