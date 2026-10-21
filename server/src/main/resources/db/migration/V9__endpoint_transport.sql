-- 接口发布协议。已有草稿、历史快照和生效路由默认 https，不改写既有配置指纹。
ALTER TABLE ly_endpoint_revision
    ADD COLUMN IF NOT EXISTS transport varchar(8) NOT NULL DEFAULT 'https';

ALTER TABLE ly_endpoint_revision
    DROP CONSTRAINT IF EXISTS ck_ly_ep_transport;

ALTER TABLE ly_endpoint_revision
    ADD CONSTRAINT ck_ly_ep_transport
    CHECK (transport IN ('https', 'http', 'both'));

ALTER TABLE ly_endpoint_draft_state
    ADD COLUMN IF NOT EXISTS transport varchar(8) NOT NULL DEFAULT 'https';

ALTER TABLE ly_endpoint_draft_state
    DROP CONSTRAINT IF EXISTS ck_ly_ep_draft_transport;

ALTER TABLE ly_endpoint_draft_state
    ADD CONSTRAINT ck_ly_ep_draft_transport
    CHECK (transport IN ('https', 'http', 'both'));

COMMENT ON COLUMN ly_endpoint_revision.transport IS '发布协议：https 只接受对外 HTTPS，http 只接受对外 HTTP，both 两者都可调用。本机端口不受此限制。已有快照默认 https。';
COMMENT ON COLUMN ly_endpoint_draft_state.transport IS '草稿发布协议：https、http 或 both。修改只影响草稿，重新发布或版本回退发布后才对线上生效。默认 https。';
