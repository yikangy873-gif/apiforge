# Antigravity 前端回执

状态：前端针对 Codex 代码审查发现的计划缺项及 `conflicts` 业务键保留缺陷已完成精确修复并通过全部测试与构建（215 项全量通过）。本回执为纯函数与组件集成测试证据，不是真实浏览器端到端验收通过；真实浏览器联调与最终端到端验收由 Codex 独立接手。

## 1. Codex 审查意见修复项与实现清单

### 1.1 导入预览支持候选 SQL 参数名独立编辑（缺项 1）
- **问题**：`ParameterPanel` 与 `TestPayloadPanel` 导入时对 `data.state` 与 `filter.state` 仅提示修改 JSON 键名或关闭展开，未让用户为重名叶子字段分别指定 SQL 参数名。
- **修复**：
  - 在 `frontend/src/json/params.ts` 抽象公共复用逻辑：
    - `validateCandidateNames(candidates)`：校验候选参数 SQL 名称合法性（`/^[A-Za-z_][A-Za-z0-9_]{0,62}$/`）与候选集内部唯一性；
    - `applyCandidateCustomNames(candidates, customNames)` 与 `candidateKey(param, index)`：将用户在预览表格中自定义的名称应用到候选参数行，保留原始 `requestPath`；
    - `paramImportPreview` 联动：根据当前候选参数名动态判定冲突，在用户修正重名后状态即时转为 `new`/`path_update`。
  - 在 `frontend/src/components/editor/ParameterPanel.vue` 与 `TestPayloadPanel.vue`：
    - 导入模态窗的预览表格在「SQL 参数名」列提供行内编辑输入框；
    - 存在重名或非法标识符时，在预览表上方展示明确错误提示，并禁用导入按钮；
    - 用户为各行指定唯一合法名称（如 `data_state`、`filter_state`）后，错误自动消除，导入按钮激活；
    - 点击「应用合并」/「格式化生成」时，按自定义 SQL 名称及保留的原请求路径应用；
    - 点击「取消」或关闭模态窗时重置 `customNames` 草稿，不修改任何参数配置与测试报文。
  - `frontend/src/workflow.ts` 的 `applyExampleImport` 扩展支持 `options.customParams`，确保报文深度合并与参数合并链路完整复用。

### 1.2 填示例与发布示例链路暴露父节点/重叠结构冲突（缺项 2）
- **问题**：`workflow.ts` `fillExampleValues` 与 `publishedContract.ts` `contractPayload` 忽略了 `setPathValue` 返回的冲突错误；`buildExamplePayload` 虽有 `conflicts` 但未被实际入口使用；`samplePathConflicts` 仅检查静态 `jsonExample`，未考虑逐个 `exampleValue` 生成后的结构冲突。
- **修复**：
  - `frontend/src/publishedContract.ts`：
    - `samplePathConflicts(contract)` 改为在解析 `jsonExample` 后，调用 `buildExamplePayload(contract.params, sample)` 模拟逐个示例值写入过程，收集所有父节点标量/数组与子路径重叠冲突，并按参数去重；
    - `contractPayload(contract)` 内部改用 `buildExamplePayload` 构建示例 Payload。
  - `frontend/src/workflow.ts`：
    - 早期方案曾尝试在返回 payload 上使用 `Object.defineProperty` 挂载不可枚举 `conflicts`，但会覆盖业务自身的 `conflicts` 属性；现已彻底重构为独立函数 `fillExampleResult` 返回 `{ payload, conflicts }`（见 1.5 节）。
  - `frontend/src/components/editor/TestPayloadPanel.vue`：
    - 「填入示例」按钮调用 `fillExampleResult`，捕获 `conflicts`，并在遇到父节点冲突时将具体冲突文案写入 `structureConflict`，展示给用户，杜绝静默输出缺字段报文。
  - `frontend/src/views/EditorView.vue`：
    - 「正式调用测试」卡片引入 `publishedConflicts = computed(() => samplePathConflicts(publishedContract.value))`，在请求体上方显示发布示例冲突警告横条；
    - 「填入发布示例」按钮点击时调用 `fillPublishedExample()`，如有冲突在通知横幅与提示中明确显示。

