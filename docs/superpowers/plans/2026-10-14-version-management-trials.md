# 版本管理与内部试运行 Implementation Plan

> 2026-10-15 状态核对：已实现、验收并于 10-15 更新本机；原施工复选框未同步，不表示尚未开发。 证据与待办见 [计划索引](../../计划索引.md)，当前入口见 [项目现状](../../项目现状.md)。正文保留历史设计与检查项；旧暂停、禁止提交/重启等阶段限制按根 [AGENTS.md](../../../AGENTS.md) 的后续授权处理。

> 用户明确同意前后端一起实现：Grok 后端，Antigravity 前端，Codex 协调与独立验收。沿用当前工作区增量开发，不提交 Git，不恢复快照。本计划是本轮双方冻结契约。

**Goal:** 编辑页下半区用“版本管理与测试”替换“正式调用测试”。内部工作台/版本试运行不计入调用日志；真实发布地址的外部调用继续记录。当前草稿必须通过工作台测试才可发布。

**Architecture:** 新增只读版本详情与只执行服务器快照的内部试运行接口。试运行沿用已有回滚执行器和响应预览，不请求发布 URL，不改当前草稿/测试资格或线上版本。前端版本列表与详情/请求/结果同卡片展示，无 SQL 预览，按用户确认的生成效果图实现。

**Tech Stack:** Java21、双 HTTP 入口（legacy ContractServer / Spring Boot AdminCompatController）、PostgreSQL/文件目录、Vue3、TypeScript、JUnit、Vitest。

## 授权与既有约束

- 用户已同意本轮前后端一起完成。试运行按已认可效果图“自动回滚，不写入业务数据；不计入调用日志”设计。不能新增提交写入开关。
- 刚部署的“仅发布成功生成快照”必须保留。当前生产后端已是 V5、PID 65693，目录产物 backend-releases/20261014-160923-454442-51cc61030afe/classes。实现者不能重启/部署/迁移现有服务或真实数据库。
- 全部之前未提交改动要保留；禁止 reset、stash、checkout恢复、commit、push。不得编辑另一侧源码、ParameterPanel.vue、已部署 V1–V5 迁移、脚本或原验收/部署回执。
- 业务测试只用临时隔离数据库，不运行真实 /staff 写入。屏幕服务按需，结束清理自己启动的进程，不能关闭用户浏览器/Codex。

## UI 参考与范围

效果图：`docs/设计/2026-10-14-版本管理与测试效果图.png`（用户最终认可的无 SQL 预览版）。前端先看图。

1. 保留上半区发布管理、当前草稿→最近测试→线上版本及线上 URL/复制/文档入口。只有工作台对当前保存草稿的有效测试通过，发布按钮才可用；后端仍独立门禁。
2. 下半区标题“版本管理与测试”，辅助文案“选择一个版本，查看配置并试运行”，轻提示“内部测试 · 不记调用日志”。左约20%为版本列表，右为选中版本配置摘要+试运行。
3. 左侧显示当前线上版本及保留历史快照（含旧格式历史），选中行高亮；默认选中线上版本，无线上时选历史。当前未发布草稿由工作台测试，不作为历史快照试运行候选。无可用快照时显示清晰空态、引导测试草稿后发布。不要造假版本、发布时间或后端缺失字段；时间不可得则不显示或显示“—”。
4. 右侧摘要只展示版本号/状态、方法、路径、数据源名、成功 HTTP 状态，以及“恢复为草稿”按钮。**完全删除 SQL 预览、SQL 摘要、SQL 折叠入口，不在这个卡片任何位置展示 SQL。** 工作台 SQL 编辑器和管理 SQL 库入口不在删除范围。
5. 摘要下直接是“版本试运行”：请求体 / 请求头 / Query参数切换，填入示例，试运行按钮。请求编辑器和结果面板左右等宽，加高使用移除 SQL 的空间；显示实际 responsePreview 正文/HTTP 状态/耗时与 passed/failed/unknown。
6. 底部：“试运行自动回滚，不写入业务数据；不计入调用日志。”及“测试历史版本不会影响当前草稿和线上版本。” 不保留“执行正式调用”、提交写入确认或其他调用发布 URL 的执行入口。
7. 现有“版本记录”快捷入口定位到这一个版本管理卡片（或统一到同一组件/状态）；不得再保留旧独立 SQL 摘要历史表形成第二套管理界面。“发布与调用”可以更名“发布与版本”。保留文档展示与复制 curl 等只读功能。
8. 恢复为草稿复用既有 rollback：覆盖当前草稿、重置未测、线上不变。保留现有单次确认和未保存保护，恢复后刷新detail+versions，避免跨路由旧响应覆盖。
9. 版本选择、路由切换、恢复及异步返回用 session/request sequence 防止旧结果出现在新版本；版本测试结果不能灌入工作台的 current testStatus/resultStamp/发布资格。

