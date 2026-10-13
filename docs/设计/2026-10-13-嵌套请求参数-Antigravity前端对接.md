# Antigravity 前端任务

请在 `/Users/yangyikang/lp/lingye` 实施嵌套请求参数支持。你负责Antigravity对应部分，Codex 最终独立验收。

先读 [完整计划与冻结契约](../superpowers/plans/2026-10-13-nested-request-parameters.md)，遵循第 2 节契约、执行第 4 节任务，并覆盖第 5 节相关验收项。

目标：`{"data":{"state":"X"}}` 通过参数 `name=state, requestPath=data.state` 绑定 SQL `:state`。不要把 sourceKey 改成运行时路径，不要自动解包 data，不要修改 SQL 占位符语法。旧参数未设置路径保持顶层取值。

完成后写回执 `docs/设计/2026-10-13-嵌套请求参数-Antigravity前端回执.md`，提供修改文件、测试命令与结果、失败/跳过项和联调证据。不得自行标记 Codex 验收通过。保留当前工作区其他改动，不提交 Git。