### 1.3 表单模式写入/省略重叠路径防护（缺项 3）
- **问题**：对重叠路径（如 `data: jsonb` 与 `data.state: string`），在表单模式下将 `data` 改为 `{}`、`null` 或省略会静默破坏或删除 `data.state`。
- **修复**：
  - 在 `frontend/src/json/requestPath.ts` 新增公共校验函数 `validateFormPathWrite(targetParam, isOmit, targetValue, currentPayload, allParams)`：
    - 检查祖先参数与子参数关系：若目标参数为父级路径（如 `data`），在表单模式下执行省略、设为 null、设为非对象或未包含子字段的空对象 `{}` 时，明确识别冲突并返回阻止提示；
    - 检查子参数与父级参数关系：若当前父级参数已存在且不是对象（如已被写为数字/字符串），阻止写入并提示在 JSON 模式修正。
  - 在 `frontend/src/components/editor/TestPayloadPanel.vue`：
    - `setState`（省略、null、初始赋默认值）与 `setValue`（输入框改值）均接入 `validateFormPathWrite` 拦截；
    - 发现冲突时立即将详细错误提示赋值给 `structureConflict`，并中断操作，不触发 `outputPayload`，完整保留兄弟字段与原始 JSON；
    - JSON 模式（`<CodeEditor>`）保持完全自主，允许用户自由输入合法的原始 JSON。

### 1.4 deepMergeObjects 原型安全与自身键保持（缺项 4）
- **问题**：`workflow.ts` 中的 `deepMergeObjects` 使用 `result[key]` 读取继承属性及赋值 setter，遇到 `__proto__` 自身键时会丢失字段或改变局部对象原型。
- **修复**：
  - 在 `frontend/src/workflow.ts` 重构 `deepMergeObjects` 与内部克隆 helper：
    - 全程使用 `Object.getOwnPropertyNames` 遍历自身键，不访问继承属性；
    - 全程使用 `Object.prototype.hasOwnProperty.call` 判定自身键存在；
    - 全程使用 `Object.defineProperty(result, key, { value, enumerable: true, writable: true, configurable: true })` 写入属性，杜绝触发原型 setter 或原型链篡改；
    - 递归全过程保持一致性，深克隆内部普通对象；
  - 增加对 `__proto__`、`constructor`、`prototype` 自身键的深度合并与键值保持测试，断言 `Object.getPrototypeOf(merged) === Object.prototype`，确认绝无原型污染与属性丢失。

### 1.5 填入示例冲突元数据解耦与业务字段 conflicts 保护（最终精确修复）
- **问题**：`workflow.ts` 的 `fillExampleValues` 之前在返回 payload 上通过 `Object.defineProperty(result, "conflicts", { enumerable: false, ... })` 写入元数据。当真实请求包含合法的业务字段 `conflicts`（例如 `{ conflicts: "keep", data: {} }`）时，填入示例会覆盖并隐藏该业务字段，导致 `JSON.stringify` 丢掉该字段。
- **修复**：
  - 在 `frontend/src/workflow.ts`：
    - 新增独立结果类型 `ExampleFillResult = { payload: Record<string, unknown>; conflicts: string[] }`；
    - 新增函数 `fillExampleResult(payload, params): ExampleFillResult`，返回 `{ payload, conflicts }` 独立容器；
    - 重构 `fillExampleValues(payload, params)`：返回纯净 payload（`buildExamplePayload(params, payload).payload`），完全移除在返回 payload 上挂载 `conflicts` 属性的代码，保持零侵入与零元数据污染；
  - 在 `frontend/src/components/editor/TestPayloadPanel.vue`：
    - `fillExamples()` 切换为调用 `fillExampleResult(body.value, props.params)`，直接获取 `conflicts` 展示到 `structureConflict`，并输出未被元数据污染的纯净 payload；
  - 在 `frontend/src/workflow.test.ts`：
    - 前置增加业务字段 `conflicts` 保持测试，验证其在填入示例后仍保持可枚举且 `JSON.stringify` 正常序列化。

