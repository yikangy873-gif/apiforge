# 自定义完整请求路径与成功 HTTP 状态码 Implementation Plan

> 2026-10-15 状态核对：已实现、验收并更新本机服务，后收入 74cb9bc。 证据与待办见 [计划索引](../../计划索引.md)，当前入口见 [项目现状](../../项目现状.md)。正文保留历史设计与检查项；旧暂停、禁止提交/重启等阶段限制按根 [AGENTS.md](../../../AGENTS.md) 的后续授权处理。

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [x]`) syntax for tracking. 本聊天已经指定 Grok CLI 负责后端、Antigravity CLI 负责前端，Codex 独立验收，不再询问执行方式。

**Goal:** 接口可选择直接使用自定义站点路径，成功响应可设置整数 200–299（排除 204、205，默认 200），保存、测试、发布、历史恢复和重启完整保留配置。

**Architecture:** 沿用现有 path 字段，增加路径模式和成功 HTTP 状态配置；正式调用从已发布快照一次性解析完整路径、方法、状态和响应外壳。默认模式兼容现有 `/api/open/{appCode}{path}`，自定义模式直接暴露 path。两种后端入口共用路由与传输结果，元库对完整生效路径施加全局唯一约束，前端代理同步支持自定义路径。

**Tech Stack:** Java / Spring Boot / JDK HttpServer、PostgreSQL / Flyway、Vue 3 / TypeScript / Vite / Vitest。

---

## 1. 用户范围与冻结契约

**2026-10-14 最新修订：204、205从允许配置的成功状态码中排除。此修订覆盖旧派发提示中“204/205空正文”的要求。两侧须先重读本计划，更新测试和回执。**

用户最终确认“排除204、205，其他201正常返回报文”。以最新范围为准，接受 **200–299 的整数，但排除 204、205**，不局限于 200/201/202。失败保持实际 4xx/5xx，状态码是 HTTP 状态行，不是响应 JSON 中的 successCode。202 仍执行当前同步事务；本次不引入异步任务系统。

接口创建、更新、详情、测试草稿、历史快照和 publishedContract 增加：

```ts
type PathMode = 'prefixed' | 'custom'
type RouteConfig = {
  pathMode?: PathMode       // 缺失 = prefixed
  path: string             // prefixed 为原后缀；custom 为完整站点路径
  successHttpStatus?: number // 缺失 = 200；存在时必须为整数 200..299，排除 204、205
}
type RouteView = RouteConfig & {
  requestPath?: string     // 只读、由 appCode + 所属快照配置派生；不作为客户端输入权威来源
}
```

示例：

```json
{"pathMode":"custom","path":"/staff/query","successHttpStatus":201}
```

对应 `POST http://127.0.0.1:18080/staff/query`，成功返回真实 HTTP 201；不能仍要求 `/api/open/staff_query/`。默认配置仍为 `POST /api/open/staff_query/qryStaff`、HTTP 200。

```ts
function requestPath(appCode: string, config: RouteConfig): string {
  return (config.pathMode ?? 'prefixed') === 'custom'
    ? config.path
    : `/api/open/${appCode}${config.path}`
}
function validSuccessHttpStatus(value: unknown): boolean {
  return typeof value === 'number' && Number.isInteger(value) && value >= 200 && value <= 299 && value !== 204 && value !== 205
}
```

### 路径规则

- custom 必须是以 `/` 开头的站点内固定路径，长度 2–256；ASCII 段允许字母、数字、`_`、`-`、`.`、`~`。
- 拒绝绝对 URL、查询串、fragment、空白、`%` 编码、反斜杠、通配符、路径参数、重复斜杠、末尾斜杠、`.` / `..` 整段；不静默改写路径。
- 规范例子 `/partner/v1/orders`、`/api/staff/query`；不限制用户必须使用 `/api`。
- 下列名称按“该路径本身或其子路径”保留：`/api/apps`、`/api/datasources`、`/api/sql`、`/api/admin`、`/error`、`/actuator`、`/apps`、`/datasources`、`/assets`、`/src`、`/node_modules`、`/@vite`、`/@id`、`/@fs`、`/@react-refresh`、`/__vite`、`/__open-in-editor`、`/index.html`、`/favicon.ico`；另保留根路径和精确 `/api`、`/api/open`。
- 允许 custom `/api/open/another/path`，必须和 default 模式实际地址参与同一个冲突判断，不得靠路由优先级绕过。
- 请求 query 不属于路由键；GET 参数、嵌套 POST 参数、响应外壳保持现有能力。两个入口不能使用不同解码规则使非法路径变成别名。
- 旧 prefixed 路径继续采用现有校验，避免本次升级改变已存在路径。

