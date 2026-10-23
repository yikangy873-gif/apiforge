-- 第 3 批：拒绝计数与大报文统计（PostgreSQL 12 兼容）。
-- 404 / 405 / 协议不符 / 429 繁忙等拒绝不逐条记录，按“分钟 × 入口 × 原因 × 接口 × 实例”累计次数，每分钟写一次。

CREATE TABLE rejection_minute (
    minute          timestamptz NOT NULL,
    channel         text        NOT NULL,
    reason          text        NOT NULL,
    endpoint_id     text        NOT NULL DEFAULT '',
    server_instance text        NOT NULL,
    count           bigint      NOT NULL,
    PRIMARY KEY (minute, channel, reason, endpoint_id, server_instance)
) PARTITION BY RANGE (minute);

COMMENT ON TABLE rejection_minute IS '正式调用的拒绝计数（不逐条记录的 404/405/协议不符/429 繁忙/幂等冲突/日志丢弃），按分钟累计，按 minute 每天一个分区，保留天数同调用日志';
COMMENT ON COLUMN rejection_minute.minute IS '所在分钟（截到分钟的时间），分区键';
COMMENT ON COLUMN rejection_minute.channel IS '来源入口：local / public_https / public_http；与入口无关（如日志丢弃）时为空串';
COMMENT ON COLUMN rejection_minute.reason IS '拒绝原因，取对外错误码：NOT_FOUND、METHOD_NOT_ALLOWED、PROTOCOL_MISMATCH、PUBLISHED_BUSY、SOURCE_BUSY、CALL_LOG_BUSY、IDEMPOTENCY_*、LOG_DROPPED 等';
COMMENT ON COLUMN rejection_minute.endpoint_id IS '能确定接口时为接口 ID，否则为空串（例如路径不存在）';
COMMENT ON COLUMN rejection_minute.server_instance IS '处理实例（LINGYE_INSTANCE_ID，默认主机名），多实例各自累计';
COMMENT ON COLUMN rejection_minute.count IS '该分钟内的次数';

-- 大报文统计只看请求或响应超过 64 KB 的调用，部分索引让统计不扫整天的摘要。
CREATE INDEX invocation_large_payload ON invocation (called_at) WHERE response_bytes > 65536 OR request_bytes > 65536;
