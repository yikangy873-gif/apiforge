# 独立调用日志：Antigravity 前端实现回执

日期：2026-10-14。契约依据：`docs/superpowers/plans/2026-10-14-independent-call-logs.md` 冻结计划「任务 2：Antigravity CLI 前端」。

## 执行归属与范围

本回执由 Antigravity CLI 依据用户授权直接实施并生成。
- 负责范围：仅编辑 `frontend/`（严格遵守禁止修改 `ParameterPanel.vue`）和编写本回执 `docs/设计/2026-10-14-独立调用日志-Antigravity前端回执.md`。
- 未触及 `server/`、未修改或发布真实业务接口/数据源、未重启服务、未执行 Git 提交或重置，完整保留工作区所有未提交既有改动。
- `frontend/src/components/editor/ParameterPanel.vue` SHA-256 严格保持基线：`e0e501ab5b3bd767b8a70bb71cc29130ccc4975b497e82de5bb962e284d3872b`。

---

## 任务 2 实施详情与 5 项问题审查修复

### 1. 路由历史与参数流转（修复审查问题 1）
- **问题背景**：原实现使用 `router.replace` 更新 URL Query，导致筛选与分页不留浏览器历史记录，无法通过浏览器的“后退 / 前进”按钮返回前次筛选状态。
- **修复方案**：
  - `updateUrlQuery` 区分导航模式：
    - **`push`**：筛选条件变更（应用、接口、结果）与翻页（上一页、下一页）使用 `router.push`，写入浏览器历史堆栈。
    - **`replace`**：刷新按钮（`onRefresh`）与页码越界校正使用 `router.replace`，避免产生无效或冗余的历史条目。
  - **`watch(() => route.query)` 历史回退还原**：
    - 监听 `route.query` 变化（如用户点击浏览器前进/后退 `popstate`）。
    - 严格比对新旧参数（`appChanged`、`endpointChanged`、`outcomeChanged`、`pageChanged`），仅当参数真实变动时更新本地 ref，并重新拉取日志与联动接口元数据。
    - 用户主动触发筛选变更时，同步预更新本地响应式状态，避免 `router.push` 触发的 `watch` 产生二次重复查询。

### 2. 元数据独立序号保护与防旧响应复活（修复审查问题 2）
- **问题背景**：`loadEndpointsForApp` 缺乏独立的请求序号与当前 appId 核对，当快速切换应用（例如从 A 切换至 B，若 A 响应慢而 B 响应快）时，A 的响应会覆盖 B 的接口下拉选项；清空应用也会被旧响应复活。
- **修复方案**：
  - 引入独立的 `metadataSequenceGuard`（与日志查询序号 `sequenceGuard` 解耦分离）。
  - 进入 `loadEndpointsForApp(appId)` 时立即调用 `endpoints.value = []` 清空旧接口列表，并递增元数据请求序号 `seq = metadataSequenceGuard.next()`。
  - 响应返回后双重核对：`metadataSequenceGuard.isLatest(seq)` 且 `filterAppId.value === appId`，任何过时响应或已切换应用的响应直接丢弃。
  - 应用选择变更（`onAppChange`）或清空时，显式调用 `metadataSequenceGuard.invalidate()` 与 `sequenceGuard.invalidate()`，立即使所有在途的旧元数据与旧日志请求作废。
  - 组件卸载（`onBeforeUnmount`）时同步废弃两套 Guard 并标记 `isUnmounted = true`，防止销毁后旧响应覆写状态或触发报错。

### 3. 越界页码校正与严格页码解析（修复审查问题 3）
- **问题背景**：
  - 若 URL 初始为 `?page=999` 且实际 `total=1` 时，`currentPage` 仍保留 999，但 `computed` 分页已 clamp 成 1，导致上一页与下一页按钮均被禁用（disabled），用户被困在非法页码中。
  - 若 `parseCallLogsQuery` 采用宽松 `parseInt`，会错误接受 `2abc`、`2.5` 等非法输入。
  - 后端 Java 控制器 `offset` 为 32 位 signed int，若前端允许过大安全整数，乘 50 后会溢出导致后端抛出 400 异常。
