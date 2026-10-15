# Antigravity 前端回执：版本管理与测试

状态：Task 2 前端实现与自测全部完成。这不是 Codex 验收通过，Task 3 验收留待 Codex 独立进行。

严格遵循协作与实施约束：
- 只修改 `frontend/` 与本前端回执，没有修改任何 `server/` 代码、`ParameterPanel.vue`、迁移脚本、历史回执或破坏既有成果；
- 保留全部既有未提交改动，没有执行 git reset / checkout / stash / commit / push；
- 没有重启或替换已有后台服务进程（PID 65693），未改动真实业务数据或元库；
- 没有启动屏幕控制或用户浏览器；
- 全部验证均基于前端独立测试套件与生产构建命令。

---

## 1. 实际完成功能

按照 `docs/superpowers/plans/2026-10-14-version-management-trials.md` 冻结契约及 `docs/设计/2026-10-14-版本管理与测试效果图.png` 设计实现：

1. **下半区重构为“版本管理与测试”卡片**：
   - 彻底移除了旧的“正式调用测试”及其调用发布 URL 的逻辑（消除 `EditorView` 中调用发布地址的执行入口，`api.invokeOpen` 仅作为底层兼容函数保留）；
   - 卡片顶部标注文案“选择一个版本，查看配置并试运行。”，配备醒目提示徽标“内部测试 · 不记调用日志”；
   - **完全删除 SQL 预览、SQL 摘要、SQL 折叠入口**，在该卡片任何位置均不展示任何 SQL 细节；
   - 底部常驻声明：“试运行自动回滚，不写入业务数据；不计入调用日志。”及“测试历史版本不会影响当前草稿和线上版本。”

2. **左侧版本列表（约 20% 宽度）**：
   - 列出当前线上版本（标“线上运行”）与保留历史快照（标“历史快照”），支持选中高亮；
   - 候选列表通过 `trialCandidates` 严格排除未发布的当前草稿（当前草稿由工作台测试保障，不作为快照试运行候选）；
   - 默认选中策略：优先默认选中线上版本，无线上版本时默认选中历史首项；
   - 时间展示：通过 `formatRevisionTime` 真实格式化（MM-DD HH:mm），后端缺失时间字段时诚实展示“—”，不伪造时间；
   - 无可用快照时提供清晰空态引导：“暂无可用快照或线上版本，请在工作台测试当前草稿后发布”。

3. **右侧配置摘要与版本试运行（约 80% 宽度）**：
   - **配置摘要**：只展示请求方法、请求路径（`requestPath` / `path`）、数据源名称（优先冻结名称，无则“—”）、成功 HTTP 状态码，并提供“恢复为草稿”按钮；
   - **版本试运行**：
     - 提供“请求体”、“请求头”、“Query参数”三个 Tab 切换；
     - “填入示例”按钮根据所选版本配置生成示例报文；
     - 左右等宽两栏布局：左侧 CodeEditor 编辑请求（支持 JSON 对象格式校验、请求头字符串值校验，防止覆盖后端保护字段），右侧深色主题 CodeEditor 展示试运行结果正文；
     - 结果状态区展示试运行结果徽标（试运行成功 / 试运行未通过 / 执行状态未知），HTTP 响应状态码及精确耗时（支持 0 ms）；
   - **恢复为草稿**：复用已有安全回滚逻辑，带危险操作提示与未保存保护，回退后重置当前草稿为未测试，线上版本保持不变，并同步刷新版本列表。

4. **只读详情与内部试运行 API 接入**：
   - 接入只读详情接口：`GET /api/apps/{appId}/endpoints/{endpointId}/revisions/{revisionId}`；
   - 接入内部试运行接口：`POST /api/apps/{appId}/endpoints/{endpointId}/revisions/{revisionId}/test`（请求体严格仅传递 `payload`、`headers`、`query` 对象，绝不客户端传递 sql/params/datasourceId 等配置覆盖项）；
   - **404 严格错误处理**：由于 Grok 后端代码已完成但尚未编译部署至当前运行进程，新接口若返回 404，严格映射为“版本试运行接口暂不可用”，**绝不 fallback 到 invokeOpen、testEndpoint、rollback 或虚构假成功**。

5. **门禁与异步时序保护**：
   - 试运行结果独立展示，不写入工作台的 `testStatus` / `testedRevisionId` / `resultStamp`，试运行成功绝不改变草稿发布测试资格；
   - 工作台当前草稿保存且测试通过仍是发布的必要前置门禁；
   - 防跨版本和跨路由旧响应覆盖：`RevisionTrialPanel` 组件内采用 `sequence` token，`EditorView` 采用 `session` token，版本快速切换或路由离开后的迟到异步响应被自动丢弃；
   - 导航优化：“发布与调用”更名为“发布与版本”；顶部导航“版本记录”快捷入口与“发布与版本”统一定位到该版本管理卡片，消除旧独立 SQL 历史第二套界面的割裂。

---

## 2. 改动文件清单

### 新增文件
1. `frontend/src/components/editor/RevisionTrialPanel.vue`：
   - 下半区“版本管理与测试”完整组件，左侧 20% 版本列表 + 右侧 80% 摘要/试运行两栏布局，完全无 SQL 展示。
2. `frontend/src/components/editor/RevisionTrialPanel.test.ts`：
   - 验证组件 SSR 渲染、非日志徽标、回滚/无副作用提示、完全排除 SQL 预览文本、空态提示及版本列表线上/历史筛选。

### 修改文件
1. `frontend/src/api/client.ts`：
   - 新增 `getRevision`（读取版本快照详情，404 转换为“版本试运行接口暂不可用”）；
   - 新增 `testRevision`（内部试运行，只传 payload/headers/query，404 转换为“版本试运行接口暂不可用”）；
   - `asScriptTest` 补齐 `durationMs`、`source`、`draft` 字段解析并完善类型。
