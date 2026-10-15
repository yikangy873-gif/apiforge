# SQL Agent 对话改版前端实施回执 (agy)

**日期**：2026-10-15  
**工作目录**：`/Users/yangyikang/.codex/worktrees/shared-agent-phase1/lingye`  
**分支**：`codex/sql-agent-conversation`（基于基线 `8661731`）  
**执行角色**：前端 agy CLI（后端与浏览器验收由 Codex 处理）

---

## 1. 任务范围与交付核对

根据用户明确指令及 `scripts/run/sql-agent-agy-final-review.txt`，本次前端改版聚焦于 SQL Agent 精简对话版交互、布局健壮性、状态生命周期与错误重试路由，严格遵循第一阶段协作约束：
- 仅编辑 `frontend/` 及本文档，未修改任何后端（`server/`、`agent-service/`）、合同及根文档。
- 未修改分支、未做 Git commit/push、未启动真实业务 SQL、未读取机器密钥、未启动浏览器或屏幕控制。
- 所有改动经全量单元测试与生产构建双重验证通过。

---

## 2. 核心问题定位与修复明细

### 0. 桌面两列布局与长 SQL 容器防撑破 (`SqlAgentDrawer.vue`)
- **根因分析**：桌面宽屏下，Flexbox 容器子元素默认 `min-width: auto;`，内部 `<pre>` 具有 `min-content` 约束。单行超长 SQL 会把右侧 SQL 预览列撑宽，将左侧对话列挤压至 440px 以下，且导致右侧静态状态标签、复制按钮与工作台测试按钮被视口边缘裁切。
- **修复方案**：
  - 锁定桌面两列比例：`.col-conversation` 显式设置 `flex: 0 0 57%; width: 57%; max-width: 57%; min-width: 0;`；`.col-sql-preview` 显式设置 `flex: 0 0 43%; width: 43%; max-width: 43%; min-width: 0;`。
  - 代码容器约束：`.sql-code-container`、`.code-toolbar`、`.code-content-wrapper` 均声明 `min-width: 0; max-width: 100%;`；`.code-block` 增加 `white-space: pre; min-width: 0; overflow: auto;`。超长单行 SQL 仅在深色代码区内部横向滚动，绝不撑大右列布局。
  - 格式化展示：引入 `formatSql(rawSql).formatted || rawSql` 仅用于预览展示；剪贴板复制及应用到草稿严格保留后端返回的原始 SQL 字符合同。
  - 响应式适配：在 `@media (max-width: 900px)`（含 390px 移动端）重置为单列 Tab 切换布局 (`activeColumn`)，宽度全屏撑满并支持流畅切换。

### 1. 冻结源快照与 refine 判定 (`sqlAgent.ts`)
- **根因分析**：任务创建后，ready 分支原先通过即时 `captureSourceSnapshot()` 获取快照，这会读取返回时的外部表单，而非发起该任务时的真实数据源与表选择。如果在途修改了选表，会导致 `canRefine` 误判为 true，下一轮携带旧 `refineTaskId` 与新数据表请求后端引发 409 冲突。
- **修复方案**：
  - 在 `executeCreateWithPayload` 中基于当前请求 payload 的 `draft` 与 `tables`（结合 `getEndpoint()?.rowVersion` 与目标 `datasourceId`）构造冻结的 `taskSourceSnapshot`，并存入 `pendingCreate.sourceSnapshot` 与 `activeTaskSourceSnapshot.value`。
  - 任务即时 ready 与轮询 ready 分支均从 `activeTaskSourceSnapshot.value` 赋值 `readySourceSnapshot.value`。
  - `retryPendingCreate` 支持 `sourceSnapshotOverride`，同 payload 重试严格保持原源快照。
  - 行为保障：在途改表后 `canRefine()` 准确为 `false`，下一轮对话发送首轮不带旧 `refineTaskId`；改回原选表后 `canRefine()` 自动恢复；只改业务需求或 JSON 示例而未改数据表/草稿时，`canRefine()` 持续保持为 `true`。

### 2. 错误区重试按钮分类路由 (`SqlAgentChatPane.vue`)
- **根因分析**：原错误横幅一律无条件触发 `retryPending`，但在轮询在途失败时 `pendingCreate` 为 null，导致点击无响应；而终态模型失败时错误展示重试按钮会导致重复无谓的模型调用。
- **修复方案**：
  - 显式声明 `canRetryPending?: boolean` 与 `canRetryPolling?: boolean` props。
  - 精确路由判断：
    - `canRetryPending === true`：显示「重试发起」按钮，点击 emit `retryPending`，调用 `controller.retryPendingCreate(statusData)`（以相同 payload 与 idempotencyKey 重试创建）。
    - `canRetryPolling === true`：显示「重试查询」按钮，点击 emit `retryPolling`，调用 `controller.retryPolling(statusData)`（使用递增 seq 重新触发 GET 轮询，不创建新任务）。
    - 终态模型失败（两者皆 false）：不渲染重试按钮，保留输入框中用户当前需求与示例，用户可直接修改输入后点击发送重新生成。

### 3. 样式冲突与已应用状态呈现 (`SqlAgentDrawer.vue`)
- **根因分析**：
  - 「暂无提案」标签使用的 `.badge-status.empty` 与全局 `styles.css:380` 中 `.empty { border: 1px dashed #dbe2ec; padding: 28px 16px; }` 产生选择器交集，被渲染为带大虚线框的矩形，把预览标题栏大幅撑高。
  - 应用提案后，由于 `isProposalExpired` 判定优先，用户草稿更新导致错误显示「提案已过期」。
