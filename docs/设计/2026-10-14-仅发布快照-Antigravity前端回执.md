# Antigravity 前端回执：仅发布成功生成版本快照

状态：Task 2 前端实现与自测全部完成。这不是 Codex 验收通过，留待 Codex 独立验收。

严格遵循协作与实施约束：
- 只负责 `frontend/` 与前端回执，没有修改任何 `server/` 代码或 `ParameterPanel.vue`，没有覆盖对方改动；
- 增量保留当前工作区所有未提交前轮改动，未执行 `git reset`、`git stash`、`git checkout` 恢复快照；
- 没有切换 Git 分支，没有执行 `git commit` 或 `git push`（保持未暂存状态供 Codex 独立审查与验收）；
- 没有重启现有服务，没有连接或迁移真实业务数据库/元数据库；
- 行为逻辑变化坚持 TDD，先写失败测试并验证红灯，实现后达成全量绿灯；
- 严格遵循冻结契约：不伪造后端历史数据、不本地补版本号、不把草稿渲染成历史快照。

---

## 1. 实际改动文件

### 新增文件
1. `frontend/src/revisionState.ts`：
   - 定义冻结契约文案常量：
     - `REVISION_HISTORY_DESC = '仅发布成功时生成版本快照；保存只更新当前草稿。已有历史记录保留，支持一键安全回退'`（契约 9、10）；
     - `ROLLBACK_CONFIRM_PROMPT = '将覆盖当前草稿，需重新测试后发布；线上版本不变'`（契约 9）；
     - `LEGACY_HISTORY_NOTICE = '已有历史记录保留'`（契约 10）。
   - 实现 `isDraftRevision`：严谨识别当前草稿（显式 `currentDraft: true` 或 `revisionId === currentEndpointRevisionId`）。
   - 实现 `canRollbackRevision`：严密落实契约 5 门禁，当前工作草稿不可回退（防范以任意当前草稿 revisionId 制造“历史回退”）；历史快照与非当前草稿的线上快照保留安全回退入口。
   - 实现 `classifyRevisionRow`：细分当前草稿（`draft`）、线上运行（`published`）、历史快照（`history`）标签元数据。当前草稿无论是否与线上同 revisionId，均明确为草稿态，绝不渲染为历史快照。
   - 实现 `reconcileAuthoritativeRevisions`：严格以服务端返回的列表为权威真源，保存后刷新绝不在本地追加或伪造草稿充当历史条目（契约 1、4、8）。
   - 实现 `isDangerConfirmMessage` 与 `confirmButtonText`：智能识别回退提示及覆盖草稿警告，自动匹配“确认回退”按钮文案与高风险警示样式。
2. `frontend/src/revisionState.test.ts`：
   - 包含契约文案严格校验、当前草稿判定、禁止回退当前草稿、允许回退历史快照与线上快照、空修订校验、草稿/线上/历史三态行分类、权威列表不本地追加假历史、确认弹窗危险性与按钮文案匹配等 13 项单元与行为测试。

### 修改文件
1. `frontend/src/views/EditorView.vue`：
   - **文案与描述**：
     - 版本历史卡片副标题更新为 `{{ REVISION_HISTORY_DESC }}`（“仅发布成功时生成版本快照；保存只更新当前草稿。已有历史记录保留，支持一键安全回退”）；
     - 回退确认弹窗提示统一接入 `ROLLBACK_CONFIRM_PROMPT`（“将覆盖当前草稿，需重新测试后发布；线上版本不变”）；
     - 历史快照标签添加 `title="{{ LEGACY_HISTORY_NOTICE }}"` 辅助说明。
   - **区分草稿与历史**：
     - 版本表格行依据 `isDraftRevision(r, endpoint?.revisionId)` 标记草稿行；
     - 状态列当前草稿显示 `● 当前草稿`（含未保存标记及非历史快照说明），不可变历史显示 `历史快照`，线上运行显示 `● 线上运行`；
     - 操作列依据 `canRollbackRevision(r, endpoint?.revisionId)` 渲染：当前工作副本显示 `当前草稿` 文本标签，不可回退；历史快照与线上快照显示 `回退为新草稿` 按钮。
   - **回退与刷新逻辑**：
     - `rollback(id)` 函数内首行增加防御检查，禁止对当前草稿 revisionId 触发回退；
     - 回退确认后，先调用 `api.rollbackEndpoint`，随后主动刷新 `api.getEndpoint`（详情）与 `loadRevisions`（修订列表），精准展示回退后的新草稿（未测试状态）与未受影响的线上版本；
     - 保存 `persist` 在当前停留在 `section === 'versions'` 时主动触发 `loadRevisions()`，由权威接口获取最新列表，绝不本地追加旧草稿。
   - **确认弹窗接入**：
     - `confirmIsDanger` 与 `confirmOkText` 接入 `isDangerConfirmMessage` 与 `confirmButtonText`，回退确认弹窗确定按钮显示为醒目的红色“确认回退”。

