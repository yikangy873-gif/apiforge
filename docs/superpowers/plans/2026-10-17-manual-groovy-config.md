# 手工 Groovy 默认脚本与编辑规范实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. 前端源码和测试只由实际 agy CLI 修改，Codex 负责复核、文档与整合。

**Goal:** 新建脚本接口直接提供根对象返回脚本，并在返回脚本区提供「GROOVY 规范」编辑说明。

**Architecture:** 新草稿初始化和显式填入模板使用同一个默认脚本 `return rows.singleOrNull()`；加载已保存接口和主动清空不补写默认值。规范以返回脚本区的只读弹窗展示，复用现有视觉样式，打开与关闭不能修改配置或调用业务 SQL。

**Tech Stack:** Vue 3、TypeScript、Vitest、Vite；现有受限 Groovy 数据解释器。

---

### Task 1: 前端基线与默认模板

**Files:** `frontend/src/views/EditorView.vue`、`frontend/src/components/editor/ResponseConfigPanel.vue`、对应前端测试；允许增加一个共享默认脚本模块。

- [x] 在隔离工作树运行 `npm ci --no-audit --no-fund`，再运行 `npm test -- src/components/editor/ResponseConfigPanel.test.ts src/scriptResponse.test.ts src/publishedState.test.ts`；记录基线结果。
- [x] 实际 agy 先增加/更新行为断言并确认失败：新建脚本草稿和「填入默认脚本」为 `return rows.singleOrNull()`；已有脚本、已有空值与主动清空不会被组件挂载覆盖。
- [x] agy 实现共享默认脚本、新草稿初始化、模板按钮和占位提示；保留显式编辑时四个响应配置字段的原有规范化行为。

```groovy
return rows.singleOrNull()
```

### Task 2: GROOVY 规范按钮和完整编辑说明

**Files:** `frontend/src/components/editor/ResponseConfigPanel.vue`，可拆出 `GroovySpecificationDialog.vue` 与纯内容模块及相应测试。

- [x] agy 增加行为断言，验证规范打开/关闭不发出配置更新；按钮为 `type="button"`，对话框有语义、关闭入口、Escape 关闭与焦点恢复。
- [x] 实现「GROOVY 规范」按钮、可滚动弹窗及窄屏布局，说明 `rows` 输入、SQL 别名和大小写、`return` 为完整 HTTP 响应、手工编辑/测试/保存/发布步骤。
- [x] 提供可复制的单对象、数组、自定义字段和包装对象代码；只有显式填入默认脚本才写草稿。代码示例如下，按 SQL 实际别名替换字段：

```groovy
return rows.singleOrNull()
```

```groovy
return rows
```

```groovy
def row = rows.singleOrNull()
return row == null ? null : [staffName: row['staffName'], staffId: row['staffId']]
```

```groovy
return [code: 200, data: rows]
```

- [x] 准确说明 0 条为 null、1 条为对象、多条报错；数组 0 条为 []。列明受支持语法和集合方法、仅提供 rows、禁用任意 API/文件网络/反射、16 KiB/500ms/行数与输出预算等实际限制。

### Task 3: 验证、文档与主目录整合

**Files:** `docs/项目现状.md`、`docs/计划索引.md`、`docs/设计/2026-10-16-Groovy响应转换合同.md`、`docs/改造/2026-10-17-手工Groovy配置验收.md`。

- [x] Codex 独立运行相关前端测试、`npm run build`、`git diff --check`，并请只读审查代理核对默认值覆盖风险、说明与解释器一致性、弹窗交互。
- [x] 用本次专用临时浏览器验证新草稿默认脚本、填入/清空和规范交互；不执行、保存或发布业务 SQL。关闭本次浏览器/临时服务，核对进程身份；保留已有服务与浏览器。
- [x] 更新现状、索引、合同与本次验收，记录实际运行的检查及范围。
- [x] 核对主目录无其他修改后提交已验证变更，通过 Git 对齐主目录；本机 5173 的 Vite 读取最新源码。无需后端更新或远端推送。
