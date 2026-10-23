-- 补齐 V1、V2 显式索引的中文说明（主键索引除外）。注释只加在分区父索引上，按天分区的子索引不继承。

COMMENT ON INDEX invocation_endpoint_at IS '按接口筛选日志并按调用时间倒序翻页';
COMMENT ON INDEX invocation_app_at IS '按应用筛选日志并按调用时间倒序翻页';
COMMENT ON INDEX invocation_status_at IS '按 HTTP 状态码筛选日志并按调用时间倒序翻页';
COMMENT ON INDEX invocation_request_id IS '按请求编号（X-Request-Id）在整个保留期内定位单条日志';
COMMENT ON INDEX invocation_error_id IS '按错误编号定位失败日志，只索引有错误编号的记录';
COMMENT ON INDEX invocation_large_payload IS '大报文统计：只索引请求或响应超过 64 KB 的调用，统计时不扫整天摘要';