- **修复方案**：
  - **严格正整数校验（`parsePageNumber`）**：
    - 使用正则表达式 `/^[1-9]\d*$/` 严格检查，彻底拒绝 `2abc`、`2.5`、`0`、负数、前导零、小数及非数值字符串，非法输入一律安全回落为第 1 页。
    - 针对 Java 32 位 signed int 最大值 `2147483647` 与固定 `pageSize = 50`，计算最大支持页码 `MAX_SUPPORTED_PAGE = Math.floor(2147483647 / 50) + 1 = 42949673`。超出此上限的数值一律回落为 1，杜绝乘 50 导致的后端 400。
  - **越界页码校正（`normalizePageBound`）**：
    - 日志响应返回后，依据真实 `total` 与 `limit = 50` 计算合法最大页数 `totalPages`。
    - 若查询页码超出 `totalPages`（如 `page=999` 而 `total=1`），标记 `isOutOfRange = true` 并返回 `validPage`。
    - `fetchLogs` 检测到越界后，自动以 `router.replace` 修正 URL 为合法页码，并自动使用有效页码重新请求（如 `fetchLogs(1)`），恢复列表数据与分页按钮可用性。
    - 初始合法的 `?page=2` 正确计算并向后端请求 `offset = (2 - 1) * 50 = 50`。

### 4. 日志查询与元数据并行加载（修复审查问题 4）
- **问题背景**：原实现如果在 `onMounted` 中串行等待应用目录与接口元数据完成才查日志，当元数据加载慢时会导致日志完全阻塞；元数据失败时若吞并为全量空态，会导致日志无法独立展示。
- **修复方案**：
  - **独立并行加载**：
    - `onMounted` 中并行发起 `loadApps()`、`loadEndpointsForApp(filterAppId.value)` 与 `fetchLogs(currentPage.value)`，日志查询不再被慢元数据阻塞。
    - 在组件 setup 阶段通过 `parseCallLogsQuery(route.query)` 同步初始化 `filterAppId`、`filterEndpointId`、`filterOutcome`、`currentPage`，消除首屏渲染时的闪烁。
  - **元数据失败容错**：
    - 元数据加载失败时仅设置 `metadataNotice` 并在工具栏以黄色字样提示（“应用目录加载失败，已使用历史数据兜底”），绝不将整页变为错误态或空态，日志列表与详情依旧完整可用。
  - **避免重复请求**：
    - 筛选变更时先更新本地状态，再 `router.push`，避免 `route.query` 的 watcher 触发二次重复拉取。
    - 筛选变更时立即调用 `sequenceGuard.invalidate()` 与 `sequenceGuard.next()`，确保上一轮在途查询即便返回也无法写入状态。

### 5. 已删除/历史应用与接口选项兜底（修复审查问题 5）
- **问题背景**：深链传递的 `appId` 或 `endpointId` 若在当前应用目录中已被删除或下线，由于 `<select>` 中没有对应的 `<option>`，会导致下拉框显示空白，给用户造成筛选失效的困扰。
- **修复方案**：
  - 编写 `deriveAppOptions` 与 `deriveEndpointOptions`：
    - 遍历当前有效列表构造基础选项。
    - 当深链或当前选中的 ID 不存在于当前元数据列表时，自动动态追加带有 `[已归档]` 标记的保留选项。
    - 优先从日志响应列表 `items` 中查找匹配记录，提取并展示当时记录的 `appName`、`appCode`、`endpointName`、`method` 与 `path`（例如 `历史查询接口 (POST /api/open/staff/archived) [已归档]`）。
    - 即使元数据 API 请求失败或为空，已选中的筛选条件也始终有匹配的 `<option>`，下拉框永不出现白条空白。
    - 页面不按当前目录过滤隐藏已下线接口的历史调用行，保证审计完整性。

### 6. 数据链路与 API Client 封装（`frontend/src/api/client.ts`、`open/call.ts`）
- **管理查询接口**：`listCallLogs(params?: ListCallLogsParams): Promise<CallLogsResult>`。
  - 请求路径：`GET /api/admin/call-logs`。
  - **不吞异常**：真实抛出 `ApiError`，页面清晰区分加载（Loading）、错误重试（Error with retry）与暂无数据（Empty）。
- **字段规范化与解析**：
  - `formatDurationMs`：修正 0 毫秒在原逻辑中因 falsy 判断变成“—”的问题，`0` 严格输出为 `"0 ms"`。
  - `callRevisionLabel`：按照冻结契约第 3 条，版本号优先展示 `vN`（正整数），无编号时展示“历史版本”。
  - `callOutcome`：统一判断结果类别，支持中英文（`success` / `ok` / `passed` / `成功` -> `success`；`failed` / `failure` / `error` / `失败` -> `failed`；`unknown` / `未知` -> `unknown`），修复“成功显示红色”的 bug。

