-- V1 lingye_meta schema (from docs/改造/02-表结构.sql)
-- Managed by Flyway. Do not put secrets here.

-- 灵页元数据库 DDL 初稿（PostgreSQL 16；语法兼顾 12+，PG12 是否保留见待决事项）
-- 字符集/校对：库级 UTF8。不含业务样例表。凭证明文不入库。
-- 命名：snake_case；时间 timestamptz；乐观锁列 row_version。


CREATE TABLE IF NOT EXISTS ly_app (
    id              uuid PRIMARY KEY,
    name            varchar(80)  NOT NULL,
    code            varchar(64)  NOT NULL,  -- 调用标识
    description     text,
    row_version     bigint       NOT NULL DEFAULT 1,
    created_at      timestamptz  NOT NULL DEFAULT now(),
    updated_at      timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT uq_ly_app_code UNIQUE (code),
    CONSTRAINT ck_ly_app_code CHECK (code ~ '^[A-Za-z0-9_-]{1,64}$')
);

-- 管理权限（本轮是否启用见待决事项；表可先建后空置）
CREATE TABLE IF NOT EXISTS ly_principal (
    id              uuid PRIMARY KEY,
    subject         varchar(128) NOT NULL,
    kind            varchar(32)  NOT NULL, -- user|service
    created_at      timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT uq_ly_principal_subject UNIQUE (subject)
);

CREATE TABLE IF NOT EXISTS ly_app_acl (
    app_id          uuid NOT NULL REFERENCES ly_app(id) ON DELETE CASCADE,
    principal_id    uuid NOT NULL REFERENCES ly_principal(id) ON DELETE CASCADE,
    role            varchar(32) NOT NULL, -- viewer|editor|publisher|admin
    PRIMARY KEY (app_id, principal_id, role)
);

CREATE TABLE IF NOT EXISTS ly_credential (
    id              uuid PRIMARY KEY,
    kind            varchar(32)  NOT NULL, -- db_password|invoke_token
    name            varchar(80)  NOT NULL,
    secret_ref      varchar(256) NOT NULL, -- 指向密钥库/文件引用，非明文
    created_at      timestamptz  NOT NULL DEFAULT now(),
    rotated_at      timestamptz,
    CONSTRAINT uq_ly_credential_name UNIQUE (name)
);

CREATE TABLE IF NOT EXISTS ly_datasource (
    id              uuid PRIMARY KEY,
    name            varchar(80)  NOT NULL,
    db_type         varchar(32)  NOT NULL DEFAULT 'postgresql',
    row_version     bigint       NOT NULL DEFAULT 1,
    created_at      timestamptz  NOT NULL DEFAULT now(),
    updated_at      timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT uq_ly_datasource_name UNIQUE (name)
);

CREATE TABLE IF NOT EXISTS ly_datasource_revision (
    id              uuid PRIMARY KEY,
    datasource_id   uuid NOT NULL REFERENCES ly_datasource(id) ON DELETE CASCADE,
    revision_no     bigint NOT NULL,
    host            varchar(255) NOT NULL,
    port            int NOT NULL CHECK (port > 0 AND port < 65536),
    database_name   varchar(128) NOT NULL,
    schema_name     varchar(128) NOT NULL DEFAULT 'public',
    username        varchar(128) NOT NULL,
    options         text,
    credential_id   uuid NOT NULL REFERENCES ly_credential(id),
    status          varchar(32) NOT NULL DEFAULT 'untested', -- untested|connected|stale|failed
    tested_at       timestamptz,
    server_version  varchar(64),
    created_at      timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uq_ly_ds_rev UNIQUE (datasource_id, revision_no)
);

CREATE INDEX IF NOT EXISTS ix_ly_ds_rev_ds ON ly_datasource_revision(datasource_id);

