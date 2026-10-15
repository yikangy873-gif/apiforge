-- One mutable draft per endpoint. ly_endpoint_revision stays immutable and is written only for retained snapshots.
-- Existing revision rows, releases, routes and draft pointers are kept and not renumbered.

CREATE TABLE IF NOT EXISTS ly_endpoint_draft_state (
    endpoint_id             uuid PRIMARY KEY REFERENCES ly_endpoint(id) ON DELETE CASCADE,
    revision_id             uuid NOT NULL,
    revision_no             bigint NOT NULL,
    method                  varchar(16) NOT NULL,
    path                    varchar(256) NOT NULL,
    content_type            varchar(128) NOT NULL DEFAULT 'application/json',
    sql_text                text NOT NULL,
    params_json             jsonb NOT NULL DEFAULT '[]',
    output_mapping_json     jsonb NOT NULL DEFAULT '{}',
    response_shape          varchar(32) NOT NULL DEFAULT 'rows',
    response_template       text,
    success_code            varchar(32) NOT NULL DEFAULT '0000',
    success_message         varchar(256) NOT NULL DEFAULT '成功',
    failure_code            varchar(32) NOT NULL DEFAULT '9999',
    failure_message         varchar(256) NOT NULL DEFAULT '失败',
    datasource_id           uuid REFERENCES ly_datasource(id),
    datasource_rev_id       uuid REFERENCES ly_datasource_revision(id),
    timeout_sec             int NOT NULL CHECK (timeout_sec BETWEEN 1 AND 3600),
    max_return_rows         int NOT NULL CHECK (max_return_rows BETWEEN 1 AND 100000),
    max_affected_rows       int NOT NULL CHECK (max_affected_rows BETWEEN 1 AND 100000),
    config_fingerprint      varchar(128) NOT NULL,
    runtime_json            jsonb NOT NULL DEFAULT '{}',
    mode                    text NOT NULL DEFAULT 'script',
    workflow_schema_version integer NOT NULL DEFAULT 1,
    workflow_json           jsonb NOT NULL DEFAULT '{}',
    response_encoding       text NOT NULL DEFAULT 'legacy',
    path_mode               varchar(16) NOT NULL DEFAULT 'prefixed',
    success_http_status     integer NOT NULL DEFAULT 200,
    updated_at              timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT ck_ly_ep_draft_method CHECK (method IN ('GET','POST','PUT','PATCH','DELETE')),
    CONSTRAINT ck_ly_ep_draft_path CHECK (path ~ '^/'),
    CONSTRAINT ck_ly_ep_draft_success_http_status CHECK (success_http_status BETWEEN 200 AND 299 AND success_http_status NOT IN (204, 205))
);

INSERT INTO ly_endpoint_draft_state (
    endpoint_id, revision_id, revision_no, method, path, content_type, sql_text, params_json,
    output_mapping_json, response_shape, response_template, success_code, success_message,
    failure_code, failure_message, datasource_id, datasource_rev_id, timeout_sec, max_return_rows,
    max_affected_rows, config_fingerprint, runtime_json, mode, workflow_schema_version, workflow_json,
    response_encoding, path_mode, success_http_status)
SELECT
    r.endpoint_id, r.id, r.revision_no, r.method, r.path, r.content_type, r.sql_text, r.params_json,
    r.output_mapping_json, r.response_shape, r.response_template, r.success_code, r.success_message,
    r.failure_code, r.failure_message, r.datasource_id, r.datasource_rev_id, r.timeout_sec, r.max_return_rows,
    r.max_affected_rows, r.config_fingerprint, COALESCE(r.runtime_json, '{}'::jsonb), r.mode, r.workflow_schema_version,
    r.workflow_json, r.response_encoding, r.path_mode, r.success_http_status
FROM ly_endpoint_draft d
JOIN ly_endpoint_revision r ON r.id = d.revision_id
ON CONFLICT (endpoint_id) DO NOTHING;

-- New drafts are not revision rows, so the pointer can no longer require that foreign key.
DO $$
DECLARE constraint_name text;
BEGIN
    FOR constraint_name IN
        SELECT c.conname
        FROM pg_constraint c
        JOIN pg_class t ON t.oid = c.conrelid
        JOIN pg_namespace n ON n.oid = t.relnamespace
        WHERE n.nspname = 'public' AND t.relname = 'ly_endpoint_draft' AND c.contype = 'f'
          AND pg_get_constraintdef(c.oid) LIKE '%ly_endpoint_revision%'
    LOOP
        EXECUTE format('ALTER TABLE ly_endpoint_draft DROP CONSTRAINT %I', constraint_name);
    END LOOP;
END $$;

-- Draft test audits keep a logical revision id without inserting a configuration snapshot.
ALTER TABLE ly_test_run ADD COLUMN IF NOT EXISTS logical_revision_id uuid;
ALTER TABLE ly_test_run ADD COLUMN IF NOT EXISTS endpoint_id uuid;

UPDATE ly_test_run
   SET logical_revision_id = revision_id
 WHERE logical_revision_id IS NULL AND revision_id IS NOT NULL;

UPDATE ly_test_run t
   SET endpoint_id = r.endpoint_id
  FROM ly_endpoint_revision r
 WHERE t.revision_id = r.id AND t.endpoint_id IS NULL;

DO $$
DECLARE constraint_name text;
BEGIN
    FOR constraint_name IN
        SELECT c.conname
        FROM pg_constraint c
        JOIN pg_class t ON t.oid = c.conrelid
        JOIN pg_namespace n ON n.oid = t.relnamespace
        WHERE n.nspname = 'public' AND t.relname = 'ly_test_run' AND c.contype = 'f'
          AND pg_get_constraintdef(c.oid) LIKE '%ly_endpoint_revision%'
    LOOP
        EXECUTE format('ALTER TABLE ly_test_run DROP CONSTRAINT %I', constraint_name);
    END LOOP;
END $$;

ALTER TABLE ly_test_run ALTER COLUMN revision_id DROP NOT NULL;

ALTER TABLE ly_test_run
    ADD CONSTRAINT ly_test_run_revision_id_fkey
    FOREIGN KEY (revision_id) REFERENCES ly_endpoint_revision(id) ON DELETE CASCADE;

ALTER TABLE ly_test_run DROP CONSTRAINT IF EXISTS ly_test_run_endpoint_id_fkey;
ALTER TABLE ly_test_run
    ADD CONSTRAINT ly_test_run_endpoint_id_fkey
    FOREIGN KEY (endpoint_id) REFERENCES ly_endpoint(id) ON DELETE CASCADE;
