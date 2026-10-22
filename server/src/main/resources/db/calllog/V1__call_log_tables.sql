-- 调用日志：与元库同库、独立模式 call_log，由独立的 Flyway 实例迁移（迁移历史表也在本模式内）。
-- 两张表都按 called_at 每天一个分区（北京时间），分区由后端按天创建与删除，这里只建父表与分区索引。
-- 兼容 PostgreSQL 12：不使用 lz4 列压缩、DETACH CONCURRENTLY 等 14 起的特性。

CREATE TABLE invocation (
    id                   text        NOT NULL,
    called_at            timestamptz NOT NULL,
    request_id           text,
    error_id             text,
    trace_id             text,
    app_id               text,
    app_code             text,
    app_name             text,
    endpoint_id          text,
    endpoint_name        text,
    method               text,
    path                 text,
    revision_id          text,
    revision_number      bigint,
    mode                 text,
    datasource_id        text,
    channel              text,
    client_ip            text,
    peer_address         text,
    user_agent           text,
    caller_id            text,
    request_bytes        integer,
    response_bytes       integer,
    replayed             boolean     NOT NULL DEFAULT false,
    idempotency_key_hash text,
    outcome              text        NOT NULL,
    http_status          smallint,
    result_code          text,
    error_code           text,
    error_message        text,
    duration_ms          integer,
    returned_rows        integer,
    affected_rows        bigint,
    transaction_status   text,
    external_calls       integer,
    server_instance      text,
    PRIMARY KEY (called_at, id)
) PARTITION BY RANGE (called_at);

CREATE INDEX invocation_endpoint_at ON invocation (endpoint_id, called_at DESC);
CREATE INDEX invocation_app_at ON invocation (app_id, called_at DESC);
CREATE INDEX invocation_status_at ON invocation (http_status, called_at DESC);
CREATE INDEX invocation_request_id ON invocation (request_id);
CREATE INDEX invocation_error_id ON invocation (error_id) WHERE error_id IS NOT NULL;

COMMENT ON TABLE invocation IS '正式调用日志摘要（列表查询只读本表），按 called_at 每天一个分区，保留天数由 LINGYE_CALL_LOG_RETENTION_DAYS 控制';
COMMENT ON COLUMN invocation.id IS '日志编号（UUID）';
COMMENT ON COLUMN invocation.called_at IS '调用开始时间，分区键';
COMMENT ON COLUMN invocation.request_id IS '请求编号，与响应头 X-Request-Id 相同';
COMMENT ON COLUMN invocation.error_id IS '错误编号，失败时返回给调用方，用于定位服务端日志';
COMMENT ON COLUMN invocation.trace_id IS '链路追踪编号，取自请求头 traceparent，调用方未传时为空';
COMMENT ON COLUMN invocation.app_id IS '应用 ID';
COMMENT ON COLUMN invocation.app_code IS '应用编码（调用时的值）';
COMMENT ON COLUMN invocation.app_name IS '应用名称（调用时的值，应用改名后仍可读）';
COMMENT ON COLUMN invocation.endpoint_id IS '接口 ID';
COMMENT ON COLUMN invocation.endpoint_name IS '接口名称（调用时的值）';
COMMENT ON COLUMN invocation.method IS '请求方法';
COMMENT ON COLUMN invocation.path IS '实际匹配的完整请求路径';
COMMENT ON COLUMN invocation.revision_id IS '执行的发布修订 ID';
COMMENT ON COLUMN invocation.revision_number IS '执行的可读发布版本号';
COMMENT ON COLUMN invocation.mode IS '执行方式：sql（SQL + Groovy）、groovy（仅 Groovy）、workflow（流程）';
COMMENT ON COLUMN invocation.datasource_id IS '使用的数据源 ID，仅 Groovy 时为空';
COMMENT ON COLUMN invocation.channel IS '来源入口：local（本机端口）、public_https（对外 HTTPS）、public_http（对外 HTTP）';
COMMENT ON COLUMN invocation.client_ip IS '真实客户端 IP：直连地址在 LINGYE_TRUSTED_PROXIES 内时取自 X-Forwarded-For，否则为直连地址';
COMMENT ON COLUMN invocation.peer_address IS '直连地址（经 Nginx 转发时为 Nginx 地址）';
COMMENT ON COLUMN invocation.user_agent IS '请求头 User-Agent，最多 256 字符';
COMMENT ON COLUMN invocation.caller_id IS '调用方身份，接入调用凭证后填写，当前为空';
COMMENT ON COLUMN invocation.request_bytes IS '请求体字节数（GET 为查询串字节数）';
COMMENT ON COLUMN invocation.response_bytes IS '记录的响应正文字节数（脱敏后 JSON）';
COMMENT ON COLUMN invocation.replayed IS '是否为幂等重放（同一幂等键直接返回首次结果）';
COMMENT ON COLUMN invocation.idempotency_key_hash IS '幂等键的哈希，不保存原文，当前未填写';
COMMENT ON COLUMN invocation.outcome IS '调用结果：success、failed、unknown';
COMMENT ON COLUMN invocation.http_status IS '返回给调用方的 HTTP 状态码';
COMMENT ON COLUMN invocation.result_code IS '响应中的业务码（接口配置的成功 / 失败码）';
COMMENT ON COLUMN invocation.error_code IS '平台错误码（见对外调用错误规范），成功时为空';
COMMENT ON COLUMN invocation.error_message IS '失败原因（面向调用方的说明）';
COMMENT ON COLUMN invocation.duration_ms IS '总耗时（毫秒）';
COMMENT ON COLUMN invocation.returned_rows IS 'SQL 返回行数';
COMMENT ON COLUMN invocation.affected_rows IS '写入影响行数';
COMMENT ON COLUMN invocation.transaction_status IS '业务事务状态：committed、rolled_back、unknown，未使用数据库时为空';
COMMENT ON COLUMN invocation.external_calls IS 'Groovy 外部 HTTP 调用次数';
COMMENT ON COLUMN invocation.server_instance IS '处理本次调用的实例，默认主机名';

CREATE TABLE payload (
    id             text        NOT NULL,
    called_at      timestamptz NOT NULL,
    request_params text,
    response_body  text,
    PRIMARY KEY (called_at, id)
) PARTITION BY RANGE (called_at);

COMMENT ON TABLE payload IS '正式调用日志报文（脱敏后的请求参数与响应正文），与 invocation 同编号同分区，查看详情或报文检索时才读';
COMMENT ON COLUMN payload.id IS '日志编号，对应 invocation.id';
COMMENT ON COLUMN payload.called_at IS '调用开始时间，分区键，对应 invocation.called_at';
COMMENT ON COLUMN payload.request_params IS '脱敏后的请求参数 JSON';
COMMENT ON COLUMN payload.response_body IS '脱敏后的响应正文 JSON；JSON null 记为文本 null，未采集（旧记录）为 SQL NULL';
