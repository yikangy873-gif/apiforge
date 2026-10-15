# Antigravity 前端回执

状态：Task 2 前端实现与自测全部完成。这不是 Codex 验收通过，计划 Task 3 A01–A15 留待 Codex 独立验收。

严格遵循协作与实施约束：
- 只负责 `frontend/` 与前端回执，没有修改任何 `server/` 代码或覆盖对方改动；
- 没有重置或覆盖工作区现有改动；
- 没有切换 Git 分支，没有提交 Git（保留未暂存状态供 Codex 审查）；
- 没有重启现有服务，没有对真实业务接口进行点击测试、正式调用、发布或修改业务数据库；
- 仅使用前端独立单元与集成测试。

---

## 1. 实际改动文件

### 新增文件
1. `frontend/src/revisionNumber.ts`：集中管理正安全整数版本号校验 `validRevisionNumber` 与格式化 `revisionVersion` 函数。
2. `frontend/src/revisionNumber.test.ts`：版本号正整数严格校验、缺失编号诚实展示、草稿v3/测试v2/线上v1三状态样本、发布回执合并与老响应兼容、异步试调用目标版本捕获等 13 项单元与集成测试。

### 修改文件
1. `frontend/src/types.ts`：
   - 为 `EndpointSummary`、`Endpoint`、`RealScriptTest`、`PublishResult`、`RevisionSummary`、`RollbackResult` 补齐可选字段 `revisionNumber?: number | null`、`testedRevisionNumber?: number | null`、`publishedRevisionNumber?: number | null`、`rolledBackFromRevisionNumber?: number | null`。
   - 保持 UUID 字段（`revisionId`、`testedRevisionId`、`publishedRevisionId`）不可变身份与并发控制语义。
2. `frontend/src/publishedContract.ts`：
   - `PublishedContract` 接口新增 `revisionNumber?: number | null`。
3. `frontend/src/publishedState.ts`：
   - `InvocationSnapshot` 与 `captureInvocation` 捕获 `revisionNumber`，保证异步试调用返回后不会被后续线上状态刷新错标版本。
   - `applyPublishReceiptToState` 合并发布回执中的 `publishedRevisionNumber`，老响应缺编号时保持 `null` 不猜号。
   - `reconcileDraftBaseline`、`evaluateOnlineSyncStatus`、`PublishCoordinator` 错误与未确认提示全线接入 `revisionVersion`，不再将短 UUID 当作版本展示。
   - `configOf`、配置指纹（`endpointStamp` / `executionStamp`）完全不包含版本号，保障指纹语义纯净。
4. `frontend/src/api/client.ts`：
   - 引入 `validRevisionNumber`。
   - `asScriptTest` 解析 `revisionNumber` 和 `testedRevisionNumber`，非正安全整数安全丢弃为 `undefined`。
   - `normalizePublishResult` 解析 `revisionNumber` 与 `publishedRevisionNumber` 并合并至 `publishedContract`。
   - 增加 `normalizeEndpoint`、`normalizeEndpointSummary`、`normalizeRevisionSummary`，将各接口响应中的版本号字段清洗为合法正整数或 `null`，老旧响应缺失时诚实返回空，绝不使用 `rowVersion` 猜测。
5. `frontend/src/views/EditorView.vue`：
   - 移除短 UUID（`shortId`）作为版本号的所有 7 处展示逻辑，全量替换为 `revisionVersion`：
     1. **发布版本管理三栏**：草稿 `v${revisionNumber}`（未保存显示为“尚未保存”）、最近测试 `v${testedRevisionNumber}`（未测试显示为“尚未测试”）、线上运行 `v${publishedRevisionNumber}`（未发布显示为“未发布”），并在 `code` 的 `title` 属性中保留完整 UUID 供诊断；
     2. **发布未确认与冲突提示**：展示目标版本号 `v${targetRevisionNumber}`，缺号时展示“版本号待同步”；
     3. **正式调用测试说明**：显示线上正式版本号 `v${publishedContract.revisionNumber}`；
     4. **正式调用结果徽标**：显示发起调用时捕获的版本号 `v${invokeRevisionNumber}`；
     5. **版本历史与快照表格**：表头为“版本号”，单元格展示 `v${r.revisionNumber}`，草稿行在未保存时标记 `(未保存)`；
     6. **接口文档与契约徽标**：`docVersionPill` 计算属性，草稿态展示当前/已保存草稿版本号并区分未保存修改，发布态展示发布快照版本号；
     7. **回退成功提示**：回退新草稿展示新版本号提示。
