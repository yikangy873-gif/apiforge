# 自定义完整请求路径与成功 HTTP 状态码：前端回执

日期：2026-10-14。契约依据：`docs/superpowers/plans/2026-10-14-custom-request-path-http-status.md` 最新修订，允许整数 200–299，排除 204/205，缺省 prefixed/200。

## 执行归属与范围

原指定 Antigravity CLI 已产生部分前端代码，但执行日志最后返回 `UNAUTHENTICATED (code 401)`，未完成界面、代理和最终验证。原日志：`/tmp/lingye-custom-route-status-dispatch-20261014/antigravity.log`。不能将其退出或已有文件视为 CLI 完工。

本回执由 Codex 前端子代理接手后写入。接手范围是检查、增量补完 F1/F2/F3、增加回归测试、执行前端全量测试与构建；没有重新调用 Antigravity/Grok，没有提交、重置或切换分支。保留上一任务 vN、UUID 发布门禁、嵌套参数能力及既有未提交改动。

仅编辑 `frontend/` 和本回执。`frontend/src/components/editor/ParameterPanel.vue` 未修改，与任务前备份逐字节一致；SHA-256：`e0e501ab5b3bd767b8a70bb71cc29130ccc4975b497e82de5bb962e284d3872b`。

## 已完成的配置与数据链路

- F1：EndpointInput、ScriptTestRequest、Endpoint、摘要、历史摘要、PublishedContract 和发布回执传递 pathMode/successHttpStatus。configOf 白名单、testRequest、保存/刷新/历史恢复保留字段；requestPath 作为展示数据，不进入保存配置白名单。
- 共用 effectiveRequestPath、customRequestPathError、successHttpStatusError、endpointRouteErrors。自定义路径按固定 ASCII 段规则和保留路径规则验证；保存、更新、测试请求在发出前阻止非法配置。204/205 明确提示“不支持204/205，请选择其他2xx状态码以保留响应报文”；显式 null、字符串、小数及越界值不静默改为 200。
- endpointStamp 对缺省和显式 prefixed/200 保持相同指纹；模式或状态变化使配置标脏并要求重测。
- 修复接手时已有代码的快照污染：旧 publishedContract 缺字段时独立默认 prefixed/200，不继承 custom/201 草稿；发布回执只更新发布快照，不覆盖当前草稿的路径模式或状态；发布契约中显式 prefixed/200 优先于回执外层字段。

## 界面与正式调用

- F2：编辑器顶部配置区，调用路径旁新增原生下拉框，accessible name 为“路径模式”，值为 prefixed/custom，显示“默认前缀 / 自定义完整路径”。调用路径输入框 accessible name 为“调用路径”，custom 占位符为 `/staff/query`。
- 新增数字输入“成功 HTTP 状态码”，默认 200，范围提示为 200–299 整数并排除 204/205，常用值为 200/201/202。与 JSON 成功业务码分别说明。模式切换保留路径输入，并展示即时完整请求地址。
- 文档、请求报文、cURL、历史版本与发布区显示各自快照的完整路径、模式和成功 HTTP 状态；发布区方法徽标读取 publishedContract。保留 vN 与 UUID 门禁。
- 正式调用 URL 从发布快照产生，浏览器默认请求同源路径。结果状态按实际 2xx 显示成功，包括 201/202/207/299，JSON 原文与结构照常显示，不强行将状态改成配置值。
- 已发布文档和 cURL 优先使用刷新后的正式地址或快照 requestPath，避免应用 code 在别处更新后，本页旧 app 元数据生成失效地址；历史优先显示服务端快照 requestPath。
- 管理测试 API 仍走 `/api/apps/.../test`；测试响应预览使用后端 responsePreview.status 和原正常正文。

## 开发同源代理

