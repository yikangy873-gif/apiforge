package com.lingye.server.contract;

import com.lingye.server.RuleException;
import java.util.Set;
import tools.jackson.databind.JsonNode;

/**
 * 接口配置字段的解析与规范化。保存（endpointFrom）与测试（testEndpointLocal）必须走同一组函数，
 * 否则同一份配置在两侧得到不同取值，测试证明的配置指纹对不上已保存版本，接口无法发布。
 * 约定：字段缺省或为 JSON null 时沿用当前值（新建时取默认值）。
 */
final class EndpointFields {
    static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "DELETE");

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
}
