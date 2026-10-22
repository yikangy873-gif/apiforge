package com.lingye.server;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** 业务规则拒绝。message 面向调用方，不得包含密码。 */
public final class RuleException extends RuntimeException {
    public final int status;
    public final String field;
    public final String limit;
    public final String outcome;
    public final String errorId;
    /** 契约错误码，如 VERSION_CONFLICT；可空，由 resolvedCode() 推导。 */
    public final String code;
    public final Map<String, Object> details = new LinkedHashMap<>();
    /** 正式调用已按发布快照渲染的错误外壳。不进入 details，也不写入业务成功响应。 */
    public Object responseShell;

    public RuleException(int status, String message, String field, String limit, String outcome) {
        this(status, message, field, limit, outcome, null, null);
    }

    public RuleException(int status, String message, String field, String limit, String outcome, String errorId) {
        this(status, message, field, limit, outcome, errorId, null);
    }

    public RuleException(int status, String message, String field, String limit, String outcome, String errorId, String code) {
        super(message);
        this.status = status;
        this.field = field;
        this.limit = limit;
        this.outcome = outcome;
        this.errorId = errorId;
        this.code = code;
    }

    public static String newErrorId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    public static RuleException bad(String message) {
        return new RuleException(400, message, null, null, null);
    }

    public static RuleException bad(String message, String field) {
        return new RuleException(400, message, field, null, null);
    }

    public static RuleException field(String field, String message) {
        return new RuleException(400, message, field, null, null);
    }

    public static RuleException limit(String limit, String message) {
        return new RuleException(400, message, null, limit, null);
    }

    public static RuleException conflict(String message) {
        return new RuleException(409, message, null, null, null);
    }

    public static RuleException conflict(String message, java.util.Map<String, Object> details) {
        RuleException error = conflict(message);
        if (details != null) error.details.putAll(details);
        return error;
    }

    /** 乐观锁冲突：HTTP 409 + VERSION_CONFLICT，details 含服务端 rowVersion。 */
    public static RuleException versionConflict(String message, long serverRowVersion) {
        RuleException error = new RuleException(409, message, "rowVersion", null, null, null, "VERSION_CONFLICT");
        error.details.put("rowVersion", serverRowVersion);
        return error;
    }

    public static RuleException notFound(String message) {
        return new RuleException(404, message, null, null, null);
    }

    public static RuleException unknown() {
        return new RuleException(409, "结果未知", null, null, "未知");
    }

    /** 正式调用等需要对外编号的错误。 */
    public static RuleException coded(int status, String message) {
        return new RuleException(status, message, null, null, null, newErrorId());
    }

    public static RuleException coded(int status, String message, String field) {
        return new RuleException(status, message, field, null, null, newErrorId());
    }

    public RuleException withErrorId() {
        if (errorId != null) return this;
        RuleException copy = new RuleException(status, getMessage(), field, limit, outcome, newErrorId(), code);
        copy.details.putAll(details);
        copy.responseShell = responseShell;
        return copy;
    }

    /** 对齐 03-接口契约错误码；正式调用的对外口径见 docs/设计/2026-10-22-对外调用错误规范.md。 */
    public String resolvedCode() {
        if (code != null && !code.isBlank()) return code;
        if (details.containsKey("blockReasons")) return "PUBLISH_BLOCKED";
        return switch (status) {
            case 404 -> "NOT_FOUND";
            case 405 -> "METHOD_NOT_ALLOWED";
            case 409 -> "VERSION_CONFLICT";
            case 413 -> "PAYLOAD_TOO_LARGE";
            case 429 -> "BUSY";
            case 503 -> "DATASOURCE_UNAVAILABLE";
            case 504 -> "TIMEOUT";
            default -> status >= 500 ? "INTERNAL" : "VALIDATION";
        };
    }
}
