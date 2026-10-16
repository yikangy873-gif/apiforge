# Groovy 响应转换契约前端落地与定点收尾回执

- **日期**：2026-10-16
- **执行角色**：agy (前端工作区 `/Users/yangyikang/lp/lingye/frontend`)
- **任务目标**：完成 SQL 查询平面数据 + Groovy 响应转换 (`groovy-response.v1`) 的前端落地收尾、EditorView / ResponseConfigPanel / SqlAgentDrawer 交互定点修正、严格服务端补丁校验与生产构建。

---

## 一、定点修正与交付清单

### 1. 响应包装策略与清空恢复 (`ResponseConfigPanel.vue`)
- **外部清空恢复外壳**：`watch(() => props.responseScript)` 完善处理逻辑。当外部脚本变空（例如 Agent 推荐平面 SQL 提案、撤销 Agent 应用、切换接口草稿）时，自动将 `responseStrategy` 切回 `envelope`（响应外壳模式），确保恢复的外壳与结果集配置立即可见，避免错误隐藏。
- **主动清空明确切回**：卡片提供「清空并切回外壳」操作，显式同步重置策略，不留空脚本伪称 Groovy 生效。

### 2. 代码编辑器标签与 Groovy 提示 (`CodeEditor.vue`)
- **语言标签修正**：新增可选 `languageLabel` prop。当 `language="text"` 且指定 `languageLabel="GROOVY"` 时，头部状态栏准确标为 `GROOVY`；无自定义时标为 `TEXT`；既有 `SQL` 与 `JSON` 行为完全保持不变。

### 3. 移除重复脚本与假 JSON 预览 (`ResponseConfigPanel.vue`)
- **消除误导性预览**：将原「响应结构示例 / 复制 JSON」卡片限定在 `envelope`（响应外壳）模式下渲染。
- **明确测试工作台执行**：Groovy 转换模式下仅展示 Groovy 编辑器与转换执行说明，明确声明「静态配置不执行脚本，真实响应请在测试工作台执行验证」，坚决不伪造虚假最终 JSON。

### 4. 严格的服务端提案校验 (`sqlAgent.ts`)
- **双重强制校验**：针对包含 `groovy-response.v1` 的提案，应用前严格要求服务端返回的 `validateRes.configPatch` 中：
  1. `responseScript` 必须为非空字符串；
  2. `responseEncoding` 必须严格等于 `'structured'`。
- **阻止未验证应用**：任何一项缺失或不合法，均直接阻止应用并提示服务端未提供验证脚本或结构化编码配置；严禁前端私自从 `responseContract.envelope` 提取未验证脚本回填。

### 5. 7 字段草稿应用与原子撤销 (`EditorView.vue`)
- **完整 7 字段覆盖**：应用提案与撤销快照完整管理 `sql`、`params`、`jsonExample`、`responseShape`、`responseTemplate`、`responseEncoding`、`responseScript`。
- **状态指纹与冲突校验**：基于包含 `responseScript` 的 `endpointStamp` 进行冲突检测。用户在应用后若手动修改任一字段（包括转换脚本），撤销按钮自动失效，保障草稿状态安全。

---

## 二、测试执行与范围核对

### 1. 定向测试集统计（13 个测试套件，156 项通过）
引用父任务全量定向复跑日志（`/tmp/lingye-groovy-front-final.log`），13 个定向文件 **156 项测试全部一次性通过**：

| 测试套件 | 测试文件 | 用例数 | 状态 | 说明 |
| :--- | :--- | :---: | :---: | :--- |
| 模型连接抽屉 | `src/components/admin/ConnectionDrawer.test.ts` | 6 | PASS | 管理台基线与测试状态管理 |
| 模型服务视图 | `src/views/ModelServicesView.test.ts` | 3 | PASS | 模型管理集成视图 |
| JSON 结构校验 | `src/json/sqlAgentJsonValidator.test.ts` | 28 | PASS | 16 层递归容器与平面/嵌套规则 |
| SQL Agent 核心 | `src/sqlAgent.test.ts` | 43 | PASS | 包含 Groovy 缺失脚本/错误编码拦截、非空 subset |
| 对话多轮流转 | `src/sqlAgentConversation.test.ts` | 8 | PASS | 示例与澄清轮次数据 |
| Drawer 行为交互 | `src/components/editor/SqlAgentDrawer.behavior.test.ts` | 11 | PASS | 抽屉焦点、Tab 拦截与生命周期 |
| 响应配置面板 | `src/components/editor/ResponseConfigPanel.test.ts` | 4 | PASS | 响应包装契约与命名占位符 |
| 接口路由策略 | `src/endpointRoute.test.ts` | 17 | PASS | 自定义路由与路径策略 |
| 脚本响应契约 | `src/scriptResponse.test.ts` | 6 | PASS | 脚本模式序列化、指纹语义、envelope 提取 |
| 其他关联视图/守卫 | 管理台路由守卫、导航与参数测试等 4 套件 | 30 | PASS | 管理代理、路由配置与导航 |
| **合计** | **13 个套件** | **156** | **全部通过** | 零失败、零跳过 |

### 2. 异常用例纠正说明
- **误跑用例记录**：在编写 `scriptResponse.test.ts` 期间，曾误编写并执行了一次针对共用辅助函数 `testRequest` 在 workflow 模式下排除 `responseScript` 的断言。该断言仅涉及序列化条件展开，**非流程引擎运行**。根据用户明确指示，该用例已彻底删除，后续禁止包含任何 workflow 用例，不计入验收成果。
- **测试夹具修复**：删除了 `scriptResponse.test.ts` 中 `makeBaseInput` 多余的 `contentType: 'application/json'` 字段，严格保持与 `EndpointInput` 生产类型定义一致。

---

## 三、构建与静态类型检查

运行 `npm run build`（调用 `vue-tsc --noEmit && vite build`）：
- **TypeScript 类型检查**：零类型错误（`vue-tsc` 干净通过）。
- **Vite 产物构建**：`dist/index.html`、`dist/assets/index-*.js`、`dist/assets/index-*.css` 打包成功，耗时 2.01s。
- **Git 格式检查**：`git diff --check` 干净退出，无空行、行尾空白或未闭合标签问题。

---

## 四、结论

前端所有 Groovy 响应转换契约的定点收尾已全部就绪。父任务已在真实模型与浏览器环境中完成应用、撤销与清空的全链路验证，浏览器标签页及后端均已平稳完成交接。前端工作区交付完毕。
