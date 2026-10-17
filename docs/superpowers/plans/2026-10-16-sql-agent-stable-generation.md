# SQL Agent 单入口与结构化生成改进

目标：需求输入后直接生成可校验 SQL/参数/返回脚本；有业务歧义才追问，取消工作台讨论/确认两段式入口。

依据：16:01 的 MODEL_OUTPUT_INVALID 表明模型正文不是严格 JSON；未保存原始正文，不能断言具体字符原因。现有 Groovy 描述符要求双重 JSON 字符串编码，增加不必要的生成负担。已配置 json_schema 仍不能替代本地校验。

实施（当前会话顺序整合，frontend 由实际 agy 独占）：
- [x] ModelClientTest 先覆盖安全解析诊断（类型、位置，不保留正文/异常 cause），随后实现诊断；网络、拒绝和截断不作为格式重试。
- [x] SqlModelOutputTest 先覆盖模型原生 Groovy 描述符到公共合同的无损编码，以及未知字段/错误类型拒绝；随后实现模型专属 Schema/提示词/转换，公共 sql.generate.v1 结果不变。
- [x] AgentTasks 让格式修复携带安全原因，语义修复保留模型原始结构；仍受三次调用和总时限约束，不执行业务 SQL。
- [x] SqlAgentServiceTest 覆盖模型格式失败中文提示；实现固定消息映射。
- [x] agy 编写单入口行为测试并实现按钮/快捷键统一 generate，保留澄清、修改与手动应用。
- [x] 运行公共 Agent、SQL 接入专项、前端相关测试/构建；当前授权模型以合成示例连续生成和 validate，不执行/保存/发布。
- [x] 核对 PID/端口/托管与运行产物，更新本机；更新现状、合同和验收记录。保留数据库、密钥和原 release。

验证命令：source scripts/runtime.sh; lingye_maven; lingye_pg_bin; export LINGYE_PG_BIN="$PG_BIN"；公共服务执行 "$MVN" -f agent-service/pom.xml test，后端执行 "$MVN" -f server/pom.xml -Dtest=SqlAgentServiceTest,SqlAgentRouteTest test，前端 npm --prefix frontend run build 及 agy 报告的专项。

后端验证和真实模型分轮结果见 [验收记录](../../改造/2026-10-16-SQL-Agent稳定生成验收.md)。最终后端新增完整单层围栏兼容和仅内存的失败正文定向修复，保持严格解析与调用预算。
