-- 调用日志第 4 批压测：向 call_log 模式灌入模拟历史日志（只用于隔离的压测库，不要在现用元库执行）。
-- 先由后端启动一次完成 Flyway 迁移，再执行本文件创建函数；按天调用：
--   SELECT b4_fill('2026-10-23', 0, 24, 5000000, true);   -- 一天 500 万条，报文按真实大小
--   SELECT b4_fill('2026-10-22', 0, 24, 5000000, false);  -- 报文用几百字节的占位
-- 同一天可按小时拆成多段并行执行（h0 含、h1 不含），rows 是这一段的条数。
-- 摘要字段按真实规模填写：200 个接口（热点偏斜）、20 个应用、约 5% 失败（带 errorId）、0.05% 大报文。

SET search_path = call_log;

CREATE OR REPLACE FUNCTION b4_rand_hex(n integer) RETURNS text LANGUAGE sql VOLATILE AS $$
    SELECT string_agg(md5(random()::text), '') FROM generate_series(1, (n + 31) / 32)
$$;

CREATE OR REPLACE FUNCTION b4_fill(day date, h0 integer, h1 integer, total bigint, real_payload boolean) RETURNS bigint
LANGUAGE plpgsql SET search_path = call_log AS $$
DECLARE
    inserted bigint;
