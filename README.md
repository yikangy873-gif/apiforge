# APIForge (接口工坊)

**Turn PostgreSQL SQL into testable, publishable HTTP APIs.**

[![Unit tests and build](https://github.com/yikangy873-gif/apiforge/actions/workflows/ci.yml/badge.svg)](https://github.com/yikangy873-gif/apiforge/actions/workflows/ci.yml)
[![Smoke tests](https://github.com/yikangy873-gif/apiforge/actions/workflows/e2e-smoke.yml/badge.svg)](https://github.com/yikangy873-gif/apiforge/actions/workflows/e2e-smoke.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

[English](#why-it-exists) · [Screenshots](#screenshots) · [Architecture](#architecture) · [Getting Started](#getting-started) · [中文说明](#中文说明)

APIForge is a SQL-to-HTTP interface factory. You configure PostgreSQL SQL as versioned HTTP APIs, test them safely inside rolled-back transactions, publish an immutable snapshot, and invoke that snapshot. An AI SQL Agent can draft an interface from real table schemas and a business description. Optional Groovy scripts transform the response or express constrained business logic. Model configuration lives in a standalone Agent service, isolated from business databases.

This repository is intended for local development and acceptance. It is **not** a production multi-user deployment.

### Highlights

- **Safe by construction** — Named parameter binding (never string-concatenated SQL), mandatory rolled-back test proof before publishing, immutable release snapshots, and optional `Idempotency-Key` protection for write calls.
- **SQL + Groovy + Flow** — Author pure SQL queries, SQL + sandboxed Groovy response transforms, Groovy-only handlers, or same-database multi-step SQL/assertion workflows.
- **Schema-aware SQL Agent** — Generates read-only SQL proposals from selected PostgreSQL metadata and JSON examples in an isolated service; never reads business rows or database passwords, and never auto-saves or auto-publishes.
- **Operational guardrails** — Optional Redis published-route caching, optional public-only HTTP/HTTPS listeners (`18090` / `18443`) where management/Agent/file routes return `404`, and formal invocation audit logs with masked payloads.

## Screenshots

| Workbench: SQL + Groovy Editor | Transactional Test Workbench (Auto Rollback) |
| :---: | :---: |
| ![SQL and Groovy Editor](docs/assets/editor-sql-groovy.png) | ![Transactional Test Workbench](docs/assets/test-workbench.png) |
| **Version Snapshots & Rollback** | **Formal Call Logs & Audit Center** |
| ![Version Management and Publishing](docs/assets/version-publish.png) | ![Formal Call Logs](docs/assets/call-logs.png) |

<details>
<summary>More screenshots: App endpoints list, table schema context, datasources &amp; standalone Agent console</summary>

| Application Endpoints | Schema Context & Parameter Binding |
| :---: | :---: |
| ![Application Endpoints](docs/assets/app-endpoints.png) | ![Table Schema Context and Parameters](docs/assets/editor-schema-params.png) |
| **PostgreSQL Datasources** | **Standalone Agent & Model Console** |
| ![Datasources Management](docs/assets/datasources.png) | ![Agent Console](docs/assets/agent-console.png) |

</details>

## Why it exists

Exposing database operations as HTTP APIs usually means writing a new service for every query, then wiring tests, versioning, and a release path by hand. APIForge keeps that work in one workbench: bind named parameters (no string-concatenated SQL), run a test inside a rolled-back transaction, and only then publish a snapshot that callers hit. The SQL Agent may propose a draft; it does not save, test, execute, or publish on its own.

## Architecture

Four application processes work together. The business backend owns catalogs, execution, and publishing. The Agent service only generates and statically checks proposals; it never connects to a business database or runs the generated SQL.

```mermaid
flowchart TB
  WB["Workbench<br/>frontend/ · Vue 3 · :5173"]
  AC["Model console<br/>agent-console/ · Vue 3 · :5180"]
  EXT["Published API clients"]
  SV["Business backend<br/>server/ · Java 21 / Spring Boot<br/>LingyeApplication · :18080"]
  CAT["Catalog metadata<br/>PostgreSQL meta DB or file catalog"]
  REDIS["Optional Redis<br/>published-route cache"]
  DS["User-configured<br/>PostgreSQL business datasources"]
  AS["Shared Agent service<br/>agent-service/ · Java 21 / Spring Boot · :18180"]
  APG["Dedicated Agent PostgreSQL<br/>default :18432"]
  LLM["Configured model endpoint<br/>origin allowlist"]

  WB -->|"Admin, draft, test, publish"| SV
  EXT -->|"Published calls"| SV
  SV --> CAT
  SV --> REDIS
  SV -->|"Bound SQL, same-database transaction"| DS
  SV -->|"SQL Agent adapter<br/>schema snapshots only, no passwords or row data"| AS
  AC -->|"Admin API and health"| AS
  WB -.->|"Optional in-workbench model admin"| AS
  AS --> APG
  AS --> LLM
```

The workbench Vite dev server defaults to `127.0.0.1:5173` and proxies management APIs to the backend on `127.0.0.1:18080`. The model console defaults to `127.0.0.1:5180` and proxies `/admin` and `/health` to the Agent service on `127.0.0.1:18180`. Those addresses are local development defaults, not a hosted product.

The backend entry is a single Spring Boot application, `LingyeApplication` → `Platform`. Catalog storage is selected by `LINGYE_CATALOG_MODE`: `postgres` uses a dedicated metadata database; otherwise a file catalog is used and PostgreSQL is not required for the catalog itself. Business datasources, the catalog, the Agent database, and each component’s master key are separate.

## Interface lifecycle

```mermaid
flowchart LR
  A["Describe the need<br/>and select tables"] --> B["SQL Agent<br/>discuss / generate"]
  B --> C["Preview proposal"]
  C --> D["Apply to the current draft"]
  D --> E["User saves the draft"]
  E --> F["User tests<br/>transaction rolled back"]
  F --> G["User publishes<br/>expectedRevisionId + test proof"]
  G --> H["Immutable published snapshot"]
  H --> I["Invoke the HTTP API"]
```

Save, test, and publish are always explicit user actions. Applying an Agent proposal only patches the current draft: SQL, parameters, the public request example, the response shape, and, when a transform is proposed, the response script. A `ready` result means the proposal passed static checks; `runtimeVerified` stays `false` until the user tests it against a database.

## Published calls versus management

```mermaid
flowchart TB
  W["Workbench"] --> ADMIN["Management APIs on :18080"]
  ADMIN --> CAT["Catalog"]
  ADMIN --> TEST["Test and history dry-run<br/>rolled back, not formal call logs"]

  C["API caller"] --> ROUTE["Published route<br/>/api/open/... or a custom path"]
  ROUTE --> CACHE{"Route cache"}
  CACHE -->|"Default: read catalog"| EXEC["Execute the published snapshot"]
  CACHE -->|"Optional Redis: encrypted route snapshot"| EXEC
  CACHE -->|"Redis mode, miss or fault"| ERR["ROUTE_CACHE_UNAVAILABLE<br/>no catalog fallback on this path"]
  EXEC --> PG["Business PostgreSQL"]
  EXEC --> LOGS["Formal call logs"]
```

Optional public ports (`LINGYE_HTTPS_*`, default 18443; `LINGYE_PUBLIC_HTTP_*`, default 18090) are off by default. When enabled, they serve **published business APIs only**; management, SQL Agent, file, and actuator routes return 404. The primary management port remains loopback-only. Redis, when enabled with `LINGYE_ROUTE_CACHE_MODE=redis`, caches the published *route configuration*, not business query results. Production Redis acceptance is still pending.

## Core capabilities

- **Datasources.** Create, edit, connection-test, and retire PostgreSQL sources. Passwords are stored encrypted and never echoed. The platform reads real table catalogs, column types, comments, primary keys, unique constraints, and foreign keys. Agent context does not include business rows or database passwords.
- **Interface configuration.** Applications own endpoints. Methods are GET, POST, PUT, and DELETE. Paths may use an application prefix or a custom business path. Script mode runs statements on one datasource, in one transaction, with timeouts and row / impact limits. Parameters support required or nullable fields, defaults, nested object paths, arrays, and JSON / JSONB in the workbench. Values are bound as parameters, not concatenated into SQL.
- **Groovy.** Script mode uses a Groovy return script to shape the HTTP response. Execution can also be SQL + Groovy or Groovy-only, in a sandboxed runtime with a documented API allowlist — not a full Groovy or Spring environment. A controlled `http.request` can call allowlisted origins; test and history dry-runs refuse external calls unless the user explicitly enables them for that run.
- **Flow mode.** Named SQL and assertion steps, conditions, and result mapping, limited to a same-database transaction. SQL assets are immutable revisions referenced by flows. There is no standalone SQL-asset management page; cross-database transactions and batch steps are not supported.
- **Draft, test, and publish.** Saving updates only the current draft and does not unpublish or overwrite the live snapshot. A meaningful config change allocates a new `revisionId` and requires a new test. Tests and history dry-runs roll back. Publishing requires `expectedRevisionId` and a test proof that matches the current revision and datasource configuration. Only a successful publish archives an immutable snapshot and switches the live entry. Rollback restores history as a new untested draft; the live version stays until the user tests and publishes again.
- **Formal invocation and logs.** Successful formal calls commit; failures, limit breaches, and timeouts roll back; an unknown transaction outcome is not treated as success. Responses include a readable error, HTTP status, and `errorId` / `requestId`. A dedicated log page filters formal calls; ordinary tests, history dry-runs, and Agent generation are not recorded as formal calls.
- **SQL Agent.** Works on saved endpoints and unsaved drafts, so you can start from selected tables without creating a catalog entry first. It produces a single read-only SQL proposal from real schema, a description, and optional request or response JSON examples. The conversation supports clarification, refine, cancel, retry, and preview. Request JSON types are preserved (a numeric string stays a string; a constrained CAST may adapt it to a column type). The Agent maps only string, integer, number, and boolean scalar parameters — not arrays, and not write SQL. Manual workbench support for arrays or JSON parameters does not mean the Agent can generate them.
- **Model management.** The standalone console, and optionally the workbench, configure model connections (Chat Completions or Responses). A connection must pass both a connectivity test and a structured-output test before it can be enabled. Defaults are bound per client + tenant + agent. Model origins use an explicit allowlist. Admin sessions and CSRF tokens stay in memory, not in browser storage. Newly issued integration credentials are shown once.
- **Other.** An optional Redis published-route cache is implemented as described above. An independent file-resource MVP (`POST /api/files`, `GET /api/files/{id}`) exists for local development and is not configured from the endpoint editor.

## Repository map

| Path | Role |
| --- | --- |
| `frontend/` | Vue 3 / TypeScript SQL interface workbench |
| `server/` | Java 21 business backend (Spring Boot 4, single entry `LingyeApplication`) |
| `agent-service/` | Standalone Java 21 / Spring Boot shared Agent, SQL capabilities, model config, and its own PostgreSQL |
| `agent-console/` | Standalone Vue model console |
| `deploy/` | [Deployment notes](deploy/README.md): Agent single-instance Docker / Compose, database checks, production upgrade notes. Platform containerization and target-environment verification are still outstanding. |
| `scripts/` | Local start, runtime discovery, migration, and acceptance helpers |
| `e2e/` | Playwright smoke and lifecycle tests against an isolated local stack |
| `docs/` | [Documentation index](docs/README.md): current status, feature list, runbook, screenshots (`docs/assets/`), and design contracts |
| `tasks/` | Early collaboration archive, not the current development queue |

## Getting started

Prerequisites: Java 21, Maven 3.9+, Node.js and npm. A local demo database or the Agent service also needs PostgreSQL 16 server tools (`pg_ctl`, `initdb`, `psql`).

### 1. Quick start (file catalog mode — no metadata database needed)

From the repository root, you can start the workbench and backend immediately in file-catalog mode:

```bash
LINGYE_ENV_FILE=/dev/null LINGYE_CATALOG_MODE=file bash scripts/start-backend.sh
bash scripts/start-frontend.sh
```

Or use the default scripts (which read `scripts/run/catalog.env` if present, otherwise fall back to file mode):

```bash
bash scripts/start-backend.sh
bash scripts/start-frontend.sh
```

On macOS, `bash scripts/mac-up.sh` wraps the same scripts and can start a demo PostgreSQL cluster (`pgdemo/`). Set `LINGYE_SKIP_DEMO_DB=1` to skip the demo cluster and use a datasource you already have.

### 2. Standalone Agent service (optional, for AI SQL Agent)

The Agent service is started separately; it does not share the business database or the business start scripts. See [agent-service/README.md](agent-service/README.md). The model console can be skipped with `AGENT_SKIP_CONSOLE=1` when model admin is used from the workbench.

### 3. Default local ports & quick API call

| Role | Address |
| --- | --- |
| SQL workbench | `http://127.0.0.1:5173` |
| Business backend | `http://127.0.0.1:18080` |
| Model console | `http://127.0.0.1:5180` |
| Agent API | `http://127.0.0.1:18180` |
| Agent PostgreSQL | `127.0.0.1:18432` |

Once you create an app (e.g. `staff_directory`), configure an endpoint (e.g. `POST /staff/by-state`), pass a transactional test, and publish `v1`, invoke the published snapshot directly:

```bash
curl -sS -X POST http://127.0.0.1:18080/api/open/staff_directory/staff/by-state \
  -H 'Content-Type: application/json' \
  -d '{"state":"A"}'
```

### 4. Local verification & tests

```bash
# Workbench unit tests & production build
cd frontend && npm test && npm run build

# Agent console unit tests & production build
cd agent-console && npm test && npm run build

# Business backend tests (uses isolated temp PostgreSQL clusters; set LINGYE_PG_BIN if needed)
cd server && LC_ALL=C mvn test

# Agent service tests & deployment checks
mvn -B -ntp -f agent-service/pom.xml verify
python3 agent-service/scripts/check-deployment.py
python3 agent-service/scripts/test-dev-script.py

# Isolated browser smoke & lifecycle tests (starts its own temporary backend/frontend)
cd e2e && npx playwright test
```

A listening port or a historical PID is not proof of service identity or code version. Confirm process identity, working directory, and the running artifact before restarting anything. The full runbook, isolated preview environment setup, configuration, and troubleshooting are in [docs/本机启动说明.md](docs/本机启动说明.md). A local acceptance snapshot of these ports is recorded in [本机已启动.md](本机已启动.md); treat it as a snapshot, not a live status page.

Secrets, master keys, catalog credentials, and runtime env files stay in protected, gitignored local directories (`data/`, `scripts/run/`, `agent-service/.local/`, and similar). Do not commit them or paste them into logs.

Contributor-oriented handoff notes: [AGENTS.md](AGENTS.md), [feature list](docs/功能清单.md), [current status](docs/项目现状.md), [backend](docs/后端交接.md), [frontend](docs/前端交接.md).

## Current status and limitations

- The workbench runs in a local single-user development mode. Unified login, real tenant authorization, publication review, and a production multi-user deployment are not in place.
- The APIForge Vue file-generation Agent is a separate capability and is **not wired yet**. The Vue workbench is not that Agent.
- The shared Agent service supports a **single instance** only. Memory queues and admin sessions are not multi-replica safe. A restart marks unfinished tasks as `interrupted` and does not replay model calls.
- SQL Agent proposals are a restricted read-only subset. The hand-authored SQL workbench is broader; do not treat Agent limits as platform-wide limits.
- Platform-wide Docker / Compose packaging is not implemented. Existing Agent container materials still need verification on a target Docker host.
- Optional Redis route caching is implemented and has been exercised locally; production Redis acceptance is still pending.
- Flow mode is same-database only. Cross-datasource transactions are not supported.

## License

[MIT](LICENSE). Copyright (c) 2026 yikangy873-gif.

---

## 中文说明

**APIForge（接口工坊）** 是一个 SQL 到 HTTP 的接口工厂：把 PostgreSQL SQL 配置成可测试、可发布、可调用的 HTTP 接口。SQL Agent 可根据真实表结构和业务描述生成接口草稿；Groovy 用于响应转换或在受限环境中编写业务逻辑。模型配置在独立的公共 Agent 服务中，与业务数据库隔离。

本仓库面向本机开发与验收，**不是**生产环境的多用户部署。

### 核心特性一览

- **安全底线内建：** 命名参数绑定（不把请求值拼接进 SQL）、发布前强制校验匹配当前修订与数据源的事务回滚测试证明、不可变线上快照，以及面向写接口的可选 `Idempotency-Key` 幂等保护。
- **SQL + Groovy + 流程编排：** 支持纯 SQL、SQL + 受限 Groovy 返回转换、纯 Groovy 脚本处理，以及同库事务下的多步骤 SQL / 断言流程。
- **表结构感知的 SQL Agent：** 在独立服务中基于真实 PostgreSQL 表结构快照与 JSON 示例生成只读 SQL 提案；绝不读取业务数据行或数据库密码，也不会自动保存、执行或发布。
- **运行与审计防护：** 支持可选的 Redis 已发布路由快照缓存、可选的纯对外业务端口（`18090` / `18443`，管理/Agent/文件/actuator 路径一律 404），以及带脱敏报文与耗时统计的正式调用审计日志。

### 界面预览

| 接口工作台：SQL 与 Groovy 编排 | 事务回滚测试工作台 |
| :---: | :---: |
| ![SQL 与 Groovy 编辑工作台](docs/assets/editor-sql-groovy.png) | ![事务回滚测试工作台](docs/assets/test-workbench.png) |
| **版本快照与回退发布** | **正式调用日志与审计中心** |
| ![版本管理与发布](docs/assets/version-publish.png) | ![正式调用日志](docs/assets/call-logs.png) |

<details>
<summary>展开查看更多界面：应用接口列表、表结构上下文与参数绑定、数据源管理、公共 Agent 管理台</summary>

| 应用与接口列表 | 表结构上下文与参数绑定 |
| :---: | :---: |
| ![应用接口列表](docs/assets/app-endpoints.png) | ![表结构上下文与参数绑定](docs/assets/editor-schema-params.png) |
| **PostgreSQL 数据源管理** | **独立公共 Agent 管理台** |
| ![数据源管理](docs/assets/datasources.png) | ![公共 Agent 管理台](docs/assets/agent-console.png) |

</details>

### 它解决什么问题

为每条查询单独写一个服务，再手工补测试、版本和发布路径，成本很高。APIForge 把这条链路收进同一个工作台：命名参数绑定（不把请求值拼进 SQL），在回滚事务中测试，确认后再发布不可变快照，调用方只打这份快照。SQL Agent 可以提出草稿，但不会自行保存、测试、执行或发布。

### 系统架构

组件关系与默认本机端口见上方 [Architecture](#architecture) 架构图。业务后端（`server/`，Java 21 / Spring Boot，唯一入口 `LingyeApplication` → `Platform`，默认 `127.0.0.1:18080`）负责目录、执行与发布。工作台（`frontend/`，Vue 3，默认 `127.0.0.1:5173`）通过 Vite 代理访问管理 API。公共 Agent（`agent-service/`，默认 `127.0.0.1:18180`）只生成并做静态校验，不连接业务库、不执行生成的 SQL；配套管理台在 `127.0.0.1:5180`，工作台内也可做本机模型管理。元数据目录由 `LINGYE_CATALOG_MODE` 选择 PostgreSQL 元库或文件目录；业务数据源、元库、Agent 专库和各自的主密钥相互独立。这些地址是本机开发默认值，不是对外托管产品。

### 接口生命周期

流程见上方 [Interface lifecycle](#interface-lifecycle) 图。保存只更新当前草稿，**不会**自动下线或覆盖已发布版本。测试与历史试运行都会回滚。发布必须提交 `expectedRevisionId`，且测试证明须匹配当前修订和数据源配置。只有发布成功才会归档不可变快照并切换正式入口。回退只把历史恢复为新的未测试草稿，线上版本保持不变，直到再次测试并发布。Agent 的 `ready` 只表示静态校验通过，`runtimeVerified` 仍为 `false`。

### 核心能力

- **数据源与表结构：** 新增、编辑、测试连接、失效与删除 PostgreSQL 数据源；密码加密存储、不回显。读取真实表目录、列类型、注释、主键、唯一约束和外键。Agent 上下文不含业务数据行和数据库密码。
- **接口配置：** 在应用下管理接口；支持 GET / POST / PUT / DELETE，以及前缀路径或自定义业务路径。脚本模式在同一数据源、同一事务中顺序执行，并限制超时、返回行数和影响行数。参数支持必填、可空、默认值；工作台还支持嵌套对象路径、数组和 JSON / JSONB。动态值通过命名参数绑定。
- **Groovy：** 脚本模式用返回脚本构造 HTTP 响应。也可以使用「SQL + Groovy」或「仅 Groovy」，运行在有文档化白名单的沙箱中，并不等于完整的 Groovy / Spring。受控 `http.request` 只能访问明确白名单中的 origin；测试和历史试运行默认拒绝外呼，必须在当次显式勾选。
- **流程模式：** 支持 SQL / 断言步骤、条件和结果映射，仅限同库事务。SQL 资产以不可变修订被流程引用。独立 SQL 库管理页已移除。跨数据源事务和批量步骤不在当前能力中。
- **正式调用与日志：** 默认路径为 `/api/open/{appCode}{path}`，也可使用通过保留路径检查的自定义路径。可选对外端口（HTTPS 默认 18443、HTTP 默认 18090）默认关闭；启用后只承载已发布业务接口，管理、SQL Agent、文件和 actuator 一律 404。正式成功才提交事务；失败、超限或超时回滚；结果未知不能当作成功。独立日志页展示正式调用；普通测试、历史试运行和 Agent 生成不计入正式记录。
- **SQL Agent：** 已保存接口和新建未保存草稿都可以生成，不必为了拿接口 ID 先保存。根据真实结构、业务描述和可选 JSON 示例，生成单条只读 SQL 提案，并支持澄清、继续修改、取消、重试和预览。请求 JSON 的类型保持原样。Agent 只映射 string / integer / number / boolean 四种标量参数，不支持数组参数和写入 SQL。工作台手工支持数组或 JSON 参数，并不代表 Agent 已能生成它们。应用提案只回填当前草稿，后续保存、测试、发布仍由用户明确操作。
- **模型管理：** 独立管理台（以及可选的工作台入口）配置模型连接，支持 Chat Completions / Responses；须通过连接测试和结构化输出测试后才能启用。按 client + tenant + agent 绑定默认模型，模型地址使用明确 origin 白名单。管理会话不写入浏览器存储；接入凭据只展示一次。
- **其他：** 可用 Redis 缓存已发布接口的**路由配置**（不缓存业务查询结果）；在 Redis 模式下，未命中或故障会返回 `ROUTE_CACHE_UNAVAILABLE`，不会在该请求链路上回源元库。该能力已在本机验证，生产 Redis 验收仍待完成。另有独立的本地文件资源 MVP（`POST /api/files`、`GET /api/files/{id}`），不在接口编辑页中配置。

仓库目录职责见上方 [Repository map](#repository-map)。

### 本机运行

完整步骤、隔离预览环境配置和排障见 [本机启动说明](docs/本机启动说明.md)。公共 Agent 的启动与备份见 [agent-service/README.md](agent-service/README.md)。密钥和运行配置只放在被 Git 忽略的受保护本地目录，不要写入仓库或日志。

若只想快速本地试用，可使用**文件目录模式**（无需先准备元数据 PostgreSQL）：

```bash
LINGYE_ENV_FILE=/dev/null LINGYE_CATALOG_MODE=file bash scripts/start-backend.sh
bash scripts/start-frontend.sh
```

macOS 也可使用 `bash scripts/mac-up.sh` 一键拉起演示库（`pgdemo/`）、后端和工作台前端（设置 `LINGYE_SKIP_DEMO_DB=1` 可跳过演示库）。

默认本机入口：工作台 `http://127.0.0.1:5173`，后端 `http://127.0.0.1:18080`，模型管理台 `http://127.0.0.1:5180`，Agent API `http://127.0.0.1:18180`。端口或历史 PID 不能证明服务身份或代码版本。

接口发布后即可直接用 HTTP 调用（例如已发布的 `staff_directory` 应用下 `/staff/by-state`）：

```bash
curl -sS -X POST http://127.0.0.1:18080/api/open/staff_directory/staff/by-state \
  -H 'Content-Type: application/json' \
  -d '{"state":"A"}'
```

常用测试与构建命令见上方 [Local verification & tests](#4-local-verification--tests)。

### 当前状态与限制

- 工作台仍是本机单用户开发模式；统一登录、真实租户授权、发布审核和生产多用户部署尚未完成。
- APIForge 的 Vue 文件生成 Agent **尚未接入**。不要把工作台的 Vue 前端误称为 Vue Agent。
- 公共 Agent 只支持**单实例**；内存队列和管理会话不支持多副本。重启会把未完成任务标为 `interrupted`，不会自动重放模型调用。
- SQL Agent 只覆盖受限的只读子集；手工 SQL 工作台的范围更宽，不要把 Agent 限制写成整个平台的限制。
- 平台级 Docker / Compose 尚未实现；现有 Agent 容器资料仍需在目标环境实跑验证。
- Redis 路由缓存已实现并在本机验证，生产验收仍待完成。
- 流程模式仅支持同库事务，不支持跨数据源事务。

### 许可

[MIT](LICENSE)。Copyright (c) 2026 yikangy873-gif.
