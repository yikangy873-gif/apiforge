# 独立调用日志 Implementation Plan

> 2026-10-15 状态核对：已实现；后续稳定性加固升级为持久 JSONL 日志与跨 JVM 文件锁，正文存储设计属于当时阶段。 证据与待办见 [计划索引](../../计划索引.md)，当前入口见 [项目现状](../../项目现状.md)。正文保留历史设计与检查项；旧暂停、禁止提交/重启等阶段限制按根 [AGENTS.md](../../../AGENTS.md) 的后续授权处理。

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. 本聊天已授权直接分配和实现，不再请求实施确认；本轮不提交 Git。

**Goal:** 将调用日志移至独立模块，只记录命中已发布调用地址的正式请求，支持全局筛选、分页和详情。

**Architecture:** 继续使用 Platform 单进程日志 owner 和现有 open-calls.json 存储，增加发布路由确认后的记录闸门。新增管理查询接口及独立 Vue 页面；编辑页保留带筛选条件的跳转入口。PostgreSQL 模式保留现有快照/owner 机制，不引入日志表迁移。

**Tech Stack:** Java 21、Spring Boot/JDK HttpServer、PostgreSQL、Vue 3、TypeScript、Vitest、Playwright。

## 冻结契约

1. SPA 地址 `/call-logs`，左侧“调用日志”入口；加入后端保留路径和前端 Vite 绕过路径，按路径段判断，不误伤 `/call-logs-extra`。
2. 管理接口 `GET /api/admin/call-logs?appId=&endpointId=&outcome=&limit=50&offset=0`，两套 HTTP 入口均实现。appId/endpointId/outcome 可省略或为空；非空筛选为 AND；outcome 仅 success/failed/unknown，其余返回 400。limit 小于 1 回落 50、最大 200，offset 小于 0 回落 0；非整数字符串返回 400。响应 `{"items":[],"total":0,"limit":50,"offset":0}`，先筛选再分页，最新在前。旧接口 `/api/apps/{appId}/endpoints/{id}/calls` 保留，复用正式日志筛选和脱敏。
3. 日志字段：id、at、appId、appCode、appName（新记录）、endpointId、endpointName、method、path（实际完整路径）、revisionId、revisionNumber（可缺省）、clientAddress、requestParams、outcome、resultCode、httpStatus、durationMs、rowCount、errorMessage、errorId、test:false、source:"published"（新记录）。不伪造未存储的响应正文。页面版本优先 vN，无编号显示“历史版本”。
4. 仅在唯一 method+完整路径命中有效发布快照、快照完整性验证通过后设置 CallHit.recordable=true。在 JSON/参数/SQL 执行前捕获调用身份。只在 recordable 时记录成功或失败，包括缺参、无效 JSON、超大正文、连接/SQL/超时/未知失败。未知地址、未发布、已下线后的新请求、错误方法、路由歧义、草稿测试、管理查询不记录。执行中下线/改名/删除/重发仍按开始时捕获的发布身份记录，不能再次读取当前 published 状态决定是否保存。
5. 历史政策（用户已确认）：原始文件不删除、不重写。只展示 test 非 true、appId/endpointId/revisionId 非空的可确认正式记录（新版 source=published 记录也须完整）。缺少版本标识的旧记录不展示。历史记录不依据接口当前是否发布、存在来过滤；接口下线或删除后仍可查询已记录历史。既有历史记录在旧版本下无法证明所有来源，报告说明这一边界。
6. requestParams 对 Map/List 递归脱敏，字段名含 password/pwd/token/secret（忽略大小写）替换为 ***；新写入和查询返回旧记录的副本都脱敏，不能改变原始历史文件来达成此效果。脚本记录现有 flat payload；工作流同时可读取 body/query，因此工作流日志稳定保存 `{body: 原始正文对象, query: 解码查询对象}` 并递归脱敏，成功失败均使用此快照，不记录 headers。
7. 页面：应用、接口、结果筛选；刷新；总数和上一页/下一页；加载/错误/空态区分；详情展示脱敏参数、状态码、发布版本、错误信息和追踪 ID。成功绿色、失败红色、unknown 中性色；0 ms 正常显示。URL query 记录 appId/endpointId/outcome；切换应用清空接口并重置分页，筛选变化/刷新回第一页；返回/前进恢复筛选；异步请求序号避免旧响应覆盖新结果。已删除元数据用日志存储名称/ID 兜底，不能因当前目录缺少对象隐藏历史。
8. 编辑页删除嵌入日志表和相关状态/自动加载（含正式调用后自动加载），保留“查看本接口调用日志”按钮，router 跳转 `/call-logs?appId=...&endpointId=...`，沿用未保存离开保护。独立模块和接口入口只读。

## 任务 1：Grok CLI 后端

**Files:** 修改 server/src/main/java/com/lingye/server/contract/Platform.java、ContractServer.java、EndpointRoutePolicy.java 和 server/src/main/java/com/lingye/server/admin/AdminCompatController.java；新增聚焦调用日志测试。不得编辑 frontend/、脚本、旧验收文档或现有业务数据。

- [x] 先新增失败测试：草稿测试、未知/未发布/错误方法不增量；发布正式成功及参数失败各增加 1；实现记录闸门后运行转绿。
- [x] 新增全局查询，保留旧接口；实现历史资格、递归脱敏、过滤分页和 HTTP 参数校验；编写直接 Platform 和两套 HTTP 入口用例。
- [x] 捕获发布调用身份而非执行结束时的可变 Endpoint 字段；增加执行期间下线/重发的快照归属测试。
- [x] 增加真实隔离 PG 并发日志 owner、重启保留测试；加入 `/call-logs` 保留路径边界回归。
- [x] 将 server/pom.xml 和 src 复制到自己的 /tmp 构建目录（防 JDT 覆写 server/target）；执行 `LC_ALL=C LINGYE_PG_BIN=/opt/homebrew/opt/postgresql@16/bin /Users/yangyikang/tools/apache-maven-3.9.9/bin/mvn -q -f /tmp/<本次目录>/server-build/pom.xml clean test`。预期 0 failure/error/skip，原有 133 项继续通过。
- [x] 回执写 `docs/改造/2026-10-14-独立调用日志-Grok后端回执.md`，列出 diff、命令和真实通过/失败/跳过及限制，不把自测写成 Codex 验收。

