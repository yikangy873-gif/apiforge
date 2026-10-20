package com.lingye.server.http;

import com.lingye.server.RuleException;
import com.lingye.server.contract.EndpointRoutePolicy;
import com.lingye.server.idempotency.InvocationIdempotency;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import tools.jackson.databind.ObjectMapper;

/** Fingerprints exact request content; secrets never leave this request as plaintext. */
public final class InvocationRequestIdentity {
    private static final Set<String> WRITE_METHODS = Set.of("POST", "PUT", "DELETE");
    private static final Set<String> TRANSPORT_HEADERS = Set.of(
            "host", "connection", "content-length", "transfer-encoding", "accept-encoding",
            "idempotency-key", "x-request-id", "traceparent", "tracestate");
    private static final ObjectMapper JSON = new ObjectMapper();
    private InvocationRequestIdentity() {}
    public record Request(String scope, String key, String fingerprint) {}

    public static Map<String, Object> headers(Iterable<String> names, Function<String, List<String>> values) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (String name : names) {
            String lower = name.toLowerCase(Locale.ROOT);
            List<String> found = values.apply(name);
            if (found == null || found.isEmpty()) continue;
            if (Set.of("idempotency-key", "authorization", "cookie", "x-api-key").contains(lower)
                    && (found.size() != 1 || result.containsKey(lower))) throw invalid("调用身份或幂等请求头不能重复");
            result.put(lower, found.getFirst());
        }
        return result;
    }

    public static Request prepare(String method, String path, String body, String query,
                                  Map<String, Object> headers, boolean required) {
        String verb = method == null ? "" : method.toUpperCase(Locale.ROOT);
        if (!WRITE_METHODS.contains(verb)) return null;
        // A legacy write without a key keeps its old behavior: do not inspect header values at all.
        if (!required && !hasIdempotencyKey(headers)) return null;
        Map<String, String> normalized = normalizedHeaders(headers);
        String key = normalized.get("idempotency-key");
        if (key == null) {
            if (required) throw new RuleException(400, "写请求必须提供 Idempotency-Key", "Idempotency-Key",
                    null, null, null, "IDEMPOTENCY_KEY_REQUIRED");
            return null;
        }
        InvocationIdempotency.validateKey(key);
        String rawBody = body == null ? "" : body;
        String rawQuery = query == null ? "" : query;
        if (rawBody.length() > 1_000_000 || rawBody.getBytes(StandardCharsets.UTF_8).length > 1_000_000
                || rawQuery.length() > 65_536) throw invalid("幂等请求内容超过预算");
        Map<String, String> functional = new TreeMap<>(normalized);
        TRANSPORT_HEADERS.forEach(functional::remove);
        String fingerprint = hash(JSON.writeValueAsString(canonical("body", rawBody, "query", rawQuery, "headers", functional)));
        return new Request(scope(verb, path, normalized), key, fingerprint);
    }

    public static String scope(String method, String path, Map<String, ?> headers) {
        String verb = method == null ? "" : method.toUpperCase(Locale.ROOT);
        String route = EndpointRoutePolicy.routingKey(path);
        if (!WRITE_METHODS.contains(verb) || route == null || route.length() > 512)
            throw invalid("幂等状态需要有效的写请求方法与完整路径");
        Map<String, String> normalized = normalizedHeaders(headers);
        Map<String, String> credentials = new TreeMap<>();
        for (String header : List.of("authorization", "cookie", "x-api-key"))
            if (normalized.containsKey(header)) credentials.put(header, normalized.get(header));
        return hash(JSON.writeValueAsString(canonical("method", verb, "path", route, "credentials", credentials)));
    }

    /** Key presence only. Values are ignored so a missing key cannot fail on unrelated header types. */
    private static boolean hasIdempotencyKey(Map<String, ?> headers) {
        if (headers == null) return false;
        for (String name : headers.keySet()) {
            if (name != null && "idempotency-key".equals(name.toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }

    /** Object keys are sorted so the hashed JSON is identical across JVM processes. */
    private static Map<String, Object> canonical(String first, Object firstValue, String second, Object secondValue, String third, Object thirdValue) {
        Map<String, Object> result = new TreeMap<>();
        result.put(first, firstValue);
        result.put(second, secondValue);
        result.put(third, thirdValue);
        return result;
    }

    private static Map<String, String> normalizedHeaders(Map<String, ?> headers) {
        Map<String, String> result = new TreeMap<>();
        int chars = 0;
        if (headers == null) return result;
        for (var entry : headers.entrySet()) {
            if (entry.getKey() == null || !(entry.getValue() instanceof String value))
                throw invalid("请求头需要单一字符串值");
            String name = entry.getKey().toLowerCase(Locale.ROOT);
            chars += name.length() + value.length();
            if (chars > 65_536 || result.size() >= 128 || result.putIfAbsent(name, value) != null)
                throw invalid("请求头重复或超过预算");
        }
        return result;
    }

    public static boolean requireWriteKey() {
        String raw = System.getProperty("lingye.idempotency.requireWriteKey",
                System.getenv().getOrDefault("LINGYE_IDEMPOTENCY_REQUIRE_WRITE_KEY", "false"));
        if (!"true".equalsIgnoreCase(raw) && !"false".equalsIgnoreCase(raw))
            throw new IllegalArgumentException("LINGYE_IDEMPOTENCY_REQUIRE_WRITE_KEY 必须为 true 或 false");
        return Boolean.parseBoolean(raw);
    }

    private static String hash(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
    }
    private static RuleException invalid(String message) {
        return new RuleException(400, message, null, null, null, null, "IDEMPOTENCY_REQUEST_INVALID");
    }
}
