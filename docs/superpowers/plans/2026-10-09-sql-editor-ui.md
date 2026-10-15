# SQL 配置界面 Implementation Plan

> 2026-10-15 状态核对：已实现，原布局后经工作台与 Agent 界面迭代；下方未勾选和“无 Git”是历史状态。 证据与待办见 [计划索引](../../计划索引.md)，当前入口见 [项目现状](../../项目现状.md)。正文保留历史设计与检查项；旧暂停、禁止提交/重启等阶段限制按根 [AGENTS.md](../../../AGENTS.md) 的后续授权处理。

> **For agentic workers:** Execute inline in this session. Preserve the existing service contract and all save, test, publish, rollback and invocation behavior.

**Goal:** 按用户参考图调整 SQL 配置界面，形成左侧设计、右侧在线测试的浅蓝色工作台。

**Architecture:** 重排 EditorView 的展示层，复用现有请求与校验逻辑。独立 CodeEditor 和 UiIcon 负责代码展示和图标；使用局部样式控制编辑区，并统一应用外框。

**Tech Stack:** Vue 3、TypeScript、CSS、Vite、Vitest。

- [ ] 调整 `frontend/src/App.vue` 与 `frontend/src/styles.css`：浅色顶栏、导航图标和底部品牌区，仅保留可用入口。
- [ ] 创建 `frontend/src/components/CodeEditor.vue` 和 `UiIcon.vue`：行号、代码配色、可访问名称、原生文本编辑和滚动同步。
- [ ] 调整 `frontend/src/views/EditorView.vue`：动态标题、保存状态、页签、基础字段横排、入参与出参并排、高级设置折叠、右侧请求与结果。
- [ ] 保留正式调用、修订历史、调用记录、SQL 规范及错误提示；不添加后端不支持的可编辑字段。
- [ ] 执行 `npm test` 与 `npm run build`（工作目录 frontend）；浏览器验证现有接口、空白新建、页签和窄屏布局。

本次为展示层改动，不新增镜像实现的测试；运行现有回归测试及实际页面检查。当前目录无 Git，不创建提交。
