package com.lingye.server.bootstrap.web;

import com.lingye.server.RuleException;
import com.lingye.server.contract.Platform;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.converter.HttpMessageNotReadableException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import com.lingye.server.http.PublicBusinessAccess;

/**
 * 统一错误骨架，与工作台依赖的既有形状一致：{code, message, field?, errorId?, ...details, requestId}。
 * 未预期异常交给 Platform 分类（状态码、文案与 errorId），并写入错误日志。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);
    private final ObjectProvider<Platform> platform;

    /** 独立 MockMvc 测试用：没有 Platform 时未预期异常回落为 INTERNAL。 */
    public GlobalExceptionHandler() { this.platform = null; }

    @org.springframework.beans.factory.annotation.Autowired
    public GlobalExceptionHandler(ObjectProvider<Platform> platform) { this.platform = platform; }

    /** 业务规则错误正文；正式调用入口在处理器外部也复用它。 */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> ruleBody(RuleException ex, String requestId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", ex.resolvedCode());
        body.put("message", ex.getMessage());
        if (ex.field != null) body.put("field", ex.field);
        if (ex.errorId != null) body.put("errorId", ex.errorId);
        if (ex.details != null) body.putAll(ex.details);
        return (Map<String, Object>) com.lingye.server.support.RequestIds.attach(body, requestId);
    }

    @ExceptionHandler(RuleException.class)
    public ResponseEntity<Map<String, Object>> rule(RuleException ex, HttpServletRequest request) {
        return ResponseEntity.status(ex.status).body(ruleBody(ex, RequestIdFilter.current(request)));
    }

    /** 请求体无法按 JSON 解析：400 VALIDATION。 */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> unreadable(HttpMessageNotReadableException ex, HttpServletRequest request) {
        return rule(RuleException.bad("无法按 JSON 解析"), request);
    }

    /** 没有任何路由匹配（含未发布的自定义路径）：404 NOT_FOUND，不当作服务内部错误。 */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Map<String, Object>> noRoute(NoResourceFoundException ex, HttpServletRequest request) {
        return rule(RuleException.notFound(PublicBusinessAccess.NOT_FOUND_MESSAGE), request);
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<?> fileTooLarge(MaxUploadSizeExceededException ex, HttpServletRequest request) {
        if (!fileRequest(request)) return other(ex, request);
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                .body(ApiError.of("FILE_TOO_LARGE", "文件超过大小限制", RequestIdFilter.current(request)));
    }

    // Multipart parsing precedes handler selection, so controller-scoped advice cannot handle it.
    @ExceptionHandler(MultipartException.class)
    public ResponseEntity<?> invalidFileUpload(MultipartException ex, HttpServletRequest request) {
        if (!fileRequest(request)) return other(ex, request);
        return ResponseEntity.badRequest().body(ApiError.of("INVALID_FILE_UPLOAD",
                "请提交有效的 multipart/form-data 文件字段 file", RequestIdFilter.current(request)));
    }

    private static boolean fileRequest(HttpServletRequest request) {
        String path = request.getServletPath();
        return "/api/files".equals(path) || (path != null && path.startsWith("/api/files/"));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<?> other(Exception ex, HttpServletRequest request) {
        String requestId = RequestIdFilter.current(request);
        Platform target = platform == null ? null : platform.getIfAvailable();
        if (target == null) {
            log.error("unhandled error requestId={}", requestId, ex);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(ApiError.of("INTERNAL", "服务内部错误", requestId));
        }
        RuleException mapped = target.classifyUnexpected(ex);
        target.logError(mapped.errorId, ex);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("message", mapped.getMessage());
        body.put("errorId", mapped.errorId);
        return ResponseEntity.status(mapped.status).body(com.lingye.server.support.RequestIds.attach(body, requestId));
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