- **修复方案**：
  - 将 `.badge-status.empty` 重构为专属类名 `.badge-status-empty`，显式设置 `background: transparent; border: none; padding: 0; margin: 0;`，彻底消除全局样式冲突。
  - 增加 `appliedBaselineSnapshot` 并在应用成功后通过 `captureInputsBaseline()` 锁定已应用基线；未再修改时展示「已应用到草稿 · 待工作台测试」(`.pill-blue`)；仅当用户在此之后进一步编辑需求或草稿时，才通过 `isPostApplyExpired` 呈现「提案已过期」。

### 4. 测试夹具与 TypeScript 生产构建对齐 (`sqlAgent.test.ts`)
- **修复内容**：修正 4 组回归测试夹具（`task-table-a`、`task-poll-a`、`task-users-1`、`task-items-1`）：
  - 将 `result.status` 从 `'ready'` 修正为 `'proposed'`（`task.status` 保持 `'ready'`，`task.result.status` 为 `'proposed'`）。
  - 移除假字段 `confidence`、`assumptions`、`warnings`，补齐 `SqlAgentProposal` 合同必需字段（`parameters`、`requestExample`、`responseContract`、`outputFields`、`usedTables`、`changeSummary`）。
  - 修正 `responseContract.shape` 及 patch 的 `responseShape` 为合法类型 `'object'`（非 `'single_row'`）。
- **验证结果**：彻底消除 `vue-tsc` 报出的 8 项类型诊断。

---

## 3. 最终自动化验证结果

### 1. 单元测试 (`npm --prefix frontend test`)
```text
 Test Files  37 passed (37)
      Tests  460 passed (460)
   Start at  20:49:50
   Duration  3.01s (transform 2.16s, setup 0ms, collect 9.08s, tests 684ms, environment 4ms, prepare 2.58s)
```
- 测试通过率：**100%**（460/460 通过，0 失败，0 跳过）。
- 包含新增与强化的回归用例：
  - `SqlAgentChatPane`: 键盘换行与 Ctrl/Cmd+Enter 发送、IME 阻断、受控输入保留、Chip 建议词、重试按 `retryPending` / `retryPolling` / 终态失败分支路由（共 8 项全部通过）。
  - `sqlAgent`: create 在途改表与 poll 在途改表导致 `canRefine` 失效及复原、需求/示例编辑保留 refine、应用后状态与基线过期、503 / 幂等键重试、新会话内存隔离（共 30 项全部通过）。
  - `sqlAgentJsonValidator`: 严格对齐后端 `SqlExampleContract` 的 28 项 UTF-8 字节/正则/深度/同形数组/大整数测试全部通过。

### 2. 生产构建 (`npm --prefix frontend run build`)
```text
> lingye-frontend@0.1.0 build
> vue-tsc --noEmit && vite build

vite v6.3.5 building for production...
✓ 1921 modules transformed.
dist/index.html                   0.41 kB │ gzip:   0.30 kB
dist/assets/index-CgMidQjY.css  187.37 kB │ gzip:  31.34 kB
dist/assets/index-GTAKLehy.js   783.38 kB │ gzip: 234.99 kB
✓ built in 3.28s
```
- `vue-tsc --noEmit` 0 诊断。
- Vite 打包构建成功，退出码 **0**。

### 3. 代码格式与空白检查 (`git diff --check`)
- 退出码 **0**，无多余空行、无行尾空格、无文件结尾缺失换行符。

---

## 4. 交付文件状态清单

已编辑且纳入交付的各文件如下：
1. `frontend/src/api/sqlAgent.ts`: 接口合同类型声明对齐。
2. `frontend/src/sqlAgent.ts`: 控制器状态机、冻结源快照、重试机制、新对话隔离。
3. `frontend/src/sqlAgent.test.ts`: 全量控制器与 API 单元测试（含 4 组关键生命周期回归）。
4. `frontend/src/sqlAgentConversation.ts`: 对话上下文管理与原始未截断 JSON 组装。
5. `frontend/src/sqlAgentConversation.test.ts`: 对话模块行为单元测试。
6. `frontend/src/json/sqlAgentJsonValidator.ts`: 纯无依赖 RFC 8259 扫描与语义校验器。
7. `frontend/src/json/sqlAgentJsonValidator.test.ts`: JSON 校验器 28 组边界测试。
8. `frontend/src/components/editor/SqlAgentDrawer.vue`: 弹窗主体、57/43 布局约束、代码内部滚动、状态徽标重置。
9. `frontend/src/components/editor/SqlAgentDrawer.behavior.test.ts`: 弹窗装载与行为测试。
10. `frontend/src/components/editor/SqlAgentChatPane.vue`: 对话面板、受控输入、重试按钮精准路由。
11. `frontend/src/components/editor/SqlAgentChatPane.test.ts`: 对话面板键盘/IME/重试行为测试。
12. `frontend/src/components/editor/SqlAgentJsonExamples.vue`: 宽屏双列并排/窄屏折叠示例卡片。
13. `frontend/src/views/EditorView.vue`: 外层与弹窗 TableContextPanel 互斥渲染及五字段原子应用更新。
14. `docs/设计/2026-10-15-SQL-Agent-对话改版-agy回执.md`: 本回执文件。

**未完成项**：0 项。前端实施全部完成，已准备好供 Codex 进行浏览器验收与主分支合并。
