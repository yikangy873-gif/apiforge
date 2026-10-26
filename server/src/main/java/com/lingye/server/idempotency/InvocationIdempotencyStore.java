package com.lingye.server.idempotency;

/** Internal persistence boundary: inputs are SHA-256 hashes and bodies are AES-GCM ciphertext. */
public interface InvocationIdempotencyStore {
    record Entry(String scopeHash, String keyHash, String fingerprintHash, String owner,
                 String state, long createdAt, Long completedAt, Integer status,
                 String responseCipher, long reservedBytes) {}
    record Claim(boolean admitted, Entry entry) {}
    /** Capacity persisted with the store. It governs every process that shares the store, whatever each one configures. */
    record CapacityLimits(int maxRecords, long maxStoredBytes, int maxResponseBytes) {}
    /** Persisted totals plus what an operator must watch: unknown claims never expire on their own. */
    record Usage(int records, long storedBytes, int unknownRecords, Long oldestUnknownAt, Long oldestCompletedAt, CapacityLimits capacity) {}
    /** Outcome of an operator resolving an unknown claim; anything but RESOLVED leaves the store unchanged. */
    enum Resolution { RESOLVED, MISSING, NOT_UNKNOWN, CHANGED }
    Claim claim(String scopeHash, String keyHash, String fingerprintHash);
    Entry lookup(String scopeHash, String keyHash);
    void complete(String scopeHash, String keyHash, String owner, int status, String responseCipher);

    /**
     * Deletes an unknown claim owned by {@code owner} and returns its reserved capacity.
     * A different owner or a completed record is left unchanged and reported as unavailable.
     */
    void release(String scopeHash, String keyHash, String owner);

    /**
     * Deletes at most {@code limit} completed records whose completion time is before {@code completedBefore}
     * (Unix milliseconds) and returns their capacity. Unknown claims are never deleted. Returns the number removed;
     * a store may remove fewer than {@code limit} per call, so callers repeat until it returns 0.
     */
    int purgeCompleted(long completedBefore, int limit);

    /**
     * Operator resolution of the unknown claim created at {@code createdAt}, after its business result was checked by hand.
     * The owner is not required: the claiming process may be gone. {@code cipher == null} deletes the claim and returns its
     * capacity, so the key runs again; otherwise the claim becomes completed with {@code status} and {@code cipher}.
     */
    Resolution resolveUnknown(String scopeHash, String keyHash, long createdAt, int status, String cipher);

    /**
     * Replaces the persisted capacity, in the same lock as claims, once {@link InvocationIdempotency#checkCapacityChange}
     * accepts it for the current totals. Returns the capacity it replaced.
     */
    CapacityLimits reconfigure(CapacityLimits next);

    Usage usage();
}