---

## 2. 红绿测试证据（先写失败测试）

### 红灯阶段 (RED)
在创建 `frontend/src/revisionState.ts` 前，先创建 `frontend/src/revisionState.test.ts` 执行 `npm --prefix frontend test`：
```sh
npm --prefix frontend test
```
**失败证据：**
```
FAIL  src/revisionState.test.ts [ src/revisionState.test.ts ]
Error: Cannot find module './revisionState' imported from '/Users/yangyikang/lp/lingye/frontend/src/revisionState.test.ts'
 ❯ src/revisionState.test.ts:2:1
      1| import { describe, expect, it } from 'vitest'
      2| import {
       | ^
      3|   REVISION_HISTORY_DESC,
      4|   ROLLBACK_CONFIRM_PROMPT,

Test Files  1 failed | 20 passed (21)
Tests       287 passed (287)
```

### 绿灯阶段 (GREEN)
完成 `revisionState.ts` 实现及 `EditorView.vue` 联调后执行：
```sh
npm --prefix frontend test
```
**通过证据：**
```
 ✓ src/revisionState.test.ts (13 tests) 4ms
 ✓ src/api/client.test.ts (11 tests) 11ms
 ✓ src/open/call.test.ts (39 tests) 10ms
 ✓ src/workflow.test.ts (35 tests) 9ms
 ✓ src/publishedState.test.ts (26 tests) 8ms
 ✓ src/revisionNumber.test.ts (13 tests) 7ms
 ...
 Test Files  21 passed (21)
      Tests  300 passed (300)
   Start at  14:10:59
   Duration  1.49s
```

---

## 3. 测试命令与执行结果

### 1) 前端单元与集成测试
```sh
npm --prefix frontend test
```
- 退出码：`0`
- 测试文件：21 个全部通过（0 失败，0 跳过）
- 测试用例：**300 passed**（基线 287 项 + 本次新增 13 项）
- 耗时：`1.49s`

### 2) 前端构建与类型检查
```sh
npm --prefix frontend run build
```
- 包含命令：`vue-tsc --noEmit && vite build`
- 退出码：`0`
- TypeScript 类型检查：全部通过，无类型报错
- Vite 构建产物生成：`dist/index.html`、`dist/assets/index-*.css`、`dist/assets/index-*.js` 成功生成

---

## 4. 关键契约与边界自查

1. **草稿与快照彻底解耦（契约 1 & 4 & 9）**：
   - 界面上当前草稿始终展示为“● 当前草稿”，绝不渲染为“历史快照”。
   - 卡片说明文案与契约 9 完全一致：“仅发布成功时生成版本快照；保存只更新当前草稿。已有历史记录保留，支持一键安全回退”。
   - 无论用户编辑、保存还是测试草稿，修订列表均以服务端数据为准，前端无任何在保存后本地向 `revisions` 列表追加伪造快照的逻辑。
2. **回退资格与门禁（契约 5）**：
   - 界面表格中，当前工作草稿行（无论是否已发布）操作栏均显示为“当前草稿”，回退按钮不可见；
   - `rollback` 函数增加了显式防御判定：若传入目标等于当前工作草稿的 `revisionId`，直接拒绝执行；
   - 历史快照（含旧格式历史数据）和已发布的线上快照（当草稿已改动脱钩时）完整保留“回退为新草稿”入口。
3. **回退确认与未保存保护（契约 9）**：
   - 回退弹窗严格使用提示语：“将覆盖当前草稿，需重新测试后发布；线上版本不变”。
   - 确定按钮自动识别高风险回退并显示为“确认回退”，保留单次弹窗确认机制，不增加多重繁琐步骤。
4. **回退后状态刷新与展示一致性（契约 5）**：
   - 回退成功后，先由 `fill(ep)` 刷新草稿状态，并主动刷新 `getEndpoint` 与 `loadRevisions`；
   - 草稿状态重置为未测试（`testedSaved` 为 false，主按钮变为“保存并测试”），线上版本 `publishedContract` 保持未变。
5. **旧数据兼容与版本号真实性（契约 3 & 10）**：
   - 辅助文案标明“已有历史记录保留”；
   - 版本号直接展示后端返回的 `v${revisionNumber}`，前端绝不自行推算、补充编号或以列表下标编号；
   - 未触碰 `ParameterPanel.vue`，未修改后端代码。

---

## 5. 遗留项

- Task 3 Codex 独立验收需由 Codex 独立执行全流程验收。
- 业务数据库隔离测试由 Codex 进行核验。