- F3：`frontend/vite.config.ts` 使用 `^/` 代理与 shouldBypassProxy，沿用 LINGYE_API_TARGET。`/staff/query`、`/partner/v1/orders`、`/api/staff/query` 和旧 `/api/**` 均转发；未写入另一个业务 origin 或隐藏中转 URL。
- 根页面含 query、`/apps/**`、`/datasources/**`、`/src/**`、`/assets/**`、依赖、Vite/HMR 内部路径由 Vite 继续处理。按路径段匹配，`/apps-extra/query` 不被视为 SPA；合法 `/partner/orders.json`、`/__report/query` 不因扩展名或相似前缀被误绕过。
- 未手动停止或重启已有 5173/18080；配置文件变化允许 Vite 自身正常监听重载。
- 生产反向代理同样需要将业务自定义完整路径转发给后端；Vite 开发配置不会自动更新生产网关。

## 验证记录

| 验证命令/项目 | 结果 | 证据与限制 |
|---|---|---|
| `npm --prefix frontend test -- src/endpointRoute.test.ts src/routeFlow.test.ts src/api/client.test.ts`（补实现前） | 预期失败 | 3 个文件；18 失败、22 通过。复现旧发布快照继承草稿、非法配置仍发请求、代理遗漏、非 200 成功状态与 cURL 辅助函数缺失。 |
| `npm --prefix frontend test -- src/routeFlow.test.ts`（新增显式默认快照用例后） | 预期失败 | 1 失败、15 通过；复现 publishedContract 显式 prefixed 被外层 custom 覆盖。随后修复并纳入全量测试。 |
| `npm --prefix frontend test -- src/routeFlow.test.ts`（新增应用 code 刷新用例后） | 预期失败 | 1 失败、16 通过；补 publishedRequestPath 并用于已发布文档/cURL，确保正式地址不受过时 app.code 影响。 |
| 初次 `npm --prefix frontend run build` | 失败，已修复 | 新增测试的 rollback 参数类型和 fetch mock tuple 类型两处错误；未跳过类型检查。 |
| `npm --prefix frontend test`（最终：2026-10-14 11:01:18） | 通过 | 18 个测试文件、265 个测试通过；0 失败，0 跳过。 |
| `npm --prefix frontend run build` | 通过 | vue-tsc --noEmit 与 Vite build 均 exit 0；1895 modules，构建成功。提示主 JS 分块压缩前大于 500 kB，此轮未调整拆包。 |
| `git diff --check -- frontend` | 通过 | exit 0。 |
| ParameterPanel 基线核对 | 通过 | 与 `/tmp/lingye-custom-route-status-dispatch-20261014/baseline/frontend/src/components/editor/ParameterPanel.vue` 字节一致。 |
| Codex 只读子代理复审 | 通过 | 前次缺口和应用 code 更新后的地址回归已修复；复审未发现剩余确定性 bug。复审未执行浏览器或真实业务请求。 |

新增回归覆盖保存/刷新/历史恢复的数据链、缺字段旧发布快照隔离、缺省 stamp 兼容、模式/状态标脏、非法状态发送前阻断、发布回执隔离、同源调用与 201/202/207/299 正常 JSON、响应预览 HTTP 201、cURL 引号转义、真实 Vite 代理配置接线和路径段规则。API 生命周期测试使用模拟 fetch，未触及实际业务接口或数据库。

## 独立验收与遗留边界

本回执记录前端实现自测，不代替 Codex 主代理的 A01–A22 独立验收。真实浏览器保存→硬刷新→测试→发布→同源正式调用、页面截图和网络原始状态由主代理在隔离环境独立执行，本子代理未执行，不能记为通过。

本子代理没有启动屏幕控制、浏览器或新服务进程，没有操作真实业务接口/数据库，没有手动重启原有服务。不存在本子代理启动后需要清理的浏览器或屏幕控制进程。后端持久化、路由冲突、PG 迁移和正式服务更新由相应后端及独立验收工作负责。前端 F1/F2/F3 无已知未完成实现项；生产反向代理部署和既有构建分块体积提示仍需按正常部署范围处理。