### 7. 编辑页日志表移除与跳转入口（`frontend/src/views/EditorView.vue`）
- 彻底移除编辑页工作台的 `calls`、`callsReason`、`callsBusy` 状态与 `loadCalls()` 自动轮询请求。
- 原 Card 3 嵌入表格替换为提示卡片与“查看本接口调用日志”按钮，点击通过 `router.push('/call-logs?appId=...&endpointId=...')` 跳转。
- 沿用现有的 `onBeforeRouteLeave(confirmNavigationGuard)`：若编辑器存在未保存草稿或测试输入修改，仍会弹出离开确认提示。

### 8. 保留路径与 Vite 代理规则（`frontend/src/endpointRoute.ts`）
- `RESERVED_CUSTOM_PATH_PREFIXES` 加入 `'/call-logs'`。
- `shouldBypassProxy` 加入 `pathname === '/call-logs' || pathname.startsWith('/call-logs/')`。
- 严格遵循整段匹配：`/call-logs` 和 `/call-logs/sub` 绕过代理走前端 SPA；`/call-logs-extra` 不被误伤，仍作为自定义业务接口转发给后端。

---

## 验证与测试记录

| 验证项目 | 命令 / 测试文件 | 执行结果 | 说明 |
|---|---|---|---|
| 保留路径与边界测试 | `npm --prefix frontend test -- src/endpointRoute.test.ts` | 通过（16/16） | 验证 `/call-logs` 保留路径、customRequestPathError 阻断及 `/call-logs-extra` 边界不误伤。 |
| 耗时/版本/结果中英文规约测试 | `npm --prefix frontend test -- src/open/call.test.ts` | 通过（39/39） | 验证 `formatDurationMs` 正常显示 0 ms、`callRevisionLabel` 优先 vN 无版本显示“历史版本”、`callOutcome` 中英文成功/失败/未知正确映射。 |
| Client 契约与异常传播测试 | `npm --prefix frontend test -- src/api/client.test.ts` | 通过（11/11） | 验证 `listCallLogs` 正确传递 URL 参数、标准化返回结果且不吞 400/500/网络异常。 |
| 状态流转、序号防覆盖与越界校正测试 | `npm --prefix frontend test -- src/callLogsState.test.ts` | 通过（15/15） | 验证严格正整数解析（拒绝 2abc/2.5）、Java int 防溢出（42949673）、page=999 越界校正、历史选项兜底、序号废弃与分页计算。 |
| 组件 SSR 渲染与深链下拉选项保留测试 | `npm --prefix frontend test -- src/views/CallLogsView.test.ts` | 通过（1/1） | 验证标题、筛选栏、深链选中历史选项渲染、列头与空态。 |
| 前端全量单元测试 | `npm --prefix frontend test` | **全部通过** | **20 个测试文件，287 个测试全部通过（0 失败，0 跳过）**。 |
| 前端类型检查与生产构建 | `npm --prefix frontend run build` | **构建成功** | `vue-tsc --noEmit && vite build` exit code 0，产物正常输出。 |
| ParameterPanel 未修改核验 | `shasum -a 256 frontend/src/components/editor/ParameterPanel.vue` | **验证通过** | SHA-256：`e0e501ab5b3bd767b8a70bb71cc29130ccc4975b497e82de5bb962e284d3872b`，完全一致。 |

---

## 约束自查与边界说明

1. **无越权修改**：仅编辑前端相关文件与本回执，未触碰 `server/`，未提交 Git。
2. **既有未提交改动**：工作区已有未提交的业务改动（自定义路径状态码、可读版本号等）全部完整保留。
3. **安全与隐私**：测试用例均基于模拟隔离数据（mock），未连写真实数据库与服务，未输出任何密码或秘密。
4. **独立验收归属**：本回执为 Antigravity 前端实现回执。最终的全链路验收将由 Codex 独立开展。


## Codex 验收收尾

Antigravity 最终会话已退出后，Codex 精简编辑页占位日志卡片为紧凑跳转按钮；元数据缺失项仅标“当前筛选”，不推断已归档；目录错误提示改为明确历史日志仍可查看；仅带 endpointId 的深链也允许清空接口筛选。对应最新源码将由 Codex 重新运行全套测试、构建和真实浏览器验收，以最终验收报告为准。
