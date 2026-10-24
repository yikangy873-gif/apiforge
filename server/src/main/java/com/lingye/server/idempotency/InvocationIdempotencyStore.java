package com.lingye.server.idempotency;

/** Internal persistence boundary: inputs are SHA-256 hashes and bodies are AES-GCM ciphertext. */
public interface InvocationIdempotencyStore {
    record Entry(String scopeHash, String keyHash, String fingerprintHash, String owner,
                 String state, long createdAt, Long completedAt, Integer status,
                 String responseCipher, long reservedBytes) {}
    record Claim(boolean admitted, Entry entry) {}
    /** Persisted totals plus what an operator must watch: unknown claims never expire on their own. */
    record Usage(int records, long storedBytes, int unknownRecords, Long oldestUnknownAt, Long oldestCompletedAt) {}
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

    Usage usage();
}
