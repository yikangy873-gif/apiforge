# 灵页接口工厂

将 PostgreSQL SQL 配置为可测试、发布和调用的 HTTP 接口。仓库包含接口工作台、Java 业务后端、独立公共 Agent 服务及模型管理台；SQL Agent 根据真实表结构和用户需求生成接口草稿。

截至 2026-10-15，公共 Agent 一期、对话式 SQL Agent、未保存草稿生成和请求 JSON 类型保真已合入 `main`，并更新本机开发验收服务。当前不是生产多用户部署；灵页 Vue 文件生成 Agent 尚未接入。

## 从这里开始

| 目的 | 文档 |
| --- | --- |
| 新对话或新 Agent 接手 | [AGENTS.md](AGENTS.md) → [项目现状](docs/项目现状.md) |
| 找未完成工作与原始计划 | [计划索引](docs/计划索引.md) |
| 看已有功能和限制 | [功能清单](docs/功能清单.md) |
| 修改后端 / 前端 | [后端交接](docs/后端交接.md) / [前端交接](docs/前端交接.md) |
| 本机运行和验证 | [本机启动说明](docs/本机启动说明.md) / [本机入口快照](本机已启动.md) |
| 公共服务 / 模型管理台 | [服务说明](agent-service/README.md) / [管理台说明](agent-console/README.md) |
| 查文档分类 | [文档导航](docs/README.md) |

## 代码地图

| 目录 | 职责 |
| --- | --- |
| `frontend/` | Vue 3 / TypeScript SQL 接口工作台 |
| `server/` | Java 21 业务后端；Main 与 Spring Boot 两个入口，共用业务核心 |
| `agent-service/` | 独立 Java 21 / Spring Boot 公共 Agent、SQL 能力、模型配置及专属 PostgreSQL 存储 |
| `agent-console/` | 独立 Vue 模型管理台 |
| `deploy/` | [部署资料入口](deploy/README.md)：Agent 单实例 Docker / Compose、数据库建库与迁移检查、生产升级说明及检查表；平台容器化与目标环境验证待做 |
| `scripts/` | 本机启动、运行时发现、迁移和验收辅助脚本 |
| `docs/` | 当前说明、计划、历史验收与设计证据 |
| `tasks/` | 早期协作任务存档，不是当前开发队列 |

本机工作台：[127.0.0.1:5173](http://127.0.0.1:5173)；模型管理台：[127.0.0.1:5180](http://127.0.0.1:5180)。访问前按启动说明核对状态，端口和历史 PID 不能证明服务身份或代码版本。

前端源码按用户约定交给实际 `agy` CLI；Codex 负责后端、合同、集成与验收。保存、测试和发布仍是用户明确操作，Agent 不自动执行或落地业务 SQL。密钥及运行配置只保留在受保护、被 Git 忽略的本地目录。
