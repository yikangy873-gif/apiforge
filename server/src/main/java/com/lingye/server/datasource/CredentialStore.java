package com.lingye.server.datasource;

/**
 * 凭证存储封装：沿用 SecretBox + master.key（或 LINGYE_MASTER_KEY）。
 * 元库 ly_credential.secret_ref 只存引用，历史修订不复制明文。
 */
public final class CredentialStore {
    public static final String FILE_REF_PREFIX = "file:master.key#";
    public static final String ENV_REF = "env:LINGYE_MASTER_KEY";

    private final SecretBox box;

    public CredentialStore(SecretBox box) {
        this.box = box;
    }

    public SecretBox box() {
        return box;
    }

    /** 加密明文，返回可入库的密文（仍不进修订快照的业务字段）。 */
    public String seal(String plain) {
        return box.encrypt(plain);
    }

    /** 解密密文。 */
    public String open(String cipher) {
        return box.decrypt(cipher);
    }

    /**
     * 生成 secret_ref：指向主密钥材料，不把明文写入元库。
     * 实际密文可另存于数据目录受控文件或仅驻内存；阶段2 先用 cipher token 引用约定。
     */
    public String secretRefForCipherName(String logicalName) {
        if (logicalName == null || logicalName.isBlank()) {
            throw new IllegalArgumentException("credential name required");
        }
        return FILE_REF_PREFIX + logicalName.trim();
    }

    /** 历史版本只保留 credential_id / secret_ref，禁止把 seal 结果拷进 revision 快照字段。 */
    public static void assertNoPlainInSnapshot(String snapshotJson) {
        if (snapshotJson == null) return;
        String lower = snapshotJson.toLowerCase();
        if (lower.contains("\"password\"") && lower.contains(":")) {
            // 粗检：快照里不应出现 password 明文键（密文应走 credential_id）
            if (lower.contains("\"password\":\"") || lower.contains("\"password\": \"")) {
                throw new IllegalArgumentException("修订/发布快照不得包含 password 明文");
            }
        }
    }
}
