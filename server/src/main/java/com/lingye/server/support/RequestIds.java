package com.lingye.server.support;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.node.ObjectNode;

/** 请求 ID：头名、生成、写入错误/管理响应体。 */
public final class RequestIds {
    public static final String HEADER = "X-Request-Id";

    private RequestIds() {}

    public static String resolve(String incoming) {
        if (incoming == null || incoming.isBlank()) return UUID.randomUUID().toString();
        return incoming.trim();
    }

    /** 若 body 为 ObjectNode 或 Map，写入 requestId（已有则不覆盖）。其它类型原样返回。 */
    public static Object attach(Object body, String requestId) {
        if (requestId == null || requestId.isBlank() || body == null) return body;
        if (body instanceof ObjectNode node) {
            if (!node.has("requestId")) node.put("requestId", requestId);
            return node;
        }
        if (body instanceof Map<?, ?> map) {
            LinkedHashMap<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                copy.put(String.valueOf(e.getKey()), e.getValue());
            }
            copy.putIfAbsent("requestId", requestId);
            return copy;
        }
        return body;
    }
}