-- 当前生效的数据源配置版本
CREATE TABLE IF NOT EXISTS ly_datasource_active (
    datasource_id   uuid PRIMARY KEY REFERENCES ly_datasource(id) ON DELETE CASCADE,
    revision_id     uuid NOT NULL REFERENCES ly_datasource_revision(id),
    updated_at      timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS ly_endpoint (
    id              uuid PRIMARY KEY,
    app_id          uuid NOT NULL REFERENCES ly_app(id) ON DELETE CASCADE,
    name            varchar(80) NOT NULL,
    description     text,
    row_version     bigint NOT NULL DEFAULT 1,
    created_at      timestamptz NOT NULL DEFAULT now(),
    updated_at      timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uq_ly_endpoint_app_name UNIQUE (app_id, name)
);

CREATE INDEX IF NOT EXISTS ix_ly_endpoint_app ON ly_endpoint(app_id);

-- 不可变修订（保存即插入新行或按 revision_no 追加；禁止 update SQL 正文）
CREATE TABLE IF NOT EXISTS ly_endpoint_revision (
    id                  uuid PRIMARY KEY,
    endpoint_id         uuid NOT NULL REFERENCES ly_endpoint(id) ON DELETE CASCADE,
    revision_no         bigint NOT NULL,
    method              varchar(16) NOT NULL,
    path                varchar(256) NOT NULL,
    content_type        varchar(128) NOT NULL DEFAULT 'application/json',
    sql_text            text NOT NULL,
    params_json         jsonb NOT NULL DEFAULT '[]',
    output_mapping_json jsonb NOT NULL DEFAULT '{}',
    response_shape      varchar(32) NOT NULL DEFAULT 'rows',
    response_template   text,
    success_code        varchar(32) NOT NULL DEFAULT '0000',
    success_message     varchar(256) NOT NULL DEFAULT '成功',
    failure_code        varchar(32) NOT NULL DEFAULT '9999',
    failure_message     varchar(256) NOT NULL DEFAULT '失败',
    datasource_id       uuid REFERENCES ly_datasource(id),
    datasource_rev_id   uuid REFERENCES ly_datasource_revision(id),
    timeout_sec         int NOT NULL CHECK (timeout_sec BETWEEN 1 AND 3600),
    max_return_rows     int NOT NULL CHECK (max_return_rows BETWEEN 1 AND 100000),
    max_affected_rows   int NOT NULL CHECK (max_affected_rows BETWEEN 1 AND 100000),
    config_fingerprint  varchar(128) NOT NULL,
    created_by          uuid REFERENCES ly_principal(id),
    created_at          timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uq_ly_ep_rev UNIQUE (endpoint_id, revision_no),
    CONSTRAINT ck_ly_ep_method CHECK (method IN ('GET','POST','PUT','PATCH','DELETE')),
    CONSTRAINT ck_ly_ep_path CHECK (path ~ '^/')
);

CREATE INDEX IF NOT EXISTS ix_ly_ep_rev_ep ON ly_endpoint_revision(endpoint_id);

-- 当前草稿指针（可空=无未发布编辑）
CREATE TABLE IF NOT EXISTS ly_endpoint_draft (
    endpoint_id     uuid PRIMARY KEY REFERENCES ly_endpoint(id) ON DELETE CASCADE,
    revision_id     uuid NOT NULL REFERENCES ly_endpoint_revision(id),
    row_version     bigint NOT NULL DEFAULT 1,
    updated_at      timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS ly_test_run (
    id                  uuid PRIMARY KEY,
    revision_id         uuid NOT NULL REFERENCES ly_endpoint_revision(id) ON DELETE CASCADE,
    case_payload_json   jsonb NOT NULL DEFAULT '{}',
    outcome             varchar(32) NOT NULL, -- passed|failed|unknown
    transaction_status  varchar(32) NOT NULL, -- committed|rolled_back|unknown|not_started
    committed           boolean NOT NULL DEFAULT false,
    rolled_back         boolean NOT NULL DEFAULT false,
    limit_exceeded      varchar(32),
    message             text,
    statements_json     jsonb NOT NULL DEFAULT '[]',
    output_fields_json  jsonb NOT NULL DEFAULT '[]',
    request_id          varchar(64),
    tested_at           timestamptz NOT NULL DEFAULT now(),
    created_by          uuid REFERENCES ly_principal(id)
);

CREATE INDEX IF NOT EXISTS ix_ly_test_run_rev ON ly_test_run(revision_id, tested_at DESC);

CREATE TABLE IF NOT EXISTS ly_release (
    id              uuid PRIMARY KEY,
    endpoint_id     uuid NOT NULL REFERENCES ly_endpoint(id) ON DELETE CASCADE,
    revision_id     uuid NOT NULL REFERENCES ly_endpoint_revision(id),
    test_run_id     uuid NOT NULL REFERENCES ly_test_run(id),
    action          varchar(32) NOT NULL, -- publish|rollback|offline
    result          varchar(32) NOT NULL, -- success|rejected|failed
    block_reasons   jsonb NOT NULL DEFAULT '[]',
    operator_id     uuid REFERENCES ly_principal(id),
    created_at      timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS ix_ly_release_ep ON ly_release(endpoint_id, created_at DESC);

-- 生效路由：应用调用标识 + 方法 + 规范化路径 → 唯一
CREATE TABLE IF NOT EXISTS ly_active_route (
    id              uuid PRIMARY KEY,
    app_id          uuid NOT NULL REFERENCES ly_app(id) ON DELETE CASCADE,
    app_code        varchar(64) NOT NULL,
    method          varchar(16) NOT NULL,
    path_normalized varchar(256) NOT NULL,
    endpoint_id     uuid NOT NULL REFERENCES ly_endpoint(id),
    release_id      uuid NOT NULL REFERENCES ly_release(id),
    revision_id     uuid NOT NULL REFERENCES ly_endpoint_revision(id),
    snapshot_json   jsonb NOT NULL, -- 发布时完整调用快照（含出参/响应模板/限制/数据源修订）
    updated_at      timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uq_ly_active_route UNIQUE (app_code, method, path_normalized)
);

CREATE INDEX IF NOT EXISTS ix_ly_active_route_ep ON ly_active_route(endpoint_id);

-- 调用与审计（追加型；可分区/归档，初稿单表）
CREATE TABLE IF NOT EXISTS ly_invoke_log (
    id              uuid PRIMARY KEY,
    request_id      varchar(64) NOT NULL,
    app_id          uuid,
    endpoint_id     uuid,
    revision_id     uuid,
    release_id      uuid,
    method          varchar(16),
    path            varchar(256),
    client_address  varchar(128),
    outcome         varchar(32) NOT NULL,
    http_status     int,
    result_code     varchar(32),
    duration_ms     int,
    row_count       int,
    transaction_status varchar(32),
    error_message   text,
    request_params_redacted jsonb,
    created_at      timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS ix_ly_invoke_req ON ly_invoke_log(request_id);
CREATE INDEX IF NOT EXISTS ix_ly_invoke_ep_time ON ly_invoke_log(endpoint_id, created_at DESC);

CREATE TABLE IF NOT EXISTS ly_audit_log (
    id              bigserial PRIMARY KEY,
    request_id      varchar(64),
    actor_id        uuid,
    action          varchar(64) NOT NULL,
    target_type     varchar(64),
    target_id       varchar(64),
    detail_json     jsonb NOT NULL DEFAULT '{}',
    created_at      timestamptz NOT NULL DEFAULT now()
);
