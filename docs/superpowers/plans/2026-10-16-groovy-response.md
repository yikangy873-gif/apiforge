# SQL + Groovy 响应转换实施计划

**目标：** 用户于 2026-10-16 确认用 SQL 查询行 + Groovy 数据转换替换 JSONB 根节点方案。Agent 配套生成，应用仅回填草稿。流程模式不改不测。

**架构：** 新增 `responseScript` 字段，保存、版本、发布快照、内部试运行与脚本调用使用相同配置。仅非空时执行转换并取 return 值为完整 JSON。SQL 保留既有只读校验。Agent envelope.json={version:"groovy-response.v1",script:"..."}，输出列仍为 SQL 真实列。

**执行边界：** 不使用 GroovyShell、不编译/执行 Groovy 字节码。使用 Groovy 解析器生成 AST，自有解释器只解释明确支持的 Map/List/标量操作；禁止 import、注解、类/方法定义、构造器、静态调用、反射、任意对象方法。rows 是唯一外部变量，只包含 JSON 数据。表达式、遍历、深度、输入输出体积和时间有界。此为受限 Groovy 数据转换子集，不宣称支持完整 Groovy。

- [x] 后端转换测试：同订单分组、空数组、null、超大整数、禁止调用/类加载、操作预算。
- [x] `server/.../transform/GroovyResponseTransform.java`：解析/静态验证、数据解释器、运行限额。
- [x] `ResponseRenderer.java`：script 非空优先转换，旧外壳不变。错误不再次执行转换。
- [x] `Platform.java`：responseScript 穿透配置指纹、持久化、快照/恢复/试运行；转换必须提交前成功，截断结果不进入分组转换。
- [x] Agent schema 保持 envelope json 编码；新增 groovy-response.v1 严格描述符及能力声明，嵌套样例只作结构需求。适配器验证脚本 AST 和 SQL 列取值。
- [x] agy 修改脚本模式前端：SQL/返回脚本预览、编辑区、七字段原子应用撤销、保存测试序列化；禁止流程改动和测试。
- [x] 定向回归、独立审查、模拟数据转换验证、本机更新；维护现状与验收证据。

前端实际 CLI 工作目录 frontend。业务库不执行 Agent SQL，不自动保存发布。管理入口整合继续保留。

最终证据见 [整合验收](../../改造/2026-10-16-Agent工作台整合与嵌套响应.md)。流程共享请求序列化断言曾被协作工具误跑一次，已叫停删除并记录，不计入最终验收。

## 用户追加：移除旧响应外壳配置入口

用户确认已有 Groovy 转换，脚本模式不再保留两套返回配置 UI。由实际 agy CLI 在 `frontend` 工作目录实施。用户随后明确授权清空所有现有接口记录，已删除 20 条，保留应用、数据源、SQL 库及业务库；不新增旧数据迁移工具。后端流程共用字段与 Groovy 描述符运输合同保留。

- [x] `ResponseConfigPanel.vue` 仅保留 Groovy 编辑器、填入模板与清空；删除旧包装策略、模板、形状/编码编辑及模拟预览。
- [x] 挂载不发修改事件。显式编辑/填模板/清空同时归一化为 structured、array、空模板，避免清空后隐藏外壳复活；不保留旧配置编辑或迁移入口。
- [x] `EditorView.vue` 脚本模式 Tab 改名「返回脚本」；新草稿默认结构化数组。`SqlAgentDrawer.vue` 不再把旧 JSON 模板误当 Groovy 代码。
- [x] 针对上述行为先失败后通过的前端专项、生产构建及页面核对；同步合同与现状。流程模式不改、不测，无自动业务执行/保存/发布。

## 用户追加：移除 SQL 库管理页面

只清理独立管理功能，不扩大到流程共享 SQL 资产底座，不删除 SQL 资产数据。

- [x] 实际 agy CLI 移除工作台「管理 SQL 库」和应用页「SQL 资产库」入口，删除独立 `SqlAssetsView.vue` 及无引用的专属前端 API/类型/样式。
- [x] 原管理地址仅跳转回对应应用；保留流程使用的 `listSqlAssets/createSqlAsset`、SQL 资产类型、流程组件和后端 API。
- [x] 既有导航/客户端/返回配置专项和构建通过，浏览器核对入口及旧地址回跳；同步现状与记录。流程模式不改、不测。
