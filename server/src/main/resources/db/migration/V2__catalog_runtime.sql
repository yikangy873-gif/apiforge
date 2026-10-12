-- Per-entity lossless contract extensions. Relational keys, revisions and routes remain authoritative.
ALTER TABLE ly_app ADD COLUMN runtime_json jsonb;
ALTER TABLE ly_datasource ADD COLUMN runtime_json jsonb;
ALTER TABLE ly_datasource_revision ADD COLUMN runtime_json jsonb;
ALTER TABLE ly_endpoint ADD COLUMN runtime_json jsonb;
ALTER TABLE ly_endpoint_revision ADD COLUMN runtime_json jsonb;
CREATE TABLE ly_catalog_extension (name text PRIMARY KEY, value jsonb NOT NULL);
CREATE TABLE ly_sql_asset (id text PRIMARY KEY, runtime_json jsonb NOT NULL);
