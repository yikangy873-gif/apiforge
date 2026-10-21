package com.lingye.server.http;

import com.lingye.server.RuleException;
import tools.jackson.databind.JsonNode;

/** 发布协议。读取时缺失、null 或无法识别的旧值都视为 https，不因此判缓存失效。 */
public final class EndpointTransport {
    public static final String HTTPS = "https";
    public static final String HTTP = "http";
    public static final String BOTH = "both";
    public static final String INVALID = "发布协议只能是 https、http 或 both";

    private EndpointTransport() {}

    public static String stored(String value) {
        if (HTTPS.equals(value) || HTTP.equals(value) || BOTH.equals(value)) return value;
        return HTTPS;
    }

    public static String stored(JsonNode node) {
        if (node == null || !node.has("transport") || node.get("transport") == null || node.get("transport").isNull()
                || !node.get("transport").isTextual()) return HTTPS;
        return stored(node.get("transport").asString());
    }

    /** 请求体缺省沿用当前值；显式给出非法值（含 null）则拒绝。 */
    public static String fromBody(JsonNode body, String current) {
        if (body == null || !body.has("transport")) return stored(current);
        return require(body.get("transport"));
    }

    public static String require(JsonNode node) {
        if (node == null || node.isNull() || !node.isTextual()) throw RuleException.bad(INVALID, "transport");
        String value = node.asString();
        if (!HTTPS.equals(value) && !HTTP.equals(value) && !BOTH.equals(value)) throw RuleException.bad(INVALID, "transport");
        return value;
    }
}
