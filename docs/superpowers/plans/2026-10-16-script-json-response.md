> 已被用户确认的 SQL + Groovy 转换方案取代，仅保留设计历史，不实施根节点提取。

# 脚本模式嵌套 JSON 响应

用户确认：SQL Agent 生成单条只读 SQL，由 PostgreSQL JSONB 构造完整响应根节点，后端仅提取根列；不新增转换语言，不修改或测试流程模式。

合同：responseContract.envelope.json 为 {"version":"script-json.v1","rootColumn":"response"}；shape=object，唯一输出列 response 的 valueType=json。接入端显式声明 supportsScriptJsonResponse=true。静态校验检查单行证明、JSON 构造函数白名单、真实表列、递归键及对象/数组形状。响应样例值不是业务常量。输出 patch 增加 responseEncoding=structured、responseTemplate={{row.response}}，原子应用及撤销。

运行：专用根列占位必须独占模板、structured/object、恰好一列且最多一行；零行返回 null，多行或非 JSON 根容器报错。不覆盖 SQL 根节点的 code/message，旧模板保持行为。

工作顺序：测试先行 → 根节点渲染 → 公共 Agent JSON SQL 校验/提示词 → 适配器 → agy 前端递归示例与六字段应用 → 定向回归、审查 → 更新本机服务与文档。仅执行脚本和管理相关测试；保留流程目录零差异。真实业务 SQL 不自动执行、保存、发布。
