# 测试工作台请求值保存：Antigravity 前端回执

日期：2026-10-13

负责角色：Antigravity 前端

对接文档：`docs/设计/2026-10-13-测试工作台请求值保存-Antigravity前端对接.md`

实施计划：`docs/superpowers/plans/2026-10-13-test-input-persistence.md`

后端验收参考：`docs/改造/2026-10-13-测试工作台请求值保存验收.md`

---

## 1. 任务完成概述

已完成“测试工作台请求参数保存后重新打开丢失”的前端修复与发布模块小问题治理：
1. **类型与元数据**：在 `types.ts` 中声明 `EndpointTestInput`，并在 `Endpoint` 与 `EndpointInput` 中增加 `testInput?: EndpointTestInput | null` 契约字段。
2. **纯逻辑模块与基线隔离 (`testInput.ts`)**：
   - `restoreTestInput`：优先从 `ep.testInput` 精确恢复 payload/headers/query（保持 `{}`、`false`、`0`、`null`、数组及嵌套结构类型）；旧数据回退 `jsonExample` 与默认空对象。
   - `captureTestInput`：捕获 `JSON.parse(testBody)` 及 headers/query 深拷贝。严格校验 JSON 格式及必须为 JSON 对象；无效语法不发保存请求并提示修正。
   - `computeTestInputStamp` / `computeCurrentTestInputStamp`：采用键排序规范化 JSON 序列化比较，纯格式化不触发未保存标记；测试输入是否未保存状态独立于 `endpointStamp` / `executionStamp`，不影响已测试修订、测试证明或发布资格。
   - `TestInputSession`：管理发送时的锁定基线与后续用户输入保护。
3. **EditorView 真实接入 (`EditorView.vue`)**：
   - 加载详情 (`fill`)：优先恢复 `testInput` 并重置基线；切换接口隔离清空未保存状态。
   - 保存 (`save`) 与保存并测试 (`saveAndRun`)：锁定当前捕获的 `testInput` 提交至后端；迟到响应只更新发送基线，绝不覆盖异步期间用户继续键入的内容。
   - 测试运行 (`runTest`)：POST `/test` 保持纯试运行执行，不自动持久化测试值。
   - 参数入口统一：JSON 模式、表单表格、导入 JSON、填入示例所有动作均汇流至 `testBody` 并在保存时持久化；手动测试值绝不污染 `form.jsonExample`。
   - 导航与更新守卫：`beforeUnload`、`onBeforeRouteLeave` 与 `onBeforeRouteUpdate` 统一接入导航守卫，未保存时弹窗确认；在组件复用路由更新场景（如接口 A 切换至 B）生效，并针对新建接口内部重定向 `skipLoadPath` 予以豁免，避免阻断正常的 `router.replace`。
4. **发布模块复审缺陷修复 (`publishedState.ts`)**：
   - **会话切换残留与 busy 状态**：`PublishCoordinator` 增加 `resetSession()`，同时重置内部 `lastSuccessReceipt`、`unconfirmedTargetRevisionId` 与外部 `refreshStateBusy`；在 `EditorView.load()` 与 `fill()` 中统一调用，防止接口切换后因上一个接口迟到的 refresh 导致新接口按钮无限期禁用。
   - **残缺/畸形快照防御**：增强 `classifyPublishReceipt` 对 `publishedContract` 的校验：严格检查 `method` 为 GET/POST、`path` 为有效字符串、`params` 为数组且 `params.every` 检查每个元素非 null 对象且 `name` 为有效字符串；缺失关键字段或含 `[null]` 的畸形回执统一判定为 `unconfirmed` 并立即释放 `busy`，不触发详情 GET，防止后续 `contractPayload` 抛异常卡死。

---

## 2. 测试与构建统计