### 成功状态与正常响应报文

- 显式 null、字符串、小数、199、300、204、205 等无效值返回字段校验错误；缺省字段兼容旧数据。204/205 在前端和后端创建、更新、测试草稿配置校验中都必须拒绝，不是静默改回200。
- 200/201/202/其他允许配置的 2xx 保持当前 JSON 响应结构、编码和业务码；例如配置201时，HTTP状态码为201，报文照常返回。
- 取消原先的204/205空响应功能及选项，不开发本功能的空正文分支。已有通用HTTP客户端的防御性处理可以保留，但不得把204/205展示成可配置值。
- 测试管理接口自身保持 HTTP 200，成功时 `responsePreview.status` 是配置值，body/bodyText保持当前正常报文；执行结果区与正式响应一致。
- 错误、超时、未知提交结果、JSON 解析失败保持实际错误状态及已发布错误外壳、requestId。

### 版本、发布和兼容

- 两字段与 path 一样属于版本配置，修改后产生新 UUID / 下一个 vN、清除当前测试证明。只有测试通过并显式发布才改变正式地址和状态。
- 草稿保存不能让新路径提前生效，也不能把旧已发布路径的状态改成草稿状态。
- 发布原子切换；旧地址失效、新地址生效。同 method + 完整 requestPath 全平台唯一，冲突明确 HTTP 409，原有发布仍可调用。不同 method 可共用路径，必须各自正确命中。
- 历史快照、恢复为新草稿、文件和 PG 持久化、重启均携带字段。既有可读版本号功能必须保留。
- 旧数据缺省及显式 prefixed/200 不能改变原配置指纹、UUID、vN、发布快照、已通过测试证明。新增非默认字段指纹采用兼容扩展。
- 旧应用 code 修改的既有行为保留：prefixed 地址随 code 改变；custom 地址不变。更新 code 时也检查全平台路由冲突并原子回滚。

## 2. 工作区和职责边界

- 当前目录 `/Users/yangyikang/lp/lingye` 已有上一任务可读版本号的未提交成果，直接增量修改，禁止 reset、覆盖、切换分支、提交 Git。
- `frontend/src/components/editor/ParameterPanel.vue` 已有外部进行的 JSON 导入交互修改，本任务无需修改该文件，必须原样保留。
- Grok 仅修改 `server/` 和自己的后端回执；Antigravity 仅修改 `frontend/`（ParameterPanel 除外）和自己的前端回执。计划共享字段冻结，两边不得自行改名。
- 不手动停止或重启现有 18080/5173 服务，不操作、修改、发布实际业务接口，不使用业务数据库做写入测试。Vite 监听配置文件，修改配置可能触发它自身重载，不得另起重复服务。隔离 HTTP / PostgreSQL 测试使用独立目录、端口和进程。
- 不长期启动屏幕控制。Codex 如需浏览器，使用本次独立浏览器并在验收结束后关闭。

## 3. Grok 后端任务

### B1：配置、校验、版本与持久化

**Files:**
- Modify: `server/src/main/java/com/lingye/server/contract/Platform.java`
- Create: `server/src/main/java/com/lingye/server/contract/EndpointRoutePolicy.java`
- Create: `server/src/test/java/com/lingye/server/contract/CustomRouteConfigurationTest.java`

- [x] 先增加失败测试：缺省读取为 prefixed/200；custom `/staff/query` + 201 保存并刷新保留；207/226/299 合法；204/205、非法模式、保留路径和无效状态被拒绝。
- [x] 测试修改模式或状态会更新 revisionId/revisionNumber 且 testedRevisionId 清空；显式默认值保存不分配新版本；旧带测试证明的快照加载后仍可发布。
- [x] 实现模型 Endpoint、PublishedSnapshot 及 endpointFrom / endpointNode / snapshotOf / readSnapshot / snapshotMap / testConfiguration / applySnapshotAsNewDraft / copyPublished / 执行副本 / 旧 schema 迁移的完整传递。
- [x] endpointSummary、endpointView、revisionSummary、publishedContract 返回所属配置及派生 requestPath；buildCallUrl 使用已发布配置，未发布用草稿。
- [x] 用兼容指纹附加片段统一 script、workflow 测试证明、publishedConfigMatches；默认片段必须是空串：

