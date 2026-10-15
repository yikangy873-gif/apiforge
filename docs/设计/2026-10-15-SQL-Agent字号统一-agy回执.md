# SQL Agent 弹窗字号统一与字体排版前端回执 (agy)

**日期**：2026-10-15
**工作目录**：`/Users/yangyikang/.codex/worktrees/shared-agent-phase1/lingye`
**执行角色**：前端 agy CLI（浏览器由 Codex 统一验收）
**修改范围**：仅 scoped CSS 字体排版，不修改全局根字号、浏览器缩放或组件逻辑

---

## 1. 背景与基准核对

- **现状核查**：Codex 实际 DOM 核验显示系统字体家族一致，但由于前端环境根 `rem` 为 18px，SQL Agent 弹窗内部原采用 `rem` 单位被等比放大（主标题 20.25px、空态 18px、输入 14.625px、按钮 13.5-14.625px），相比外部工作台（标题 13.5px、按钮 11.5-12px、SQL 编辑器 12px）显著偏大。
- **调整基准（以工作台紧凑排版为基准）**：
  - **主标题**：约 16px（原 1.125rem / 20.25px -> 16px）
  - **节标题 / 空态标题**：13px（原 1rem-0.875rem / 15.75-18px -> 13px）
  - **正文 / 输入**：12.5px - 13px（原 0.8125rem / 14.625px -> 12.5px，对齐工作台 12.5px 标准）
  - **按钮**：12px（原 0.75-0.8125rem / 13.5-14.625px -> 12px）
  - **次级文本 / 徽章 / 提示**：11.5px - 12px（原 0.6875-0.75rem / 12.375-13.5px -> 11.5-12px）
  - **SQL / JSON 等宽**：12px，行高 1.55（原 0.75-0.8125rem / 13.5-14.625px -> 12px）
  - **字体家族**：各根容器与表单元素明确 `font-family: inherit`，完全继承系统中文无衬线字体；等宽区域统一使用 `ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace`。

---

## 2. 修改范围与实施细节

### 2.1 `frontend/src/components/editor/SqlAgentDrawer.vue` (scoped CSS)
- **容器与字体继承**：`.sql-agent-modal` 增加 `font-family: inherit; font-size: 12.5px; color: #0f172a;`。
- **弹窗标题**：`.header-title` 设为 `font-size: 16px; font-weight: 700; line-height: 1.25;`。
- **副标题与次级信息**：`.header-subtitle`、`.model-tag`、`.context-strip`、`.alert-banner`、`.footer-tip` 统一定为 `12px`；`.muted-hint`、`.table-pill`、`.muted-note` 定为 `11.5px`。
- **按钮**：`.btn`（应用提案、前往测试）、`.btn-secondary`（关闭）、`.btn-manage-tables`、`.btn-collapse-pane`、`.console-btn-link`、`.mobile-tab` 统一定为 `12px`，并继承字体。
- **节标题**：`.pane-action-title`、`.preview-title`、`.empty-title` 定为 `13px`。
- **SQL 编辑器预览**：`.code-block` 统一设为 `font-size: 12px; line-height: 1.55;` 等宽字体；`.btn-copy` 设为 `11.5px`。

### 2.2 `frontend/src/components/editor/SqlAgentChatPane.vue` (scoped CSS)
- **根容器**：`.chat-pane-root` 显式设置 `font-family: inherit; font-size: 12.5px;`。
- **空态标题与引导**：`.empty-title` 由原先膨胀的 `1rem`（18px）调整为 `13px` 加粗节标题；`.empty-desc` 调整为 `12px`。
- **正文对话消息**：`.message-content` 设为 `font-size: 12.5px; line-height: 1.5;`；`.attachment-chip` 设为 `11.5px`；`.system-message` 设为 `12px`。
- **输入区域与操作**：
  - `.composer-textarea`（需求/多轮输入框）定为 `font-size: 12.5px; font-family: inherit; line-height: 1.5;`（原 14.625px）。
  - `.clarification-input` 定为 `font-size: 12.5px; font-family: inherit;`。
  - `.btn-send`、`.btn-primary-sm`、`.suggest-chip`、`.btn-cancel-task`、`.btn-retry`、`.chip-tool-btn`、`.tool-text-btn` 统一调整为 `12px` 并继承系统字体。
- **次级说明与标签**：`.req-toggle-btn`、`.req-details-content`、`.q-label` 设为 `12px`；`.spec-tag`、`.error-meta`、`.shortcut-tip` 设为 `11px - 11.5px`。

### 2.3 `frontend/src/components/editor/SqlAgentJsonExamples.vue` (scoped CSS)
- **卡片节标题**：`.card-title` 统一调整为 `13px`。
- **JSON 代码输入框**：`.json-textarea` 设为 `font-size: 12px; line-height: 1.55;` 等宽代码字体（原 13.5px 缩小至与工作台 SQL 严格等宽）。
- **操作与次级**：`.text-btn` 定为 `12px`，`.status-badge` 设为 `11.5px`，`.error-msg` 设为 `12px`。

### 2.4 `TableContextPanel.vue` 核验
- 核查 `TableContextPanel.vue` 内部样式与 `#sql-agent-table-context` 专属规则。
- 确认该组件原生全部基于 `px`（正文 10.5-12px、标题 11-12px、代码 10-12px），与外部工作台面板完全一致，无需改动，保持工作台原面板完整性。

---

## 3. 约束与边界保证

1. **只动 scoped CSS**：严格未改动 `<script>` 或业务逻辑，未修改全局 `styles.css` 根字号或页面缩放。
2. **保护他人并发任务**：完整保留所有未提交功能修改（包括草稿 UUID、未保存直接生成、测试禁用提示等），未覆盖 Drawer 的脚本和提示文字。
3. **验证结果**：
   - 运行 `npm run build`（`vue-tsc --noEmit && vite build`）：**编译一次性成功通过**（0 错误，耗时 2.24s）。
   - 全局搜索三个组件的 scoped 样式，已无任何 CSS `rem` 剩余。
4. **协作纪律**：未启动任何自动化浏览器（等待 Codex 统一验收），未进行 git commit。
