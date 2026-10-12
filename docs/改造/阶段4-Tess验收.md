# 阶段4 Tess 验收（浏览器）

- **时间**：2026-10-09 12:47–13:01（Asia/Taipei，UTC+8）
- **测的人**：灵页测试 Tess
- **工程**：`/home/box/lp/lingye/frontend` + 演示 `http://127.0.0.1:5173` ↔ `http://127.0.0.1:18080`
- **依据**：`docs/改造/阶段4交付说明.md`、缺口任务 `24-阶段4前端契约缺口.md`
- **约束**：未改产品代码糊弄过关；未 commit；未动 16332 / staff 1–5；员工 by-id SQL 测后已还原并重测发布；临时应用 `walk_test` 与 GET 接口已删
- **走查笔记**：`docs/改造/阶段4-tess-notes.md`
- **截图**：`docs/改造/reports/p4-shot-*.png`

## 逐项结果

| # | 项 | 结论 |
| --- | --- | --- |
| 1 | 接口页草稿 / 已测 / 线上状态 | **通过** |
| 2 | 发布禁用与 blockReasons 以后端为准 | **通过** |
| 3 | 数据源编辑不输入即 invalidate | **通过** |
| 4 | 快速切换不污染当前页 | **通过** |
| 5 | 忙态与失败/离开保留输入 | **通过** |
| 6 | 错误可定位；requestId 可复制 | **失败**（前端有能力；18080 未回 requestId） |
| 7 | 试调用按 method（GET） | **失败**（前端已按 GET+query；18080 正式 GET 不绑 query） |

---

### 1. 版本状态 — **通过**

打开已发布「按员工编号查询」。未保存改 SQL（`-- p4`）：草稿「有未保存修改（仅本地指纹）」，线上仍为旧修订「已发布」，未伪装新发布。保存后确认文案为「线上仍继续跑当前已发布版本…」；草稿新修订、已测变未测、线上旧修订且「草稿与线上不同」；横幅提示需重测再发布。`session` 未因保存置已发布。

证据：`p4-shot-version.png`、`p4-shot-publish-block.png`

### 2. 发布与 blockReasons — **通过**

未保存时「发布」disabled（仅拦未保存）。保存未测草稿后可点；`POST …/publish` 后红条展示后端 `TEST_REQUIRED：整份脚本还没测过，不能发布。`（及列表项），非本地指纹文案。线上修订未变。

证据：`p4-shot-publish-block.png`

### 3. 数据源 S02 — **通过**

改「本机演示库」host 一位：文案「正在编辑草稿，尚未保存。线上仍用已保存配置…」。网络无 `/invalidate`（仅初始 `GET /api/datasources`）。未保存；改回 host 后 status 仍 `connected`。

证据：`p4-shot-ds.png`

### 4. 乱序切换 — **通过**

在 by-id / by-state 间连续快切 4 次；终态名称、路径、SQL 均与当前路由一致，未见串页。本机响应过快，未截到中间脏帧。

### 5. 忙态与离开 — **通过**

执行测试中：顶栏删除/试运行/发布/保存禁用，「执行测试」变为「测试中…」。未保存改 SQL 后点面包屑离开：confirm「有未保存的修改，确定离开？」；取消后仍留原页且草稿仍在。

证据：`p4-shot-busy-leave.png`

### 6. 错误与 requestId — **失败**（记后端缺口）

试调用缺参：页面能点名「缺少参数 staff_id」（可定位）。18080 错误体有 `field`/`errorId`，**无 `requestId`**，亦无稳定可复制的 `X-Request-Id`；前端「有则复制、无则不强造」符合交付说明，但 Piper 本项「有 requestId 时可复制」在 18080 演示链路上落空。

证据：`p4-shot-error.png`；与 Fin 缺口 #1 一致。

### 7. S07 试调用 GET — **失败**（记后端缺口，非前端写死 POST）

临时应用 `walk_test` 建只读 GET `/walk/get-by-id` 并发布。页面试调用按钮为 GET；网络为 `GET …/api/open/walk_test/walk/get-by-id?staff_id=1`（非强制 POST body）。页面结果失败：「缺少参数 staff_id」。

对照：

| 调用方式 | 结果 |
| --- | --- |
| 浏览器/前端 GET + query | 400 缺参 |
| `curl` GET + query | 400 缺参 |
| `curl` GET + JSON body | 200 张三 |

根因：`ContractServer` 对 `/api/open/` GET 把 **空 JSON body** 交给 `openInvoke`，**未把 query 合并为参数**。前端 S07（按 method + query）已做对，不能记成「仍写死 POST」。

证据：`p4-shot-get-try.png`

补充：测试 `outcome=passed` 时页面仍可能出现「有语句失败，整单已撤回」（`rolledBack` 与失败文案共用），体验噪音，不单独判失败。

## 清理情况

| 项 | 状态 |
| --- | --- |
| 员工 by-id SQL | 已无 `-- p4`；`published=true`，`draftDiffersFromPublished=false`；正式仍可查张三 |
| 本机演示库 | host `127.0.0.1:16332`，`connected` |
| 临时 `walk_test` 应用与 GET 接口 | 已 DELETE |
| staff 1–5 / 产品代码 / git | 未动 |

## 总体结论

**有条件通过；建议进入阶段5，但须先（或并行）消化两条 18080 缺口，否则 GET 正式调用与 requestId 链路不完整。**

理由：

1. Fin 阶段4 P0（状态分离、发布门禁以后端为准、S02、乱序、忙态/离开）浏览器侧均成立。
2. 项 6、7 失败责任在 **18080 契约实现**：缺 `requestId`；GET open 不绑 query。前端行为与交付说明/缺口文档一致，**不应打回 Fin 为「S07 未做」**。
3. 建议 Bay（阶段5 或插队）：  
   - open GET 将 query（及既有 body）合并为参数；  
   - 管理/开放错误体统一 `requestId`（或演示切 18081）。  
4. 已知非阻断：参数字段级 `source`、组件拆分、`/api/admin`+`/draft` 切流、测试成功却显示「整单已撤回」文案。

**是否建议进阶段5**：**建议**（前端阶段4可收口；后端上述缺口列入阶段5/契约补丁，勿阻塞前端主线）。