```java
static String routeStamp(String mode, int status) {
    return "prefixed".equals(mode) && status == 200 ? "" : "\nhttp-route:" + mode + ":" + status;
}
```

- [x] 用 `/Users/yangyikang/tools/apache-maven-3.9.9/bin/mvn -q -f server/pom.xml -Dtest=CustomRouteConfigurationTest test` 确认新测试先红后绿；回执记录证据。

### B2：完整路径路由、传输状态与双入口

**Files:**
- Modify: `server/src/main/java/com/lingye/server/contract/Platform.java`
- Modify: `server/src/main/java/com/lingye/server/contract/ContractServer.java`
- Modify: `server/src/main/java/com/lingye/server/openapi/OpenInvokeController.java`
- Modify if needed: `server/src/main/java/com/lingye/server/bootstrap/web/GlobalExceptionHandler.java`
- Modify: `server/src/main/java/com/lingye/server/bootstrap/web/InfraController.java`
- Create: `server/src/test/java/com/lingye/server/contract/CustomRouteHttpTest.java`

- [x] 先测两个实际 HTTP 入口：custom `/partner/orders` 返回真实 201；prefixed 返回默认 200；同一路径 GET/POST 对应不同接口，不能先按 path 选中再检查 method。
- [x] 提取完整路径路由策略并在同一次执行目录快照中解析发布契约，内部传输结果承载 status/body，保留现有 `openInvoke` body-only 重载给现有测试/调用方。
- [x] 内部结果形状可采用以下记录；只供 Java 传输，不得序列化到业务响应：

```java
public record InvocationResponse(int status, Object body) {}
```

- [x] 正式调用的成功、已解析后的参数/SQL/JSON 错误都使用同一发布快照的配置；错误处理不得再次按可变目录重查外壳。解析原始 JSON 前先定位契约或在统一方法内解析原始报文，保证非法 JSON 也使用正确外壳。
- [x] ContractServer 根据正式路由识别及结果写出真实状态，去掉“只有 `/api/open/` 才是正式接口”的假设。
- [x] Boot 动态 fallback HandlerMapping 排在具体管理 controller 之后、通用 `/**` 静态资源映射之前，只有匹配已发布 method+path 时才返回 handler，否则返回 null 继续原路由；不能粗暴用 controller `/**` 吞掉其他资源。
- [x] 保留 `OpenInvokeController.invoke(HttpServletRequest, JsonNode)` 适配方法供现有 WorkflowContextBudgetTest 直接调用；Platform 旧 body-only openInvoke 在失败时继续抛出 RuleException，不得悄悄变成返回错误对象。
- [x] write/body 正常返回配置状态和原始JSON报文，保持 X-Request-Id；测试预览和正式调用记录都显示配置状态。日志 method/path/版本/业务码从本次发布快照取值，path 记录实际 requestPath。
- [x] workflow 的 context.request.path 同样为实际请求路径。script 和 workflow 的正式响应、预览、日志一致。
- [x] infra 能力信息增加支持 custom 路径和 200–299（排除204/205）信息，保留已有字段兼容。
- [x] 运行 `-Dtest=CustomRouteHttpTest`，包含非法 JSON 400、缺参数 400、SQL 故障、不可用数据源 503、超时 504、204/205 配置被拒绝以及201/202/207/299正常返回报文的断言；错误不能变成配置的 2xx。

### B3：发布冲突与 PostgreSQL 迁移

**Files:**
- Modify: `server/src/main/java/com/lingye/server/store/PostgresCatalogRepository.java`
- Create: `server/src/main/resources/db/migration/V4__custom_request_path_http_status.sql`
- Create: `server/src/test/java/com/lingye/server/contract/CustomRoutePostgresTest.java`

- [x] 先测跨 app custom 冲突、custom 与 prefixed 实际地址冲突、不同 method 共存、冲突发布后旧路由可调用；文件模式和 PG 一致。
- [x] 新迁移为 revision 增加 `path_mode NOT NULL DEFAULT 'prefixed'`、`success_http_status NOT NULL DEFAULT 200`（CHECK 200..299 AND NOT IN (204,205)），active_route 增加 `request_path`，回填旧 `/api/open/` + app_code + path_normalized 后再 SET NOT NULL；以 `(method, request_path)` 唯一约束替代原约束。不要修改 V1–V3；不改旧 runtime_json、UUID、stamp 和可读版本号。
- [x] CONFIG_COLUMNS、saveRevision、hydrateRelations、saveEndpoint 使用新列；完整 request_path 不能覆盖原 snapshot.path。继续保留可读版本号 runtime_json 回填逻辑。
- [x] publish、app code 更新和 offline 在既有 advisory transaction lock 事务里检查并切换；唯一约束冲突转为明确 409，不包装成笼统 IllegalStateException。失败时内存/元库旧发布保持一致。
- [x] 测试旧 V3 数据迁移不改 UUID、vN、stamp、旧发布；两个 Platform 实例并发发布、注入存储失败时一致；重启能调用正确路径和状态。
- [x] 完整后端验证：