---

## 2. 修改与新增文件完整清单

- `frontend/src/json/requestPath.ts`：实现路径校验、只读自身键提取、安全写入删除、候选提取，以及新增的 `validateFormPathWrite` 表单重叠路径冲突校验。
- `frontend/src/json/requestPath.test.ts`：纯函数单元测试。
- `frontend/src/json/params.ts`：实现参数契约校验、载荷校验、候选提取、以及新增的 `validateCandidateNames`、`applyCandidateCustomNames`、`candidateKey`。
- `frontend/src/json/params.test.ts`：参数校验测试。
- `frontend/src/workflow.ts`：`deepMergeObjects`（原型安全重构）、`applyExampleImport`（支持 customParams）、`fillExampleValues`（接入 `buildExamplePayload` 与挂载 conflicts）。
- `frontend/src/workflow.test.ts`：补充 `deepMergeObjects`（`__proto__`/`constructor`/`prototype`）自身键测试与 `fillExampleValues` 冲突暴露测试。
- `frontend/src/publishedContract.ts`：`contractPayload` 与 `samplePathConflicts` 升级为 step-by-step `buildExamplePayload` 冲突检测与去重。
- `frontend/src/publishedContract.test.ts`：补充 `samplePathConflicts` 逐项示例冲突检测测试。
- `frontend/src/nestedRequestPath.test.ts`：补充候选 SQL 参数名自定义编辑（重名叶子冲突解决）、表单模式重叠路径破坏性操作拦截测试。
- `frontend/src/components/editor/ParameterPanel.vue`：导入模态窗支持候选 SQL 名称行内编辑、语法与重名校验、取消重置。
- `frontend/src/components/editor/TestPayloadPanel.vue`：复用导入模态窗候选 SQL 名称编辑与校验；表单读写拦截重叠冲突；填入示例展示冲突。
- `frontend/src/views/EditorView.vue`：正式调用卡片展示 `publishedConflicts` 警告横幅，填入发布示例提示冲突。
- `frontend/src/types.ts`、`frontend/src/stamp.ts`、`frontend/src/publishedState.ts`、`frontend/src/api/client.ts` 及对应测试保持 Phase 1 已确认的基线一致。

> **红线核查**：
> - 未修改任何 `server/` 后端代码；
> - 未重置或覆盖工作区已有改动；
> - 未执行 `git commit` 或暂存；
> - 未重启现有服务，未改动数据库。

---

## 3. 测试命令与执行结果

### 3.1 缺陷复现测试前置记录

在实施修复前，已添加针对各项缺陷的针对性测试用例，运行 `npx vitest run` 准确复现失败：
1. `src/workflow.test.ts`: `deepMergeObjects` 在 `__proto__` 自身键场景丢失自身属性失败（`merged.__proto__` 为 undefined）；
2. `src/workflow.test.ts`: `fillExampleValues` 遇到重叠结构冲突未暴露 `conflicts` 失败；
3. `src/publishedContract.test.ts`: `samplePathConflicts` 对空 `jsonExample` 但有重叠 `exampleValue` 返回 0 个冲突失败；
4. `src/nestedRequestPath.test.ts`: 未实现 `validateFormPathWrite` 与 `validateCandidateNames` 报错失败；
5. `src/workflow.test.ts`: `fillExampleValues` 在业务 payload 包含真实字段 `conflicts` 时，将其改写为不可枚举属性，导致 `isEnumerable` 为 false 以及 `JSON.stringify` 丢字段失败。

### 3.2 修复后 Vitest 全量测试

```sh
npm --prefix frontend test
```

执行结果：
```
Test Files  15 passed (15)
     Tests  215 passed (215)
  Duration  993ms
```

