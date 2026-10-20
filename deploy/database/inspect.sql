\set ON_ERROR_STOP on
-- 迁移后的只读检查，不读取业务配置正文、密码密文或模型信息。
BEGIN READ ONLY;
SELECT current_database() AS database_name, current_user AS database_user;
SELECT installed_rank, version, description, checksum, success
FROM public.flyway_schema_history
ORDER BY installed_rank;

SELECT count(DISTINCT c.oid) AS project_tables,
       count(DISTINCT c.oid) FILTER (WHERE nullif(obj_description(c.oid, 'pg_class'), '') IS NOT NULL) AS commented_tables,
       count(*) AS project_columns,
       count(*) FILTER (WHERE nullif(col_description(c.oid, a.attnum), '') IS NOT NULL) AS commented_columns
FROM pg_class c
JOIN pg_namespace n ON n.oid = c.relnamespace
JOIN pg_attribute a ON a.attrelid = c.oid AND a.attnum > 0 AND NOT a.attisdropped
WHERE n.nspname = 'public' AND c.relkind = 'r'
  AND (starts_with(c.relname, 'ly_') OR c.relname = 'agent_documents');

SELECT c.relname AS table_name, a.attname AS column_name
FROM pg_class c
JOIN pg_namespace n ON n.oid = c.relnamespace
JOIN pg_attribute a ON a.attrelid = c.oid AND a.attnum > 0 AND NOT a.attisdropped
WHERE n.nspname = 'public' AND c.relkind = 'r'
  AND (starts_with(c.relname, 'ly_') OR c.relname = 'agent_documents')
  AND (nullif(obj_description(c.oid, 'pg_class'), '') IS NULL
       OR nullif(col_description(c.oid, a.attnum), '') IS NULL)
ORDER BY c.relname, a.attnum;
COMMIT;
