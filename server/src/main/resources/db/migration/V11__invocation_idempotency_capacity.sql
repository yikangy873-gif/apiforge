-- 幂等容量在线迁移与 unknown 人工处置（2026-10-26）：只更新注释，不改表结构和数据。
-- 容量账本的三个上限此前要求与每个进程的配置完全一致，不一致时拒绝服务；现在存储中的值对所有实例生效，
-- 通过 POST /api/admin/infra/idempotency/capacity 在线修改，进程配置只用于新建存储。
-- 结果未知（unknown）的记录可在人工核对后通过 POST /api/admin/invocations/resolve 删除（业务未执行）或改为 completed（业务已执行）。
COMMENT ON TABLE ly_invocation_idempotency_budget IS '业务调用幂等的容量账本：固定一行，串行化认领、完成、执行前释放、过期清理、人工处置与容量修改。三个上限对所有共享该存储的实例生效。不保存请求、响应或调用方身份。';
COMMENT ON COLUMN ly_invocation_idempotency_budget.max_records IS '允许的幂等记录条数上限。存储首次初始化时取进程配置；之后只能经管理接口在线修改（不得小于现有条数），各实例按本列准入，进程配置不同只告警。';
COMMENT ON COLUMN ly_invocation_idempotency_budget.max_stored_bytes IS '幂等记录占用字节上限。存储首次初始化时取进程配置；之后只能经管理接口在线修改（不得小于现有占用，且至少容得下一次认领预留），各实例按本列准入。';
COMMENT ON COLUMN ly_invocation_idempotency_budget.max_response_bytes IS '单条响应明文允许的最大字节数，决定每次认领的预留字节。存储首次初始化时取进程配置；之后只能经管理接口调大。进程自身的单响应上限大于本列时，该进程的带键调用在执行前被拒绝。本列不是某次响应的长度。';
COMMENT ON COLUMN ly_invocation_idempotency_budget.record_count IS '当前 unknown 与 completed 记录条数。认领时加一；执行前释放 unknown、人工处置为未执行、或后台清理过期 completed 时减去删除条数；完成或人工处置为已执行不改变条数。';
COMMENT ON COLUMN ly_invocation_idempotency_budget.reserved_bytes IS '当前全部记录占用或预留的字节数。unknown 计入认领时的预留字节，completed 改记为实际密文字节；释放、人工处置或后台清理时按记录扣回。';

COMMENT ON TABLE ly_invocation_idempotency IS '业务调用幂等记录。只保存调用范围、幂等键和请求指纹的 SHA-256 摘要，以及响应体的 AES-GCM 密文。不保存业务请求、响应明文、调用方身份或原始幂等键。completed 从完成时刻起至少保留 LINGYE_IDEMPOTENCY_RETENTION_HOURS（默认 24）小时，过期后由后台删除，此后同键按新请求执行。unknown 不自动删除：业务执行开始前被拒绝的由本次认领者释放；其余需人工核对业务结果后经管理接口处置，未执行则删除（同键可重新执行），已执行则改为 completed 并保存固定的 409 响应。';
COMMENT ON COLUMN ly_invocation_idempotency.owner IS '本次认领的 UUID。只有该认领者可以把记录标为 completed，或在业务执行开始前释放它；人工处置不要求 owner，改按认领时间 created_at 核对。';
COMMENT ON COLUMN ly_invocation_idempotency.reserved_bytes IS '该记录计入容量的字节数。unknown 时为认领当时的固定预留（记录开销加响应密文预算；单响应上限调大后，旧记录保留原预留），completed 时为记录开销加密文长度。';