### 自动化测试（Vitest）
- 执行命令：`npm test`
- 测试统计：**13 个测试套件，全部 172 项测试通过（0 失败，0 错误）**
  - `src/testInput.test.ts` (15 项通过)：覆盖非 null 恢复、旧数据 jsonExample 回退、明确空对象 `{}` 保持、多类型精确恢复（`false`, `0`, `null`, 数组, 嵌套对象）、无效 JSON 拦截、非法非对象 JSON 拦截、脏状态计算、保存基线更新、异步保存期间继续键入保护、不污染配置指纹/执行指纹、跨接口切换隔离。
  - `src/publishedState.test.ts` (26 项通过)：
    - Regression 10：`resetSession` 与切换期间迟到 refresh 保护；
    - Regression 11：仅含 revisionId 的残缺快照拦截为 `unconfirmed` 并释放 `busy`；
    - Regression 12：`params: [null]` 等畸形参数元素拦截为 `unconfirmed` 并释放 `busy`，不发详情 GET。
  - `src/api/client.test.ts` (4 项通过)：`getEndpoint` / `createEndpoint` / `updateEndpoint` 完整保留 `testInput` 往返测试。
  - 所有原有回归测试套件全绿。

### 生产构建与类型检查（vue-tsc & vite build）
- 执行命令：`npm run build`
- 结果：通过（`vue-tsc --noEmit` 0 错误；`vite build` 产物打包成功）。

---

## 3. 改动代码清单

| 文件 | 变更说明 |
|---|---|
| `frontend/src/types.ts` | 导出 `EndpointTestInput` 类型；在 `Endpoint` 与 `EndpointInput` 增加 `testInput?: EndpointTestInput | null` |
| `frontend/src/testInput.ts` | 新增纯模块：测试输入恢复、捕获校验、稳定序列化指纹与基线跟踪管理 |
| `frontend/src/testInput.test.ts` | 新增测试套件（15 项独立用例）：覆盖完整契约与隔离规范 |
| `frontend/src/publishedState.ts` | `PublishCoordinator` 增加 `resetSession()`；`classifyPublishReceipt` 强化契约字段完整性校验及 `params.every` 元素合法性检查 |
| `frontend/src/publishedState.test.ts` | 增加 Regression 10、Regression 11 与 Regression 12 隔离与防御测试 |
| `frontend/src/api/client.test.ts` | 增加 `testInput` 客户端往返完整性单元测试 |
| `frontend/src/views/EditorView.vue` | 接入 `testInput` 恢复与提交；维护独立的 `testInputDirty`；`fill` / `load` 调用 `resetSession()`；`save` / `saveAndRun` 发送捕获的测试输入并防御异步覆盖；共用 `confirmNavigationGuard` 接入 `onBeforeRouteLeave` 与 `onBeforeRouteUpdate`（豁免 `skipLoadPath`） |

---

## 4. 待浏览器人工验收项（联调指引）

1. **基本持久化回填（Codex 已通过）**：
   - 打开接口编辑页，在测试工作台输入 `{"staff_id":"demo-42"}`；
   - 点击“测试运行”，测试通过；
   - 点击顶部“保存”；
   - 刷新页面重新进入该接口，检查测试工作台输入依然保留。
2. **表单输入只保存不失效修订（Codex 已通过）**：
   - 表单输入 `form-43`，仅点击保存，确认原修订仍具有发布资格且线上契约不含 `testInput`。
3. **同一编辑组件内切换接口（新增验证点）**：
   - 在接口 A 输入修改测试参数后不保存，直接在左侧/地址栏切换至接口 B：
     - 触发未保存离开提示确认；
     - 若取消，停留在接口 A，输入不丢失；
     - 若确定，正常加载接口 B 并恢复接口 B 自身的测试输入。
   - 新建接口点击“保存”生成 ID 后，内部自动 `router.replace(skipLoadPath)` 不弹出离开拦截。
4. **残缺发布回执防御（新增验证点）**：
   - 模拟后端返回 `params: [null]` 等畸形参数数组的发布回执，界面平稳进入未确认状态，正确释放 `busy`，不触发控制台 unhandled error。
