package com.lingye.server.bootstrap.web;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/** 对齐 docs/改造/03-接口契约.md 管理 API 错误体。 */
public record ApiError(
        String code,
        String message,
        String requestId,
        String field,
        List<Map<String, String>> blockReasons,
        Map<String, Object> details) {

    public static ApiError of(String code, String message, String requestId) {
        return new ApiError(code, message, requestId, null, List.of(), Map.of());
    }

    public static ApiError of(String code, String message, String requestId, String field) {
        return new ApiError(code, message, requestId, field, List.of(), Map.of());
    }

    public ApiError withBlockReasons(List<Map<String, String>> reasons) {
        return new ApiError(code, message, requestId, field,
                reasons == null ? List.of() : List.copyOf(reasons),
                details == null ? Map.of() : details);
    }

    public ApiError withDetails(Map<String, Object> more) {
        return new ApiError(code, message, requestId, field, blockReasons,
                more == null ? Map.of() : Collections.unmodifiableMap(more));
    }
}