2. `frontend/src/types.ts`：
   - 新增 `RevisionDetail`、`RevisionTestRequest` 接口定义，在 `RealScriptTest` 中包含 `durationMs`、`source`、`draft`。
3. `frontend/src/revisionState.ts`：
   - 新增 `trialCandidates`（候选版本过滤，排除未发布草稿）；
   - 新增 `defaultSelectedRevision`（默认选择规则：线上优先，无线上选首条历史）；
   - 新增 `formatRevisionTime`（真实时间格式化，缺失时间返回“—”）。
4. `frontend/src/views/EditorView.vue`：
   - 下半区嵌入 `RevisionTrialPanel` 组件；
   - 清除废弃的旧 `invoke()` 正式调用入口及相关残存引用（如 `invokeBusy`）；
   - 顶部导航第 2 步更名为“发布与版本”；
   - “版本记录”快捷按钮与 `go('versions')` 统一路由并平滑滚动至“版本管理与测试”卡片；
   - 发布成功后触发 `loadRevisions()` 实时刷新快照。
5. `frontend/src/api/client.test.ts`：
   - 新增 `getRevision` 路径与白名单字段正向校验、404 错误映射测试；
   - 新增 `testRevision` 请求格式与结果正向校验、404 错误映射测试。
6. `frontend/src/revisionState.test.ts`：
   - 新增 `trialCandidates` 筛选、`defaultSelectedRevision` 线上优先/历史备选、`formatRevisionTime` 真实时间解析等测试用例。

---

## 3. 真实测试数量与验证证据

### A. 单元测试 (`npm --prefix frontend test`)
执行全量 Vitest 测试：
```sh
npm --prefix frontend test
```
**测试输出：**
```
 RUN  v3.2.4 /Users/yangyikang/lp/lingye/frontend

 ✓ src/revisionState.test.ts (20 tests)
 ✓ src/api/client.test.ts (15 tests)
 ✓ src/testInput.test.ts (15 tests)
 ✓ src/open/call.test.ts (39 tests)
 ✓ src/editorText.test.ts (19 tests)
 ✓ src/components/editor/ResponseConfigPanel.test.ts (4 tests)
 ✓ src/components/editor/RevisionTrialPanel.test.ts (4 tests)
 ✓ src/publishedState.test.ts (26 tests)
 ✓ src/workflow.test.ts (35 tests)
 ✓ src/routeFlow.test.ts (17 tests)
 ✓ src/sql/checks.test.ts (8 tests)
 ✓ src/nestedRequestPath.test.ts (17 tests)
 ✓ src/callLogsState.test.ts (15 tests)
 ✓ src/json/params.test.ts (18 tests)
 ✓ src/endpointRoute.test.ts (16 tests)
 ✓ src/publishedContract.test.ts (12 tests)
 ✓ src/revisionNumber.test.ts (13 tests)
 ✓ src/json/requestPath.test.ts (9 tests)
 ✓ src/testResult.test.ts (5 tests)
 ✓ src/views/CallLogsView.test.ts (1 test)
 ✓ src/parameterDrafts.test.ts (1 test)
 ✓ src/flowConfig.test.ts (6 tests)

 Test Files  22 passed (22)
      Tests  315 passed (315)
   Start at  01:40:42
   Duration  1.24s
```
- 测试文件数：22 个全通过（基线 21 个，新增 1 个测试文件）；
- 测试用例数：315 项全通过（基线 300 项，新增 15 项测试），0 失败，0 错误，0 跳过。

### B. 生产构建编译 (`npm --prefix frontend run build`)
执行 TypeScript 静态类型检查与 Vite 生产构建：
```sh
npm --prefix frontend run build
```
**构建输出：**
```
> lingye-frontend@0.1.0 build
> vue-tsc --noEmit && vite build

vite v6.3.5 building for production...
✓ 1903 modules transformed.
dist/index.html                   0.41 kB │ gzip:   0.30 kB
dist/assets/index-BZWQFOKp.css  146.34 kB │ gzip:  24.32 kB
dist/assets/index-DEnNqYwc.js   685.45 kB │ gzip: 204.15 kB
✓ built in 1.70s
```
- `vue-tsc --noEmit` 零类型报错；
- Vite 生产打包成功完成。

---

## 4. 待后端联调项

Grok 后端已在代码仓库完成 Task 1 的 API 实现与隔离自测（见 `docs/改造/2026-10-14-版本内部试运行-Grok后端回执.md`），但尚未重新部署到工作区运行中的后端进程（PID 65693）。待后端进程部署上线后，需重点联调以下项目：

1. **真实 HTTP 404/200 状态联调**：
   - 当前后端进程未部署时，前端访问详情与试运行正常展示“版本试运行接口暂不可用”；
   - 部署生效后，验证两套入口（`ContractServer` / `AdminCompatController`）成功返回快照白名单详情及 200 试运行结果。
2. **只读详情白名单与路径计算联调**：
   - 验证 `requestPath` 根据当前所属应用的 `code` 动态计算正确；
   - 验证 `datasourceName` 优先返回快照冻结名称，当前元库改名不影响历史快照详情；
   - 验证详情对象绝不泄露 SQL、凭证与密码。
3. **试运行回滚与零日志联调**：
   - 在真实接口上执行含 INSERT/UPDATE/DELETE 的快照版本试运行，验证业务表行数无变化（强制事务回滚成功）；
   - 查询 `ly_call_log` 与审计表，验证试运行不产生任何调用日志行，元数据表行数不增长；
   - 验证试运行完成或失败后，当前工作台草稿配置、`testStatus`、`testedRevisionId` 及发布资格不受任何影响。
