package com.lingye.server.idempotency;

import com.lingye.server.RuleException;
import com.lingye.server.datasource.SecretBox;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;

/** At most one admitted attempt per scoped key, never an exactly-once business transaction. */
public final class InvocationIdempotency {
    private final InvocationIdempotencyStore store;
    private final SecretBox secrets;
    private final IdempotencyLimits limits;
    /** Claims this process is executing right now; an operator must not resolve them. */
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(InvocationIdempotency.class);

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
    /**
     * Capacity snapshot for operators; unknown claims need manual reconciliation and are never purged.
     * The maxima are the persisted ones; {@code configured} is what this process would have used for a new store.
     */
    public record Capacity(int records, int maxRecords, long storedBytes, long maxStoredBytes, int unknownRecords,
                           Long oldestUnknownAt, Long oldestCompletedAt, int retentionHours, int maxResponseBytes,
                           long reservationBytes, InvocationIdempotencyStore.CapacityLimits configured) {}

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
                // The store already bounded the ciphertext by the persisted ceiling, which may exceed this process's own.
                String body = secrets.decrypt(entry.responseCipher());
                if (body == null || entry.status() == null || entry.status() < 100 || entry.status() > 599) throw unavailable();
                return new StoredResponse(entry.status(), body, true);
            } catch (RuntimeException error) { throw unavailable(); }
        }
        ExecutionAttempt attempt = new ExecutionAttempt();
        String flight = scopeHash + ":" + keyHash;
        inFlight.add(flight);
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
        } finally { inFlight.remove(flight); }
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
        var usage = store.usage(); var persisted = usage.capacity();
        return new Capacity(usage.records(), persisted.maxRecords(), usage.storedBytes(), persisted.maxStoredBytes(), usage.unknownRecords(),
                usage.oldestUnknownAt(), usage.oldestCompletedAt(), limits.retentionHours(), persisted.maxResponseBytes(),
                IdempotencyLimits.reservationBytes(persisted.maxResponseBytes()), configured(limits));
    }

    /**
     * Operator resolution of an unknown claim after its business result was checked by hand. {@code createdAt} must be the
     * value the operator saw in {@link #lookup}, so a claim released and taken again in between is never touched.
     * {@code executed == null}: the business did not happen; the claim is deleted and the same key runs again.
     * Otherwise the business did happen; the claim becomes completed with {@code executed}, replayed to the caller
     * and purged after the retention window like any completed result. Returns the status afterwards, or null if deleted.
     */
    public Status resolveUnknown(String scope, String key, long createdAt, StoredResponse executed, long nowMillis) {
        validateKey(key); validateIdentity(scope);
        String scopeHash = hash(scope), keyHash = hash(key);
        if (inFlight.contains(scopeHash + ":" + keyHash))
            throw failure(409, "IDEMPOTENCY_IN_FLIGHT", "本实例仍在执行该请求，不能处置");
        if (nowMillis - createdAt < limits.resolveMinAgeMillis())
            throw failure(409, "IDEMPOTENCY_RESOLVE_TOO_EARLY", "认领不足 " + limits.resolveMinAgeMinutes() + " 分钟，可能仍在执行，请稍后再处置");
        String cipher = null; int status = 0;
        if (executed != null) {
            if (executed.body() == null || executed.status() < 100 || executed.status() > 599) throw new IllegalArgumentException("invalid resolution response");
            cipher = secrets.encrypt(executed.body()); status = executed.status();
        }
        switch (store.resolveUnknown(scopeHash, keyHash, createdAt, status, cipher)) {
            case MISSING -> throw failure(404, "IDEMPOTENCY_NOT_FOUND", "没有该幂等记录");
            case NOT_UNKNOWN -> throw failure(409, "IDEMPOTENCY_NOT_UNKNOWN", "该记录已有确定结果，无需处置");
            case CHANGED -> throw failure(409, "IDEMPOTENCY_RECORD_CHANGED", "记录的认领时间与核对时不同，请重新查询状态后再处置");
            case RESOLVED -> { }
        }
        LOG.warn("idempotency unknown claim resolved by operator: scope={} createdAt={} resolution={}",
                scopeHash.substring(0, 12), createdAt, executed == null ? "not_executed" : "executed");
        return lookup(scope, key);
    }

    /**
     * Changes the persisted capacity for every process sharing the store; no restart is needed. Record and byte limits may
     * shrink while current records still fit; the single-response ceiling only grows, and never below this process's own.
     * Returns the capacity it replaced.
     */
    public InvocationIdempotencyStore.CapacityLimits reconfigure(InvocationIdempotencyStore.CapacityLimits next) {
        Objects.requireNonNull(next);
        if (next.maxResponseBytes() < limits.maxResponseBytes())
            throw failure(409, "IDEMPOTENCY_CAPACITY_CONFLICT", "单响应上限不能小于本实例配置的 " + limits.maxResponseBytes() + " 字节");
        var before = store.reconfigure(next);
        LOG.warn("idempotency capacity changed by operator: {} -> {}", before, next);
        return before;
    }

    /** Shared by both stores, under the same lock as claims. */
    static void checkCapacityChange(InvocationIdempotencyStore.CapacityLimits current, int records, long storedBytes,
                                    InvocationIdempotencyStore.CapacityLimits next) {
        if (!IdempotencyLimits.validCapacity(next.maxRecords(), next.maxStoredBytes(), next.maxResponseBytes()))
            throw failure(400, "IDEMPOTENCY_CAPACITY_INVALID", "条数 1–1,000,000、总字节 1 KiB–1 TiB、单响应 1 字节–16 MiB");
        long reservation = IdempotencyLimits.reservationBytes(next.maxResponseBytes());
        if (next.maxStoredBytes() < reservation)
            throw failure(400, "IDEMPOTENCY_CAPACITY_INVALID", "总字节上限容不下一次认领的预留 " + reservation + " 字节");
        if (next.maxResponseBytes() < current.maxResponseBytes())
            throw failure(409, "IDEMPOTENCY_CAPACITY_CONFLICT", "单响应上限只能调大，当前为 " + current.maxResponseBytes() + " 字节");
        if (next.maxRecords() < records)
            throw failure(409, "IDEMPOTENCY_CAPACITY_CONFLICT", "新条数上限小于现有记录 " + records + " 条");
        if (next.maxStoredBytes() < storedBytes)
            throw failure(409, "IDEMPOTENCY_CAPACITY_CONFLICT", "新总字节上限小于现有占用 " + storedBytes + " 字节");
    }

    static InvocationIdempotencyStore.CapacityLimits configured(IdempotencyLimits limits) {
        return new InvocationIdempotencyStore.CapacityLimits(limits.maxRecords(), limits.maxStoredBytes(), limits.maxResponseBytes());
    }

    /** The persisted capacity governs; a differing configuration only seeds new stores. */
    static void warnIfConfigDiffers(IdempotencyLimits limits, InvocationIdempotencyStore.CapacityLimits persisted) {
        var configured = configured(limits);
        if (configured.equals(persisted)) return;
        if (limits.maxResponseBytes() > persisted.maxResponseBytes())
            LOG.error("idempotency: this process allows {} response bytes but the store keeps at most {}; keyed calls are refused "
                    + "until the store capacity is raised or this process is configured lower", limits.maxResponseBytes(), persisted.maxResponseBytes());
        else LOG.warn("idempotency: stored capacity {} governs; configured {} only applies to a new store", persisted, configured);
    }

    /** This process's ceiling, never above the persisted one (claims refuse otherwise), so the claim's reservation holds it. */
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