BEGIN
    WITH g AS MATERIALIZED (
        SELECT md5(random()::text || clock_timestamp()::text)::uuid::text AS id,
               (day::timestamp AT TIME ZONE 'Asia/Shanghai') + make_interval(hours => h0)
                   + random() * make_interval(hours => h1 - h0) AS called_at,
               md5(random()::text || 'r')::uuid::text AS request_id,
               floor(200 * power(random(), 3))::int AS ep,
               random() AS r,
               random() < 0.0005 AS large
        FROM generate_series(1, total)
    ), s AS MATERIALIZED (
        SELECT g.*,
               CASE WHEN r < 0.95 THEN 200 WHEN r < 0.97 THEN 400 WHEN r < 0.985 THEN 500 WHEN r < 0.995 THEN 504 ELSE 503 END AS status,
               CASE WHEN large THEN 150000 + (random() * 300000)::int ELSE 1500 + (random() * 4500)::int END AS response_bytes,
               500 + (random() * 900)::int AS request_bytes
        FROM g
    ), inv AS (
        INSERT INTO invocation (id, called_at, request_id, error_id, trace_id, app_id, app_code, app_name, endpoint_id, endpoint_name,
                                method, path, revision_id, revision_number, mode, datasource_id, channel, client_ip, peer_address,
                                user_agent, caller_id, request_bytes, response_bytes, replayed, idempotency_key_hash, outcome,
                                http_status, result_code, error_code, error_message, duration_ms, returned_rows, affected_rows,
                                transaction_status, external_calls, server_instance)
        SELECT id, called_at, request_id,
               CASE WHEN status <> 200 THEN md5(random()::text || 'e')::uuid::text END,
               CASE WHEN r < 0.3 THEN md5(random()::text || 't') END,
               md5('app' || (ep % 20))::uuid::text, 'app_' || (ep % 20), '应用' || (ep % 20),
               md5('ep' || ep)::uuid::text, '接口' || ep,
               CASE WHEN ep % 7 = 0 THEN 'GET' ELSE 'POST' END, '/api/open/app_' || (ep % 20) || '/query' || ep,
               md5('rev' || ep)::uuid::text, 1 + ep % 9,
               CASE WHEN ep % 10 = 0 THEN 'groovy' ELSE 'sql' END,
               CASE WHEN ep % 10 = 0 THEN NULL ELSE md5('ds' || (ep % 4))::uuid::text END,
               CASE WHEN ep % 3 = 0 THEN 'public_http' ELSE 'public_https' END,
               '10.' || (ep % 50) || '.' || (random() * 255)::int || '.' || (random() * 255)::int, '10.200.0.' || (1 + ep % 2),
               'Apache-HttpClient/4.5.13 (Java/1.8.0_291)', NULL, request_bytes, response_bytes, false, NULL,
               CASE WHEN status = 200 THEN 'success' WHEN status = 504 THEN 'unknown' ELSE 'failed' END,
               status,
               CASE WHEN status = 200 THEN '0000' ELSE '9999' END,
               CASE status WHEN 200 THEN NULL WHEN 400 THEN 'VALIDATION' WHEN 500 THEN 'EXECUTION_FAILED' WHEN 504 THEN 'TIMEOUT' ELSE 'SOURCE_UNAVAILABLE' END,
               CASE status WHEN 200 THEN NULL WHEN 400 THEN '参数 phone 必填' WHEN 500 THEN '执行失败，请联系平台' WHEN 504 THEN '超过总执行超时' ELSE '数据源暂不可用' END,
               CASE WHEN status = 504 THEN 10000 ELSE 5 + (power(random(), 4) * 2000)::int END,
               CASE WHEN status = 200 THEN (random() * 20)::int END, NULL,
               CASE WHEN ep % 10 = 0 THEN NULL WHEN status = 200 THEN 'committed' ELSE 'rolled_back' END,
               0, 'node-' || (1 + (random() * 1)::int)
        FROM s
        RETURNING 1
    )
    INSERT INTO payload (id, called_at, request_params, response_body)
    SELECT id, called_at,
           CASE WHEN real_payload
                THEN '{"phone":"138' || lpad((random() * 99999999)::bigint::text, 8, '0') || '","orgId":"ORG-' || ep
                     || '","page":1,"size":20,"operator":"user-' || (random() * 9999)::int || '","remark":"' || b4_rand_hex(request_bytes - 180) || '"}'
                ELSE '{"phone":"138' || lpad((random() * 99999999)::bigint::text, 8, '0') || '","page":1}' END,
           CASE WHEN NOT real_payload THEN '{"code":"0000","data":{"id":"' || md5(random()::text) || '"}}'
                WHEN large THEN '{"code":"0000","blob":"' || b4_rand_hex(response_bytes / 3) || '","rows":[' || repeat('{"staffName":"员工","status":"ACTIVE"},', response_bytes / 120) || '{}]}'
                ELSE '{"code":"0000","total":12,"rows":[' || (SELECT string_agg('{"staffId":"S' || i || '","staffName":"员工' || i
                         || '","orgName":"机构名称","email":"user' || i || '@example.com","status":"ACTIVE","createdAt":"2026-10-23T08:00:00","remark":"'
                         || b4_rand_hex(response_bytes / 40) || '"}', ',') FROM generate_series(1, 12) i) || ']}' END
    FROM s;
    GET DIAGNOSTICS inserted = ROW_COUNT;
    RETURN inserted;
END $$;

-- 建好保留期内的全部分区（后端只建昨天到未来 7 天），与后端命名、边界一致。
CREATE OR REPLACE FUNCTION b4_partitions(first_day date, last_day date) RETURNS integer LANGUAGE plpgsql SET client_min_messages = warning AS $$
DECLARE
    d date;
    t text;
    n integer := 0;
BEGIN
    FOREACH t IN ARRAY ARRAY['invocation', 'payload', 'rejection_minute'] LOOP
        FOR d IN SELECT generate_series(first_day, last_day, interval '1 day')::date LOOP
            EXECUTE format('CREATE TABLE IF NOT EXISTS call_log.%I PARTITION OF call_log.%I FOR VALUES FROM (%L) TO (%L)',
                           t || '_' || to_char(d, 'YYYYMMDD'), t,
                           d::timestamp AT TIME ZONE 'Asia/Shanghai', (d + 1)::timestamp AT TIME ZONE 'Asia/Shanghai');
            n := n + 1;
        END LOOP;
    END LOOP;
    RETURN n;
END $$;
