-- 幂等记录保留期（2026-10-24）：completed 记录从完成时刻起保留 LINGYE_IDEMPOTENCY_RETENTION_HOURS（默认 24）小时，
-- 之后由后台每 5 分钟小批量删除并归还容量；删除后同一幂等键按新请求执行。unknown 记录不自动删除。
-- 两个部分索引分别服务于“找已过期的 completed”和“统计 unknown”，不改已有数据。
CREATE INDEX ly_invocation_idempotency_completed_at_idx ON ly_invocation_idempotency (completed_at) WHERE state = 'completed';
CREATE INDEX ly_invocation_idempotency_unknown_created_at_idx ON ly_invocation_idempotency (created_at) WHERE state = 'unknown';

COMMENT ON INDEX ly_invocation_idempotency_completed_at_idx IS '按完成时间查找已过保留期的 completed 记录，供后台清理按时间顺序小批量删除。只含 completed 记录。';
COMMENT ON INDEX ly_invocation_idempotency_unknown_created_at_idx IS '统计结果未知（unknown）的记录条数与最早认领时间，供容量状态接口提示人工核对。只含 unknown 记录。';

COMMENT ON TABLE ly_invocation_idempotency IS '业务调用幂等记录。只保存调用范围、幂等键和请求指纹的 SHA-256 摘要，以及响应体的 AES-GCM 密文。不保存业务请求、响应明文、调用方身份或原始幂等键。completed 从完成时刻起至少保留 LINGYE_IDEMPOTENCY_RETENTION_HOURS（默认 24）小时，过期后由后台删除，此后同键按新请求执行。unknown 不自动删除：业务执行开始前被拒绝的 unknown 仅可由本次认领者释放；执行开始后或释放失败时 unknown 保留，需人工核对。';
COMMENT ON COLUMN ly_invocation_idempotency.completed_at IS '完成时间，Unix 纪元毫秒。unknown 时为空，completed 时必填。超过保留期（LINGYE_IDEMPOTENCY_RETENTION_HOURS，默认 24 小时）后该记录可被后台清理删除。';
COMMENT ON COLUMN ly_invocation_idempotency_budget.record_count IS '当前 unknown 与 completed 记录条数。认领时加一；业务执行开始前释放 unknown、或后台清理过期 completed 时减去删除条数；完成不改变条数。';
COMMENT ON COLUMN ly_invocation_idempotency_budget.reserved_bytes IS '当前全部记录占用或预留的字节数。unknown 计入预留字节，completed 改记为实际密文字节；执行前释放 unknown 时扣回该次预留，后台清理过期 completed 时扣回其字节数。';
