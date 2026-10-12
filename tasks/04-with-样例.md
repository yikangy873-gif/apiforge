# 必须支持的 WITH 样例

用户 2026-10-08 20:32 给出。全文在 docs/需求说明书-V1.2.md 第八节。

Bay：解析和执行必须放过 :staffId::numeric 这种“参数加类型转换”，以及 WITH、CASE、JOIN、ANY(ARRAY(SELECT ...))。这是一条语句。
Fin：接口配置的 SQL 示例改成这份（或能贴进这份并正确认出 :staffId、:orderId 两个参数）。不要把 ::numeric 当成第二个参数。
Tess：补一条验收，期望能配置并测试这份脚本，参数只有 staffId 和 orderId。
