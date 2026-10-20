\set ON_ERROR_STOP on
-- 平台新元库的建库参考；仅在明确的新目标上由有建库权限的管理员执行。
-- 不支持重复执行，不改已有库，不自动创建应用表。
-- 由受保护环境提供 LINGYE_META_PASSWORD；不得将明文写到本文件或命令参数中。
\getenv app_password LINGYE_META_PASSWORD
CREATE ROLE lingye LOGIN PASSWORD :'app_password';
CREATE DATABASE lingye_meta OWNER lingye ENCODING 'UTF8';
REVOKE ALL ON DATABASE lingye_meta FROM PUBLIC;
GRANT CONNECT ON DATABASE lingye_meta TO lingye;
