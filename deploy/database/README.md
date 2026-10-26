# 建库、数据库升级与注释

| 存储 | 建库资料 | 迁移唯一来源 | 当前目标 |
| --- | --- | --- | --- |
| 平台元库 | [平台建库参考](init-platform.sql) | [平台迁移目录](../../server/src/main/resources/db/migration) | V1–V11；23 张表 |
| 公共 Agent 专库 | [现有 Agent 建库脚本](../agent-service/init-database.sql) | [Agent 迁移目录](../../agent-service/src/main/resources/db/migration) | V1–V2；1 张表 |
| 调用日志（元库同库 `call_log` 模式） | 随平台元库，无需单独建库 | [日志迁移目录](../../server/src/main/resources/db/calllog) | V1–V4；启用 `LINGYE_CALL_LOG_STORE=postgres` 时由后端独立的 Flyway 迁移，见[调用日志运维手册](../production/调用日志运维手册.md) |
| 外接业务库 | 由业务库维护方提供 | 不纳入本项目 Flyway | 不随平台升级执行其 DDL |

建库脚本只创建角色和数据库，由数据库管理员对明确的新目标执行；不在本次运行。应用表由各自 Flyway 创建，两套迁移不能放进同一数据库。不要使用历史 `docs/改造/02-表结构.sql` 替代当前迁移。

## 平台迁移顺序

| 版本 | 文件 | 内容 |
| --- | --- | --- |
| V1 | `V1__lingye_meta_schema.sql` | 基础应用、数据源、接口、发布和预留治理表 |
| V2 | `V2__catalog_runtime.sql` | runtime_json 扩展、目录扩展与 SQL 资产主表 |
| V3 | `V3__sql_assets_and_workflows.sql` | SQL 资产修订、流程引用及流程配置列 |
| V4 | `V4__custom_request_path_http_status.sql` | 自定义请求路径及成功 HTTP 状态码 |
| V5 | `V5__mutable_endpoint_draft.sql` | 可变草稿与逻辑修订测试关联 |
| V6 | `V6__schema_comments.sql` | V1–V5 的 20 表、194 字段及 8 个索引的中文注释 |
| V7 | `V7__route_cache_recovery.sql` | 已发布路由缓存同步意图表 `ly_route_cache_sync`（含中文注释） |
| V8 | `V8__invocation_idempotency.sql` | 业务调用幂等容量账本及记录表（含中文注释） |
| V9 | `V9__endpoint_transport.sql` | `ly_endpoint_revision`、`ly_endpoint_draft_state` 增加发布协议 `transport`（https/http/both，默认 https，含中文注释） |
| V10 | `V10__invocation_idempotency_retention.sql` | 幂等记录两个部分索引（按完成时间清理过期 completed、统计 unknown）及注释更新，不改数据 |
| V11 | `V11__invocation_idempotency_capacity.sql` | 幂等容量在线迁移与 unknown 人工处置的注释更新，不改表结构和数据 |

Agent 专库 V1 为 `V1__shared_agent.sql`，创建 `agent_documents` 及索引；V2 为 `V2__schema_comments.sql`，补充 1 表、4 字段及 2 个索引的中文注释。

## 按现有状态选择路径

| 当前状态 | 后续执行方式 |
| --- | --- |
| 全新空库 | 先建库/角色，再由应用 Flyway 完整建表 |
| 已有 Flyway 历史 | 备份后由新版本自动校验旧迁移、追加新迁移 |
| 从其他主机迁入 | 在应用尚未启动的新空库恢复完整 dump（含 Flyway 历史），还原目录与原主密钥后启动 |
| 已有表但没有本项目 Flyway 历史 | 先核对来源和完整结构，不自动 baseline、清表或手工插 history |
| 旧 JSON file 模式 | 使用现有 `scripts/migrate-catalog.sh` / `CatalogMigrator` 的 dry-run、apply 流程，目标是指定的独立空元库 |

JSON 迁移的 dry-run 会初始化目标 schema，并在事务内写入/回读后回滚配置数据，因此不等于对任意现用库无副作用的查询。该迁移不会搬迁上传文件、调用日志或 Agent 专库。原 JSON 目录及主密钥须保留，旧测试状态需要重新验收。

## 迁移后的只读检查

使用 [inspect.sql](inspect.sql)，分别连接两套数据库执行。脚本显示数据库、Flyway 版本/校验和、注释覆盖及缺失项，不读取配置正文、密码密文或模型信息。

- 平台预期：历史到 V11，23 张项目表、216 个字段均有注释。
- Agent 预期：历史到 V2，1 张项目表、4 个字段均有注释。
- Flyway `success` 全部为 true，缺失注释查询为空。
- 空库无 `flyway_schema_history` 时脚本应报错，不能误判为已迁移。

资料包 SHA-256 校验原始文件字节；Flyway checksum 使用自身算法，两者不能直接比较数值。已应用脚本保持原样，后续结构或注释变化追加新版本。迁移失败时核对版本与原发布包，不手改 history 或使用 repair 掩盖差异。

中文用途及预留字段状态见[数据库说明](../../docs/数据库说明.md)，备份恢复与升级顺序见[生产部署说明](../production/README.md)。