```sh
LC_ALL=C LINGYE_PG_BIN=/opt/homebrew/opt/postgresql@16/bin /Users/yangyikang/tools/apache-maven-3.9.9/bin/mvn -q -f server/pom.xml test
```

- [x] 写回 `docs/改造/2026-10-14-自定义路径状态码-Grok后端回执.md`：实际改动、先红后绿、测试数量/失败/跳过、双入口/文件/PG/迁移覆盖、限制与未完成项；不要把跳过记成通过。

## 4. Antigravity 前端任务

### F1：共享配置流与校验

**Files:**
- Modify: `frontend/src/types.ts`、`frontend/src/api/client.ts`
- Modify: `frontend/src/stamp.ts`、`frontend/src/publishedState.ts`、`frontend/src/publishedContract.ts`
- Create: `frontend/src/endpointRoute.ts`、`frontend/src/endpointRoute.test.ts`
- Test: `frontend/src/api/client.test.ts` 及对应已有测试文件

- [x] 先写用例：默认模式/200、custom 地址、保存/刷新/发布回执/历史恢复保留两字段，缺字段旧响应兼容；状态整数范围及相同保留路径规则。
- [x] 在 EndpointInput、ScriptTestRequest、Endpoint、EndpointSummary、PublishedContract、RevisionSummary 显式传递新字段；API 规范化和 configOf 白名单不能遗漏。
- [x] endpointStamp 包含规范化默认值，模式/状态改动会标脏、需重测；不要让未经测试的草稿状态污染 publishedContract 或正式调用。
- [x] 定义并复用 `effectiveRequestPath(appCode, config)`、`successHttpStatusError(value)`、`customRequestPathError(path)`，避免各视图自行拼固定前缀。

### F2：配置界面、文档、预览和实际调用

**Files:**
- Modify: `frontend/src/views/EditorView.vue`
- Modify if appropriate: `frontend/src/components/editor/ResponseConfigPanel.vue`
- Modify: `frontend/src/open/call.ts` 及对应测试

- [x] 路径输入旁增加“默认前缀 / 自定义完整路径”选择，展示即时完整地址预览；custom 输入提示 `/staff/query`。切换不能无提示清空用户输入。
- [x] 增加“成功 HTTP 状态码”200–299 整数输入/可选输入，默认 200，提供 200/201/202 常用选项，204/205禁止输入保存；错误提示明确，不能与现有 JSON 成功业务码混淆。
- [x] 输入204/205时明确提示“不支持204/205，请选择其他2xx状态码以保留响应报文”，不发送保存/测试请求；后端也独立校验。
- [x] 调用地址、复制、示例/cURL、接口文档、历史版本、发布页用对应快照 requestPath/pathMode/status；正式调用以已发布配置为准，保留 vN 显示。
- [x] 正式调用对所有 2xx 显示成功，特别覆盖 201/202/207/299，均正常展示JSON报文。前端不自行强制把 HTTP 状态改为期望值。
- [x] 测试按钮调用管理 API 仍是正常 200，结果展示 responsePreview.status 的业务接口状态。

### F3：Vite 同源自定义路径代理

**Files:**
- Modify: `frontend/vite.config.ts`
- Test: `frontend/src/endpointRoute.test.ts`

- [x] 代理规则覆盖 `/staff/query`、`/partner/v1/orders`、`/api/staff/query` 及旧 `/api/**`，不能把 custom 请求返回 SPA HTML。
- [x] 排除根页面（含 query）、`/apps/**`、`/datasources`、静态资源及 Vite 内部路径；规则按路径段匹配，不能把 `/apps-extra/query` 当 `/apps/**`。保留 SPA 刷新、模块加载、HMR。
- [x] 不用硬编码另一个 origin、CORS 开关或隐藏中转地址替代用户配置的完整路径；沿用 LINGYE_API_TARGET。说明生产反向代理同样需转发业务自定义路径。
- [x] 完整前端验证：