6. `frontend/src/api/client.test.ts`：
   - 新增 3 项测试：`asScriptTest` 解析非法/合法版本号、`normalizePublishResult` 编号合并与老响应兼容、`normalizeEndpoint`/`summary`/`revisions` 编号清洗。
7. `frontend/src/publishedState.test.ts`：
   - 保持 26 项原有发布协调与竞态回归测试全部通过。

---

## 2. 红绿测试证据（先写失败测试）

### 红灯阶段 (RED)
在创建 `frontend/src/revisionNumber.ts` 前先创建 `frontend/src/revisionNumber.test.ts` 执行：
```sh
npm --prefix frontend test
```
**失败证据：**
```
FAIL  src/revisionNumber.test.ts [ src/revisionNumber.test.ts ]
Error: Cannot find module './revisionNumber' imported from '.../src/revisionNumber.test.ts'
Test Files  1 failed | 15 passed (16)
Tests       215 passed (215)
```
随后创建 `revisionNumber.ts` 基础骨架，`applyPublishReceiptToState` 与 `captureInvocation` 的集成断言按预期失败：
```
FAIL  frontend/src/revisionNumber.test.ts > revisionNumber > Publish receipt and legacy response compatibility > applies publishedRevisionNumber from publish receipt
AssertionError: expected null to be 2 // Object.is equality
- Expected: 2
+ Received: null

FAIL  frontend/src/revisionNumber.test.ts > revisionNumber > Asynchronous invocation captures target revisionNumber > captures revisionNumber at invocation time and does not overwrite with subsequent online changes
AssertionError: expected undefined to be 1 // Object.is equality
- Expected: 1
+ Received: undefined
```

### 绿灯阶段 (GREEN)
完成 `publishedState.ts`、`types.ts`、`api/client.ts` 及 `EditorView.vue` 贯通后执行：
```sh
npm --prefix frontend test
```
**通过证据：**
```
✓ src/revisionNumber.test.ts (13 tests)
✓ src/api/client.test.ts (8 tests)
✓ src/publishedState.test.ts (26 tests)
...
Test Files  16 passed (16)
Tests       231 passed (231)
```

---

## 3. 测试命令与执行结果

### 1) 前端单元与集成测试
```sh
npm --prefix frontend test
```
- 退出码：`0`
- 测试文件：16 个全部通过（0 失败，0 跳过）
- 测试用例：**231 passed**（基线 215 项 + 本次新增 16 项）
- 失败：`0`
- 跳过：`0`

### 2) 前端构建与类型检查
```sh
npm --prefix frontend run build
```
- 包含命令：`vue-tsc --noEmit && vite build`
- 退出码：`0`
- TypeScript 类型检查：全部通过无报错
- Vite 构建产物生成：`dist/index.html`、`dist/assets/index-*.css`、`dist/assets/index-*.js` 成功生成

---

## 4. 关键契约与边界自查

1. **编号展示与回退**：
   - 界面上不再出现将短 UUID 截断（如 `ca6d721f`）当作版本号的情况。
   - 所有接口修订均展示为服务端分配的 `v1`、`v2` 等；旧响应无编号时诚实显示 `版本号待同步`；未保存草稿沿用最近已保存编号并显式标注未保存状态。
   - 历史回退和发布依然通过 UUID 进行服务端请求，前端无伪造或使用 `rowVersion` 自行猜测编号的逻辑。
2. **异步调用快照隔离**：
   - 在用户发起“正式调用测试”时，`captureInvocation` 完整捕获当时的目标 UUID 与编号 `revisionNumber`；即使网络请求返回耗时期间线上被其他操作更新或重新拉取了新详情，调用响应报文上方的版本徽标仍准确锚定发起时的目标编号。
3. **老数据与老响应兼容**：
   - 当后端返回缺少 `revisionNumber` 字段的数据时，前端所有 normalizer 安全回退为 `null` / `undefined`，`revisionVersion` 格式化为 `版本号待同步`，不产生运行时异常。

---

## 5. 遗留项

- Task 3 Codex 独立验收（A01–A15）需由 Codex 执行全量端到端验收与浏览器隔离测试。
- 本地开发服务及 LaunchAgent 的升级生效由 Codex 在验收通过后统一执行。
