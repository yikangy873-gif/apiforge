# SQL Agent 工作台管理入口整合计划

用户最新范围：调用日志下增加全局只读 SQL 规范和模型管理，本机免登录。流程模式不修改、不测试；此前 nested.v1/流程实现撤回，多层响应需求保留，最终确认的脚本模式 SQL + Groovy 增量见 [新计划](2026-10-16-groovy-response.md)。

- [x] 后端显式 local-single-user 模式；保留 loopback、Host、Origin、CSRF。
- [x] 只读规范 API 与实际系统提示词同源。
- [x] 实际 agy 完成侧栏入口、模型管理及异步保存状态修复。
- [x] 撤回早期流程与 JSONB 根节点原型，按最终 Groovy 合同更新后端运行产物。
- [x] 管理相关专项测试、构建与浏览器检查；不测流程。
- [x] 同步文档，关闭本次自动化浏览器和屏幕控制服务。

撤回前源码保存在被忽略的 scripts/run/deployment-backups/20261016-withdraw-workflow/source-before-withdrawal.tar.gz，仅备份，不代表获准继续实施。

最终证据见 [整合验收](../../改造/2026-10-16-Agent工作台整合与嵌套响应.md)。流程共享请求序列化断言曾被协作工具误跑一次，已叫停删除并记录，不计入最终验收。