```sh
npm --prefix frontend test
npm --prefix frontend run build
```

- [x] 写回 `docs/设计/2026-10-14-自定义路径状态码-Antigravity前端回执.md`：配置入口、数据链路、代理、测试/构建和未完成项。禁止修改 ParameterPanel.vue，禁止手动停止或重启运行中的 5173 服务；配置变动触发 Vite 自身重载属于正常文件监听行为。

## 5. Codex 独立验收

验收报告：`docs/改造/2026-10-14-自定义路径状态码验收.md`；独立证据目录：`docs/改造/证据/2026-10-14-自定义路径状态码/`。每项标明通过/失败/未执行及对应命令/HTTP 记录/截图；CLI 自测不能替代 Codex 验收。

| ID | 验收内容 | 必须证据 |
|---|---|---|
| A01 | diff 与范围核对，保留上一任务及外部 ParameterPanel 改动 | 基线文件哈希、实际 diff |
| A02 | 后端全量测试 | Codex 独立命令及精确数量/跳过 |
| A03 | 前端全量测试、类型检查及生产构建 | 独立命令与输出 |
| A04 | 旧配置缺省仍是旧地址和 200，UUID/vN/stamp/证明不变 | 旧目录/旧 PG 升级前后对比 |
| A05 | custom 完整路径及任意命名、多层路径可调用 | 两入口 HTTP 201/202，正式地址不含强制前缀 |
| A06 | 200–299 整数范围与非法值 | 200/201/202/207/226/299；199/300/204/205/小数/字符串/null 拒绝 |
| A07 | 204/205 不可配置且不丢报文 | 双入口创建/更新/测试草稿拒绝，前端校验与选项一致 |
| A08 | 保存刷新保留模式和状态 | 真实 HTTP 保存/详情，浏览器刷新截图 |
| A09 | 改草稿不影响已发布路径/状态，且使旧证明失效 | 保存后旧地址调用、禁止未测试发布 |
| A10 | 发布原子切换；旧地址不再命中新版本 | 新旧路径调用与 UUID/vN |
| A11 | 全平台同 method+完整路径冲突返回 409 | 跨 app、custom/prefixed、旧发布仍可用 |
| A12 | 同路径 GET/POST 正确分流 | 两个不同结果的真实 HTTP |
| A13 | 管理/infra/SPA/静态保留路径和非法路径拒绝 | 字段错误与正常页面/API 访问 |
| A14 | 错误保持实际状态和已发布错误外壳 | 参数/非法 JSON/SQL/503/504，不被 2xx 覆盖 |
| A15 | script/workflow 预览、正式状态与日志一致 | 预览 status、日志 path/method/revision/status |
| A16 | 旧 V3 元库迁移及新字段关系权威读取 | V4、重启后配置/历史/路由对比 |
| A17 | 文件及 PG 重启、两实例竞争、存储失败保持发布原子性 | 独立隔离测试 |
| A18 | 历史恢复为新草稿，需重测再发，历史不可变 | 完整恢复/测试/发布链路 |
| A19 | Vite 同源 custom 路由和旧接口、SPA/HMR/静态兼容 | 浏览器/network 原始响应与页面截图 |
| A20 | 201/202/207/299 前端显示成功与正常正文 | 浏览器真实调用截图 |
| A21 | 应用 code 修改的兼容与冲突处理 | prefixed 随 code，custom 不变，冲突回滚 |
| A22 | 清理隔离进程与浏览器、未操作真实业务接口 | 进程核对、清理记录 |

- [x] 先检查两 CLI 日志、最终输出、回执和实际文件，不能只看 PID/退出码判断完成。
- [x] 全量检查通过后，使用独立 HTTP/PG 环境执行 A04–A21；无关业务库不动。
- [x] 浏览器仅按需启动本次自动化实例，结束主动关闭，屏幕控制若未使用则不启动。
- [x] 汇总可复核结果，未通过或未执行明确说明；本轮不自动提交 Git，也不手动重启现有服务或发布业务接口。Vite 配置由自身文件监听重载，后端仍需后续正常更新服务才能进入现有站点。

## 后续执行记录：已授权更新本地服务

2026-10-14用户明确要求“重启加载新代码，都用最新的”。在A01–A22验收通过后，Codex已备份元库和本地状态、切换受控构建目录、重启本机18080/5173，完成V4迁移与17个接口配置/历史保护核对。此授权仅用于更新本机服务，没有发布业务接口或提交Git；详情及证据见验收报告的本地服务更新章节。
