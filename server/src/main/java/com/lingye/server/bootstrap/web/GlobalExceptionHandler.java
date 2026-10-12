package com.lingye.server.bootstrap.web;

import com.lingye.server.RuleException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** 统一错误骨架：始终带 requestId，对齐 03-接口契约。 */
@RestControllerAdvice
public class GlobalExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(RuleException.class)
    public ResponseEntity<ApiError> rule(RuleException ex, HttpServletRequest request) {
        String requestId = RequestIdFilter.current(request);
        String code = ex.resolvedCode();
        ApiError body = ApiError.of(code, safeMessage(ex), requestId, ex.field);
        if (ex.details != null && !ex.details.isEmpty()) {
            body = body.withDetails(ex.details);
            @SuppressWarnings("unchecked")
            Object reasons = ex.details.get("blockReasons");
            if (reasons instanceof java.util.List<?> list) {
                java.util.List<java.util.Map<String, String>> mapped = new java.util.ArrayList<>();
                for (Object item : list) {
                    if (item instanceof java.util.Map<?, ?> m) {
                        java.util.Map<String, String> row = new java.util.LinkedHashMap<>();
                        m.forEach((k, v) -> row.put(String.valueOf(k), v == null ? null : String.valueOf(v)));
                        mapped.add(row);
                    }
                }
                body = body.withBlockReasons(mapped);
            }
        }
        HttpStatus status = HttpStatus.resolve(ex.status);
        if (status == null) status = HttpStatus.BAD_REQUEST;
        return ResponseEntity.status(status).body(body);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiError> badArg(IllegalArgumentException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ApiError.of("VALIDATION", safeMessage(ex), RequestIdFilter.current(request)));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<ApiError> badState(IllegalStateException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(ApiError.of("VERSION_CONFLICT", safeMessage(ex), RequestIdFilter.current(request)));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> other(Exception ex, HttpServletRequest request) {
        String requestId = RequestIdFilter.current(request);
        log.error("unhandled error requestId={}", requestId, ex);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ApiError.of("INTERNAL", "服务内部错误", requestId));
    }

    private static String safeMessage(Throwable ex) {
        String m = ex.getMessage();
        if (m == null || m.isBlank()) return "请求无法处理";
        // 粗脱敏：不把疑似口令片段带回客户端
        String lower = m.toLowerCase();
        if (lower.contains("password=") || lower.contains("pwd=")) {
            return "请求无法处理";
        }
        return m;
    }
}