## 冻结 HTTP 契约

所有路径均是管理接口，legacy/Boot 两套入口一致，不属于发布地址路由、不写正式调用日志。

### A. GET /api/apps/{appId}/endpoints/{endpointId}/revisions/{revisionId}

只读取保存历史或当前 publishedSnapshot；不能为尚无快照的当前草稿临时构造可测试历史。未知/跨接口/已删除修订返回404。既有旧历史仍可读取。

返回 JSON（字段名冻结）：

```json
{
  "revisionId":"UUID", "revisionNumber":8,
  "published":true, "currentDraft":false,
  "mode":"script", "method":"POST", "path":"/staff",
  "pathMode":"prefixed", "successHttpStatus":200,
  "requestPath":"/api/open/staff_query/staff",
  "contentType":"application/json",
  "datasourceId":"UUID", "datasourceName":"本机演示库",
  "jsonExample":"{...}", "params":[],
  "responseEncoding":"legacy", "responseShape":"rows",
  "responseTemplate":"", "successCode":"0000", "successMessage":"成功",
  "failureCode":"9999", "failureMessage":"失败"
}
```

- revisionNumber 可缺省/null（旧格式）；不伪造序号。createdAt/publishedAt 可选，仅实际存有时返回。method/pathMode/successHttpStatus 均取所选快照；requestPath 用所属app当前code按现有政策计算。
- datasourceName 优先冻结来源中的名字，其次现有 source。DTO 不包含 sql、workflow SQL正文、frozenSource、口令/密文/凭证、testInput 或整个Endpoint envelope。
- published 标识当前线上版本；currentDraft可沿用真实匹配标识，但不代表可变草稿可测试。只要该id有保留快照，API读取的是快照。

### B. POST /api/apps/{appId}/endpoints/{endpointId}/revisions/{revisionId}/test

请求：`{"payload":{},"headers":{},"query":{}}`。只接受对象；payload省略默认{}，headers/query省略默认{}。输入类型非法返回400。不得允许客户端覆盖sql、params、method、datasourceId、配置限制或响应模板；额外配置字段应拒绝或忽略，不能执行它们。

响应使用当前 ScriptTestResult 的结果结构，并增加/保留 revisionId、revisionNumber、draft:true、source:"revision_test"。管理 HTTP 成功返回200，实际接口响应在 responsePreview.status/body 中；验证/执行失败沿用现有错误结构。

- 后端用真实endpoint所属历史/发布快照执行；脚本与工作流均支持，优先冻结来源和冻结workflow/SQL资产引用，旧无冻结信息兼容现有来源。
- 强制测试事务自动回滚。INSERT/UPDATE/DELETE都不能留业务行改变；未知/回滚失败诚实返回unknown/实际事务状态，不能谎称成功回滚。
- 不调用 openInvoke/openHttp 或发布URL来实现，不引入“X-Skip-Log”之类任何外部调用可伪造的日志绕过标记。
- 不修改endpoint当前revisionId/revisionNumber/rowVersion、testStatus、testedRevisionId、testedSourceVersion、lastTest、testInput、published字段/快照/路由和历史。不增加配置快照，即使所选id与当前草稿/线上相同也不能更新发布测试资格。
- 不能调用普通testEndpoint后通过补写还原草稿来模拟只读测试。可复用执行器，隔离捕获配置/来源，再放开元数据锁执行，避免长期SQL阻塞元数据。
- 工作台测试已经是内部测试，仍不记调用日志；正式发布URL的成功/失败请求仍照常记录，不按IP/Referer/浏览器/“谁调用”过滤。
- 版本详情/测试/刷新不依赖临时回退或复制草稿。内部测试结果可以返回requestId便于定位，但不写调用日志模块。无需新DB迁移。

