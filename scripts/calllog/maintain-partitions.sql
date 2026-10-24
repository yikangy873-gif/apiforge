-- 调用日志分区维护（PostgreSQL 12 兼容，无需扩展）。
-- 用途：生产不允许应用账号执行 DDL 时，由 DBA 每天定时执行（建议凌晨低峰，例如 03:00）。
-- 行为与后端自动维护一致：建好昨天到未来 future_days 天的分区；删除超过保留期的分区。
-- 用法：
--   psql "<连接串>" -v schema=call_log -v retention_days=60 -v payload_retention_days=60 -v future_days=7 -f maintain-partitions.sql
-- 拿不到表锁时等待 lock_timeout 后报错退出，不会长时间阻塞写入；下次执行会继续。

\set ON_ERROR_STOP on
\if :{?schema} \else \set schema call_log \endif
\if :{?retention_days} \else \set retention_days 60 \endif
\if :{?payload_retention_days} \else \set payload_retention_days :retention_days \endif
\if :{?future_days} \else \set future_days 7 \endif

SET lock_timeout = '2s';
SET TIME ZONE 'Asia/Shanghai';
\o /dev/null
SELECT set_config('lingye.schema', :'schema', false),
       set_config('lingye.retention_days', :'retention_days', false),
       set_config('lingye.payload_retention_days', :'payload_retention_days', false),
       set_config('lingye.future_days', :'future_days', false);
\o
-- 已存在的分区会提示 "already exists, skipping"，建分区时不输出 NOTICE。
SET client_min_messages = warning;

DO $$
DECLARE
    target_schema text := current_setting('lingye.schema');
    future integer := current_setting('lingye.future_days')::integer;
    today date := current_date;
    day date;
    t text;
BEGIN
    IF NOT pg_try_advisory_lock(7811896419348204615) THEN  -- 与后端维护共用同一把锁（"lingyeLG"）
        RAISE NOTICE '另一个实例正在维护调用日志分区，跳过';
        RETURN;
    END IF;
    FOREACH t IN ARRAY ARRAY['invocation', 'payload', 'rejection_minute'] LOOP
        FOR day IN SELECT generate_series(today - 1, today + future, interval '1 day')::date LOOP
            EXECUTE format('CREATE TABLE IF NOT EXISTS %I.%I PARTITION OF %I.%I FOR VALUES FROM (%L) TO (%L)',
                           target_schema, t || '_' || to_char(day, 'YYYYMMDD'), target_schema, t,
                           day::timestamptz, (day + 1)::timestamptz);
        END LOOP;
    END LOOP;
    PERFORM pg_advisory_unlock(7811896419348204615);
END $$;

SET client_min_messages = notice;
-- 过期分区先 DETACH（只这一步锁父表，毫秒级）并提交，再 DROP 已脱离的表；直接 DROP 分区会在删文件期间一直锁住父表、挡住写入。
-- 上次在两步之间中断留下的已脱离旧表按表名也能找到，一并删除。DO 块内 COMMIT 需 PostgreSQL 11 及以上，且不能在显式事务里执行。
DO $$
DECLARE
    target_schema text := current_setting('lingye.schema');
    keep_days integer;
    parent_name text;
    partition record;
BEGIN
    IF NOT pg_try_advisory_lock(7811896419348204615) THEN  -- 与后端维护共用同一把锁（"lingyeLG"）
        RAISE NOTICE '另一个实例正在维护调用日志分区，跳过';
        RETURN;
    END IF;
    FOR partition IN
        SELECT c.relname AS child, EXISTS (SELECT 1 FROM pg_inherits i WHERE i.inhrelid = c.oid) AS is_attached
        FROM pg_class c
        JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = target_schema AND c.relkind = 'r'
          AND c.relname ~ '^(invocation|payload|rejection_minute)_[0-9]{8}$'
        ORDER BY c.relname
    LOOP
        parent_name := regexp_replace(partition.child, '_[0-9]{8}$', '');
        keep_days := CASE WHEN parent_name = 'payload'
                          THEN current_setting('lingye.payload_retention_days')::integer
                          ELSE current_setting('lingye.retention_days')::integer END;
        IF to_date(right(partition.child, 8), 'YYYYMMDD') < current_date - keep_days THEN
            IF partition.is_attached THEN
                EXECUTE format('ALTER TABLE %I.%I DETACH PARTITION %I.%I', target_schema, parent_name, target_schema, partition.child);
                COMMIT;
            END IF;
            EXECUTE format('DROP TABLE IF EXISTS %I.%I', target_schema, partition.child);
            COMMIT;
            RAISE NOTICE '已删除过期分区 %.%', target_schema, partition.child;
        END IF;
    END LOOP;
    PERFORM pg_advisory_unlock(7811896419348204615);
END $$;
