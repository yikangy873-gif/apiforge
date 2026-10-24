package com.lingye.server.idempotency;

import com.lingye.server.RuleException;
import com.lingye.server.datasource.SecretBox;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;

/** At most one admitted attempt per scoped key, never an exactly-once business transaction. */
public final class InvocationIdempotency {
    private final InvocationIdempotencyStore store;
    private final SecretBox secrets;
    private final IdempotencyLimits limits;

    public InvocationIdempotency(InvocationIdempotencyStore store, SecretBox secrets, IdempotencyLimits limits) {
        this.store = Objects.requireNonNull(store); this.secrets = Objects.requireNonNull(secrets); this.limits = Objects.requireNonNull(limits);
    }

    /** Records removed per purge call; each call is one short store transaction or snapshot rewrite. */
    static final int PURGE_BATCH = 200;

    public record StoredResponse(int status, String body, boolean replayed) {
        public StoredResponse(int status, String body) { this(status, body, false); }
    }
    /**
     * Contains neither response data nor caller identity, key or request fingerprint.
     * {@code expiresAt}: a completed result is kept at least until then and may be purged afterwards; unknown never expires.
     */
    public record Status(String state, long createdAt, Long completedAt, Integer status, Long expiresAt) {}
    /** Capacity snapshot for operators; unknown claims need manual reconciliation and are never purged. */
    public record Capacity(int records, int maxRecords, long storedBytes, long maxStoredBytes, int unknownRecords,
                           Long oldestUnknownAt, Long oldestCompletedAt, int retentionHours) {}

    public StoredResponse execute(String scope, String key, String fingerprint, Supplier<StoredResponse> invocation) {
        Objects.requireNonNull(invocation);
        return execute(scope, key, fingerprint, attempt -> {
            attempt.markStarted();
            return invocation.get();
        });
    }

    public StoredResponse execute(String scope, String key, String fingerprint, Function<ExecutionAttempt, StoredResponse> invocation) {
        validateKey(key); validateIdentity(scope); validateIdentity(fingerprint); Objects.requireNonNull(invocation);
        String scopeHash = hash(scope), keyHash = hash(key), fingerprintHash = hash(fingerprint);
        InvocationIdempotencyStore.Claim claim = store.claim(scopeHash, keyHash, fingerprintHash);
        var entry = claim.entry();
        if (!entry.fingerprintHash().equals(fingerprintHash))
            throw failure(409, "IDEMPOTENCY_CONFLICT", "同一幂等键的请求内容不同");
        if (!claim.admitted()) {
            if (!"completed".equals(entry.state())) throw unknown();
            try {
                String body = secrets.decrypt(entry.responseCipher());
                checkResponse(new StoredResponse(entry.status(), body));
                return new StoredResponse(entry.status(), body, true);
            } catch (RuntimeException error) { throw unavailable(); }
        }
        ExecutionAttempt attempt = new ExecutionAttempt();
        try {
            StoredResponse response = Objects.requireNonNull(invocation.apply(attempt));
            if (!attempt.started() && response.status() >= 400 && response.status() <= 599 && response.body() != null) {
                // Release failure must keep the unknown claim. Never tell the caller the key is free.
                store.release(scopeHash, keyHash, entry.owner());
                return new StoredResponse(response.status(), response.body(), false);
            }
            checkResponse(response);
            String cipher = secrets.encrypt(response.body());
            store.complete(scopeHash, keyHash, entry.owner(), response.status(), cipher);
            return new StoredResponse(response.status(), response.body(), false);
        } catch (RuntimeException error) {
            // A failed release, a started failure, or an exception all leave the unknown claim in place.
            throw unknown();
        }
    }

    public Status lookup(String scope, String key) {
        validateKey(key); validateIdentity(scope);
        var entry = store.lookup(hash(scope), hash(key));
        return entry == null ? null : new Status(entry.state(), entry.createdAt(), entry.completedAt(), entry.status(),
                entry.completedAt() == null ? null : entry.completedAt() + limits.retentionMillis());
    }

    /**
     * Removes completed records older than the retention window at {@code nowMillis}, in short batches, until none is
     * left, the deadline passes or the thread is interrupted. Unknown claims stay. Afterwards the same key is a new request.
     */
    public int purgeExpired(long nowMillis, long deadlineNanos) {
        long completedBefore = nowMillis - limits.retentionMillis();
        int total = 0;
        while (!Thread.currentThread().isInterrupted() && System.nanoTime() < deadlineNanos) {
            int removed = store.purgeCompleted(completedBefore, PURGE_BATCH);
            if (removed == 0) break;
            total += removed;
            // Let waiting claims take the capacity lock between batches.
            try { Thread.sleep(5); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        }
        return total;
    }

    public Capacity usage() {
        var usage = store.usage();
        return new Capacity(usage.records(), limits.maxRecords(), usage.storedBytes(), limits.maxStoredBytes(), usage.unknownRecords(),
                usage.oldestUnknownAt(), usage.oldestCompletedAt(), limits.retentionHours());
    }

    private void checkResponse(StoredResponse response) {
        if (response.status() < 100 || response.status() > 599 || response.body() == null
                || response.body().length() > limits.maxResponseBytes()
                || response.body().getBytes(StandardCharsets.UTF_8).length > limits.maxResponseBytes()) throw unknown();
    }

    public static void validateKey(String key) {
        if (key == null || !key.matches("[A-Za-z0-9._:-]{8,128}"))
            throw failure(400, "IDEMPOTENCY_KEY_INVALID", "Idempotency-Key 必须为 8–128 位字母、数字或 . _ : -");
    }

    private static void validateIdentity(String identity) {
        if (identity == null || identity.isBlank() || identity.length() > 1024 * 1024)
            throw failure(400, "IDEMPOTENCY_IDENTITY_INVALID", "幂等请求身份无效或超过预算");
    }

    static String hash(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
    }
    static RuleException failure(int status, String code, String message) { return new RuleException(status, message, null, null, null, null, code); }
    static RuleException unknown() { return failure(409, "IDEMPOTENCY_UNKNOWN", "执行中或结果未知，请查询后人工核对，禁止自动重试"); }
    static RuleException unavailable() { return failure(503, "IDEMPOTENCY_UNAVAILABLE", "幂等记录暂不可用，请保留原键并查询状态"); }
    static RuleException capacity() { return failure(429, "IDEMPOTENCY_CAPACITY", "幂等记录容量已满，请维护存储后重试"); }
}