## 任务 1：Grok 后端

**Files:** Platform.java、ContractServer.java、AdminCompatController.java；必要执行器小范围复用；新增版本只读测试/双入口/隔离PG回归。不改前端、已部署迁移、脚本。

- [ ] 先新增失败测试：所选版本只读详情、当前无快照草稿404、跨接口修订404、参数对象校验及不能覆盖SQL/来源。
- [ ] 用新增内部方法执行冻结配置并自动回滚；对脚本/工作流分别验证结果正确，测试旧版本与当前草稿SQL不同也不修改任何草稿/线上/测试资格。
- [ ] 隔离PG写入试运行后表内容不变；正式调用同地址按现有策略写入/记日志。统计调用日志与ly_endpoint_revision/草稿状态行：内部测试均不增长。
- [ ] 新增两套HTTP入口端到端覆盖、数据源变更后的冻结来源、SQL资产冻结、错误响应/回滚失败、并发期间改草稿或发布/路由变化的只读测试身份。
- [ ] 复制当前server/pom.xml+src至自己的/tmp构建目录，执行全量 Maven clean test（基线149项）。命令：`LC_ALL=C LINGYE_PG_BIN=/opt/homebrew/opt/postgresql@16/bin /Users/yangyikang/tools/apache-maven-3.9.9/bin/mvn -q -f <临时构建目录>/pom.xml clean test`。
- [ ] 写回执 `docs/改造/2026-10-14-版本内部试运行-Grok后端回执.md`：改动、API字段、红绿测试、真实测试数量、限制；不得称为Codex验收。

## 任务 2：Antigravity 前端

**Files:** EditorView.vue、api/client.ts及tests、types.ts；允许拆出RevisionTrialPanel.vue/版本状态helper和聚焦tests。复用CodeEditor、JsonConfigEditor、既有样式。禁止修改server/、ParameterPanel.vue、脚本及旧回执。

- [ ] 先看效果图与冻结契约，新增详情/测试API客户端函数及DTO、严格错误处理。新接口如返回404，不fallback到invokeOpen、testEndpoint、rollback或虚构成功；显示“版本试运行接口暂不可用”，Grok并行实现后联调。
- [ ] 替换正式调用卡片为版本列表+摘要+输入/结果；完全移除该区SQL预览。消除EditorView中正式发布URL调用入口（api.invokeOpen仍可为其他模块保留兼容函数）。
- [ ] 实现默认选择、空态/错误/加载状态、示例按所选版本填充。允许版本号间隔，日期只显示后端有的真实值。读取版本详情不触发任何草稿保存/恢复。
- [ ] 前端按来源显示试运行，保留工作台当前草稿发布门禁；历史试运行成功不能激活发布按钮。恢复为草稿按原逻辑刷新且重置未测。
- [ ] 版本切换和路由变化的迟到详情/测试结果不得覆盖当前页面；使用真正行为测试，不写只镜像文案的脆弱测试。明确覆写Query/headers JSON解析、0ms、unknown和错误状态。
- [ ] 运行npm --prefix frontend test / npm --prefix frontend run build（基线300项），写回执 `docs/设计/2026-10-14-版本管理与测试-Antigravity前端回执.md`，列实际结果和后端待联调项。

## 任务 3：Codex 独立验收（实现回执后）

- [ ] 冻结源码比对两侧改动，独立全量测试/构建，检查ParameterPanel保留。
- [ ] 隔离PG+真实双HTTP验证历史配置准确执行、自动回滚、不增加调用日志/配置快照、不改变草稿/发布证明、外部正式调用仍记录。
- [ ] 浏览器按效果图验证下半区无SQL预览、版本选择/输入/结果、恢复及跨版本/跨路由异步保护、内部测试成功不解锁发布。
- [ ] 保存验收结果与证据，清理自己的临时PG/Java/Vite/浏览器/屏幕服务。实现者不自行部署，Codex在本轮验收后报告实际状态。