## 任务 2：Antigravity CLI 前端

**Files:** 修改 frontend/src/App.vue、router.ts、views/EditorView.vue、api/client.ts 和 tests、types.ts、open/call.ts 和 tests、endpointRoute.ts 和 tests；新增 views/CallLogsView.vue 和必要聚焦 helper/test。不能编辑 ParameterPanel.vue、server/、脚本、真实接口或旧验收文档。

- [x] 先补 client/normalization/筛选与分页状态失败用例；实现 listCallLogs，保留 id、版本、应用接口元数据、total，不吞异常返回空态。
- [x] 实现独立页和侧栏唯一高亮，完成冻结契约中的筛选、分页、详情和错误态；按现有样式处理宽表、长路径/参数滚动。
- [x] 编辑页移除日志表及全部后台自动查询，保留携带 appId/endpointId 的跳转入口与离开保护。
- [x] 路由/Vite 保留路径和边界测试；修正原 result 中文/英文判断导致成功显示红色及 0 ms 问题。
- [x] 执行 `npm --prefix frontend test` 和 `npm --prefix frontend run build`，预期 0 fail/skip、类型检查及构建成功，原有 265 项继续通过。
- [x] 回执写 `docs/设计/2026-10-14-独立调用日志-Antigravity前端回执.md`，列出命令、真实结果和限制。若 CLI 身份认证失败，Codex 接管前端并据实标记，不能伪称 AGY 完成。

## 任务 3：Codex 独立验收

**Files:** `docs/改造/2026-10-14-独立调用日志验收.md` 及 `docs/改造/证据/2026-10-14-独立调用日志/`。所有业务调用只在新建隔离 PG/HTTP fixture，不修改现有 17 个接口/发布状态、不重放 /staff 写入。

| 编号 | 必须独立验证的行为 |
| --- | --- |
| L01 | 实际 diff、CLI 最终输出/回执一致；保留全部之前改动，ParameterPanel hash 不变 |
| L02 | 独立冻结源后端全套测试通过，0 失败/跳过 |
| L03 | 前端全套测试、类型检查、构建通过，0 失败/跳过 |
| L04 | 草稿/工作台测试执行不增加调用日志 |
| L05 | 未知、未发布、下线、错误方法请求不增加日志 |
| L06 | 发布默认前缀真实调用成功和失败均各记录一条 |
| L07 | 自定义完整路径、201+正常响应正文并保存真实 path/status |
| L08 | 无效 JSON、缺参、SQL 失败有正式日志；日志查询本身不增加记录 |
| L09 | 全局及应用/接口/结果组合筛选、total、分页、参数异常 |
| L10 | 旧 per-endpoint 查询兼容；legacy 可确认/不确认数据资格符合政策且文件不被查询重写 |
| L11 | 已下线/删除接口历史可查询，不与当前目录发布状态耦合 |
| L12 | 嵌套 Map/List 敏感字段写入和读取脱敏，普通字段保留 |
| L13 | 隔离 PG 并发追加不丢失、后端重启后日志保留 |
| L14 | 独立页侧栏、刷新、应用/接口/结果筛选及分页、URL 深链和返回正常 |
| L15 | 编辑页不再有日志表，带筛选跳转；日志 API 没有编辑页自动请求 |
| L16 | 成功/失败/unknown 颜色、0 ms、版本、完整路径、详情、空态/错误态；过时响应不覆盖 |
| L17 | SPA/Vite 地址正确，保留路径不可作为业务自定义地址，边界不误伤 |
| L18 | 验收后停止本次 PG/Java/Vite/自动浏览器，无屏幕控制残留；运行服务更新时只部署经过验证的冻结产物，业务配置/历史保持不变 |

- [x] 使用全新 /tmp 目录复制/哈希冻结源，在独立目录全量 Maven + npm 测试/构建；检查每个结果。
- [x] 用独立 PG 和随机空闲 HTTP/Vite 端口运行真实请求，保存状态码、日志数量/字段、断言结果；刷新运行 PID 文件避免重启后清理丢失进程。
- [x] 使用本次独立 headless Chrome/Playwright 浏览器验证真实页面与 API；finally 关闭浏览器，只清理自己的进程。
- [x] 复核实际 diff 和回执；有失败交回对应实现者修复，重新执行受影响验证。成功后写证据和局限，再向用户报告。不得将跳过或开发者自测当独立验收通过。

## 约束与计划自查

- 不提交 Git、不重置/覆盖既有未提交改动；不修改或发布真实业务接口；CLI 不自行重启服务。
- server/target 可能被用户编辑器 JDT 覆写，不能用于部署；不能关闭用户编辑器解决此问题。
- 不打印 catalog.env、数据库密码、真实请求参数等秘密；只在私有 /tmp 保存必要快照，证据不包含敏感正文。
- 外部 ParameterPanel.vue SHA256 应保持 `e0e501ab5b3bd767b8a70bb71cc29130ccc4975b497e82de5bb962e284d3872b`。
- 需求覆盖：独立模块见任务 2/L14-L15；仅发布地址记录见任务 1/L04-L08；筛选历史与兼容见 L09-L12；独立验收及清理见任务 3。接口名和字段以“冻结契约”为唯一依据。
