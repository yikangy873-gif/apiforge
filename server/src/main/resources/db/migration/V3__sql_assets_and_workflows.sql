-- Immutable SQL revisions and materialized workflow dependency references.
CREATE TABLE IF NOT EXISTS ly_sql_asset_revision (
    asset_id text NOT NULL REFERENCES ly_sql_asset(id) ON DELETE CASCADE,
    revision_no bigint NOT NULL CHECK (revision_no > 0),
    sql_text text NOT NULL,
    params_json jsonb NOT NULL DEFAULT '[]',
    datasource_id text NOT NULL,
    runtime_json jsonb NOT NULL,
    PRIMARY KEY(asset_id, revision_no)
);
CREATE TABLE IF NOT EXISTS ly_endpoint_sql_ref (
    endpoint_id uuid NOT NULL REFERENCES ly_endpoint(id) ON DELETE CASCADE,
    revision_id uuid NOT NULL,
    asset_id text NOT NULL,
    asset_revision bigint NOT NULL,
    step_name text NOT NULL,
    PRIMARY KEY(endpoint_id, revision_id, step_name),
    FOREIGN KEY(asset_id,asset_revision) REFERENCES ly_sql_asset_revision(asset_id,revision_no)
);
ALTER TABLE ly_endpoint_revision ADD COLUMN IF NOT EXISTS mode text NOT NULL DEFAULT 'script';
ALTER TABLE ly_endpoint_revision ADD COLUMN IF NOT EXISTS workflow_schema_version integer NOT NULL DEFAULT 1;
ALTER TABLE ly_endpoint_revision ADD COLUMN IF NOT EXISTS workflow_json jsonb NOT NULL DEFAULT '{}';
ALTER TABLE ly_endpoint_revision ADD COLUMN IF NOT EXISTS response_encoding text NOT NULL DEFAULT 'legacy';
