-- Durable business-call admission. Unknown records and completed keys never expire or get reused.
CREATE TABLE ly_invocation_idempotency_budget (
    id integer PRIMARY KEY CHECK (id = 1),
    max_records integer NOT NULL CHECK (max_records BETWEEN 1 AND 1000000),
    max_stored_bytes bigint NOT NULL CHECK (max_stored_bytes >= 1024),
    max_response_bytes integer NOT NULL CHECK (max_response_bytes BETWEEN 1 AND 16777216),
    record_count integer NOT NULL DEFAULT 0 CHECK (record_count >= 0 AND record_count <= max_records),
    reserved_bytes bigint NOT NULL DEFAULT 0 CHECK (reserved_bytes >= 0 AND reserved_bytes <= max_stored_bytes)
);

CREATE TABLE ly_invocation_idempotency (
    scope_hash varchar(64) NOT NULL CHECK (scope_hash ~ '^[0-9a-f]{64}$'),
    key_hash varchar(64) NOT NULL CHECK (key_hash ~ '^[0-9a-f]{64}$'),
    fingerprint_hash varchar(64) NOT NULL CHECK (fingerprint_hash ~ '^[0-9a-f]{64}$'),
    owner uuid NOT NULL,
    budget_id integer NOT NULL DEFAULT 1 REFERENCES ly_invocation_idempotency_budget(id) CHECK (budget_id = 1),
    state varchar(16) NOT NULL CHECK (state IN ('unknown', 'completed')),
    created_at bigint NOT NULL CHECK (created_at > 0),
    completed_at bigint,
    response_status integer,
    response_cipher text,
    reserved_bytes bigint NOT NULL CHECK (reserved_bytes >= 1024),
    PRIMARY KEY (scope_hash, key_hash),
    CHECK ((state = 'unknown' AND completed_at IS NULL AND response_status IS NULL AND response_cipher IS NULL)
        OR (state = 'completed' AND completed_at IS NOT NULL AND response_status IS NOT NULL AND response_status BETWEEN 100 AND 599
            AND response_cipher IS NOT NULL AND length(response_cipher) <= 22369660))
);

COMMENT ON TABLE ly_invocation_idempotency_budget IS '业务调用幂等的容量账本：固定一行，串行化认领、完成和执行前释放。不保存请求、响应或调用方身份。';
COMMENT ON COLUMN ly_invocation_idempotency_budget.id IS '账本主键，取值恒为 1。';
COMMENT ON COLUMN ly_invocation_idempotency_budget.max_records IS '允许的幂等记录条数上限。存储首次初始化时写入；与当前进程配置不一致时拒绝服务，不重置已有记录。';
COMMENT ON COLUMN ly_invocation_idempotency_budget.max_stored_bytes IS '幂等记录占用字节上限。存储首次初始化时写入；与当前进程配置不一致时拒绝服务。';
COMMENT ON COLUMN ly_invocation_idempotency_budget.max_response_bytes IS '单条响应明文允许的最大字节数。存储首次初始化时写入；与当前进程配置不一致时拒绝服务。本列不是某次响应的长度。';
COMMENT ON COLUMN ly_invocation_idempotency_budget.record_count IS '当前 unknown 与 completed 记录条数。认领时加一，业务执行开始前释放 unknown 时减一；完成不改变条数。';
COMMENT ON COLUMN ly_invocation_idempotency_budget.reserved_bytes IS '当前全部记录占用或预留的字节数。unknown 计入预留字节，completed 改记为实际密文字节，执行前释放 unknown 时扣回该次预留。';

COMMENT ON TABLE ly_invocation_idempotency IS '业务调用幂等记录。只保存调用范围、幂等键和请求指纹的 SHA-256 摘要，以及响应体的 AES-GCM 密文。不保存业务请求、响应明文、调用方身份或原始幂等键。completed 不删除、不复用。业务执行开始前被拒绝的 unknown 仅可由本次认领者释放；执行开始后或释放失败时 unknown 保留。';
COMMENT ON COLUMN ly_invocation_idempotency.scope_hash IS '调用范围的 SHA-256 十六进制摘要，覆盖请求方法、规范化路径和凭证头。不是路径或凭证原文。';
COMMENT ON COLUMN ly_invocation_idempotency.key_hash IS 'Idempotency-Key 的 SHA-256 十六进制摘要。不保存原始幂等键。';
COMMENT ON COLUMN ly_invocation_idempotency.fingerprint_hash IS '请求指纹的 SHA-256 十六进制摘要，覆盖正文、查询串和参与指纹的请求头。不是请求原文。';
COMMENT ON COLUMN ly_invocation_idempotency.owner IS '本次认领的 UUID。只有该认领者可以把记录标为 completed，或在状态仍为 unknown 时释放它。';
COMMENT ON COLUMN ly_invocation_idempotency.budget_id IS '所属容量账本，恒为 1，关联 ly_invocation_idempotency_budget.id。';
COMMENT ON COLUMN ly_invocation_idempotency.state IS '记录状态：unknown 表示已认领但结果未定，completed 表示已保存确定响应。';
COMMENT ON COLUMN ly_invocation_idempotency.created_at IS '认领时间，Unix 纪元毫秒，必须大于 0。';
COMMENT ON COLUMN ly_invocation_idempotency.completed_at IS '完成时间，Unix 纪元毫秒。unknown 时为空，completed 时必填。';
COMMENT ON COLUMN ly_invocation_idempotency.response_status IS '已保存响应的 HTTP 状态码，范围 100 到 599。unknown 时为空。不是业务字段。';
COMMENT ON COLUMN ly_invocation_idempotency.response_cipher IS '响应体的 AES-GCM 密文。不保存响应明文或业务数据。unknown 时为空。';
COMMENT ON COLUMN ly_invocation_idempotency.reserved_bytes IS '该记录计入容量的字节数。unknown 时为固定预留（记录开销加响应密文预算），completed 时为记录开销加密文长度。';
