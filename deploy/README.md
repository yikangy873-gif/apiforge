# 生产部署资料入口

目标环境：Docker / Compose。本批只整理资料和配置示例，未实现平台容器化、未部署或重启服务。

| 需要的资料 | 入口 |
| --- | --- |
| 首次部署、升级顺序、备份恢复与待完成条件 | [生产部署与升级说明](production/README.md) |
| 发布时逐项核对和登记 | [发布检查表](production/发布检查表.md) |
| 平台配置参考（中文注释、无真实凭据） | [平台 env.example](production/env.example) |
| Agent 配置字段解释 | [Agent 配置说明](production/Agent配置说明.md) |
| 建库、版本化迁移、升级后检查 | [数据库迁移说明](database/README.md) |
| 表与字段说明 | [数据库说明](../docs/数据库说明.md) |
| 现有独立 Agent Docker / Compose 材料 | [Agent 部署目录](agent-service/README.md) |

建表脚本只维护源码中的一份：平台 `server/src/main/resources/db/migration`、Agent `agent-service/src/main/resources/db/migration`。资料包中保留原目录和原文件，附逐文件 SHA-256；不另造一套重复维护的“全量初始化 SQL”。

资料包不含真实 env、密码、数据库、主密钥、模型 Key、业务配置备份、依赖缓存或应用镜像。现有 Agent Compose 有部署材料，但仍需目标环境实跑；平台完整 Compose 尚未实现，不能将此资料包当作一键上线包。
