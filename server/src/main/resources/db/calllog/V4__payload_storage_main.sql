-- 报文两列改为 STORAGE MAIN：压缩后优先留在行内，只有整行仍放不下时才移到 TOAST。
-- 默认 EXTENDED 下，压缩后约 1.6–1.9 KB 的响应体加上请求体超过 2 KB 行内阈值，会被移到 TOAST，报文关键词检索每行多一次
-- TOAST 索引与数据读取；第 4 批压测中指定接口 1 小时出参检索在写入负载下中位 8.4 秒。改后同样数据占用约多 5–13%，
-- 扫描访问的页约少 80%，同一检索中位 8.4 秒 → 1.05 秒。只改系统目录，不重写已有数据：新写入的行按新方式存储；新建分区继承父表设置（PostgreSQL 12 已验证）。

ALTER TABLE payload ALTER COLUMN request_params SET STORAGE MAIN, ALTER COLUMN response_body SET STORAGE MAIN;
