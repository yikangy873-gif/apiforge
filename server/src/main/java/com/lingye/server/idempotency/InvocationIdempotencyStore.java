package com.lingye.server.idempotency;

/** Internal persistence boundary: inputs are SHA-256 hashes and bodies are AES-GCM ciphertext. */
public interface InvocationIdempotencyStore {
    record Entry(String scopeHash, String keyHash, String fingerprintHash, String owner,
                 String state, long createdAt, Long completedAt, Integer status,
                 String responseCipher, long reservedBytes) {}
    record Claim(boolean admitted, Entry entry) {}
    Claim claim(String scopeHash, String keyHash, String fingerprintHash);
    Entry lookup(String scopeHash, String keyHash);
    void complete(String scopeHash, String keyHash, String owner, int status, String responseCipher);

    /**
     * Deletes an unknown claim owned by {@code owner} and returns its reserved capacity.
     * A different owner or a completed record is left unchanged and reported as unavailable.
     */
    void release(String scopeHash, String keyHash, String owner);
}