测试套件清单全部通过（共 15 个套件，215 个用例）：
- `src/nestedRequestPath.test.ts` (17 tests) - 包含 A01-A20 综合链路、候选 SQL 改名校验、表单重叠路径拦截
- `src/workflow.test.ts` (35 tests) - 包含 deepMergeObjects 自身键测试（__proto__/constructor/prototype）、fillExampleResult/fillExampleValues 业务 conflicts 字段保护与冲突解耦
- `src/publishedContract.test.ts` (12 tests) - 包含 samplePathConflicts 逐个 exampleValue 模拟冲突检测
- `src/json/requestPath.test.ts` (9 tests)
- `src/json/params.test.ts` (18 tests)
- `src/publishedState.test.ts` (26 tests)
- `src/open/call.test.ts` (35 tests)
- `src/editorText.test.ts` (19 tests)
- `src/testInput.test.ts` (15 tests)
- `src/sql/checks.test.ts` (8 tests)
- `src/components/editor/ResponseConfigPanel.test.ts` (4 tests)
- `src/flowConfig.test.ts` (6 tests)
- `src/api/client.test.ts` (5 tests)
- `src/testResult.test.ts` (5 tests)
- `src/parameterDrafts.test.ts` (1 test)

### 3.3 前端类型检查与生产构建

```sh
npm --prefix frontend run build
```

执行结果：
```
vue-tsc --noEmit && vite build
vite v6.3.5 building for production...
✓ 1893 modules transformed.
dist/index.html                   0.41 kB │ gzip:   0.30 kB
dist/assets/index-bxNRwR1s.css  122.58 kB │ gzip:  20.55 kB
dist/assets/index-DN5YnghA.js   646.50 kB │ gzip: 192.59 kB
✓ built in 1.68s
```
TypeScript 类型检查与 Vite 生产打包零错误通过。

---

## 4. 验收项核对（通过 / 失败 / 跳过）

### 4.1 本轮修复审查项核对

| 审查项 | 说明 | 状态 | 证明位置 |
| --- | --- | --- | --- |
| 缺项 1 | 导入预览提供 SQL 名称编辑（data_state/filter_state），验证重名与合法命名，取消不改配置，两处复用 | 通过 | `params.ts` `validateCandidateNames`/`applyCandidateCustomNames`，`ParameterPanel.vue`，`TestPayloadPanel.vue`，`nestedRequestPath.test.ts` |
| 缺项 2 | 修复填示例与发布示例链路，暴露父节点/重叠示例冲突，samplePathConflicts 考虑逐个 exampleValue | 通过 | `publishedContract.ts` `samplePathConflicts`/`contractPayload`，`workflow.ts` `fillExampleResult`，`EditorView.vue`，`TestPayloadPanel.vue`，`publishedContract.test.ts` |
| 缺项 3 | 表单写入/省略重叠路径防护，提示冲突且不破坏输入，保留兄弟字段与原始 JSON，JSON 模式允许自由编辑 | 通过 | `requestPath.ts` `validateFormPathWrite`，`TestPayloadPanel.vue` `setState`/`setValue`，`nestedRequestPath.test.ts` |
| 缺项 4 | workflow.ts deepMergeObjects 仅读自身键、defineProperty 写键，递归安全，加 __proto__/constructor/prototype 测试 | 通过 | `workflow.ts` `deepMergeObjects`，`workflow.test.ts` |
| 最终修复 | 业务字段 conflicts 保护与元数据解耦，fillExampleResult 返回独立结果，fillExampleValues 返回纯净 payload | 通过 | `workflow.ts` `fillExampleResult`/`fillExampleValues`，`TestPayloadPanel.vue`，`workflow.test.ts` |

### 4.2 最终验收与跳过项说明

- **前端自动化套件**：15 个测试文件、215 项测试全部通过；构建无警告/错误。
- **跳过项**：
  - 真实浏览器交互操作与界面视觉验收（按约定交由 Codex 独立执行）；
  - 真实前后端跨进程 HTTP 联调（由 Codex 统一验收）；
  - 本回执确认所有纯函数与组件集成测试证据真实有效，绝不将纯函数/组件测试谎称为“浏览器端到端验收通过”。

