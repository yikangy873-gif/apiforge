# 测试工作台请求值保存：Antigravity 前端对接

日期：2026-10-13。Codex 负责后端，Antigravity 负责前端。

## 问题与目标

测试框手动输入目前只保存在临时 testBody；保存接口不提交该值，重新打开从 jsonExample 回填，因此丢失。用户希望测试完成后保存，再次打开仍有请求值。测试输入和公开文档示例必须独立；不能把任意测试值自动同步到 jsonExample，避免修改发布契约或使测试修订失效。

## 管理 API 契约

`POST /api/apps/{appId}/endpoints` 和 `PUT /api/apps/{appId}/endpoints/{endpointId}` 接受新增可选字段。详情 GET/创建/保存结果始终返回 `testInput`，旧接口为 null：

```json
{
  "testInput": {
    "payload": {"staff_id": "demo-42"},
    "headers": {},
    "query": {}
  }
}
```

- payload、headers、query 均为 JSON 对象；省略子字段归一为 `{}`；headers 值均须为字符串。不是对象的输入返回 400，field 指向 testInput 或其子字段。
- PUT 省略 testInput 保留旧值；传 null 清除保存的测试输入；保存 payload={} 是用户明确清空，不回退到示例值。
- 仍带 rowVersion，冲突遵循现有 409。仅 testInput 改变会增加 rowVersion，但不会改变 revisionId/testedRevisionId/testCurrent/线上发布快照。
- 测试 POST `/test` 不自动保存输入。用户明确点保存或保存并测试时提交，不引入自动保存。
- testInput 不进入 publishedContract、版本历史和接口公开文档，不用 localStorage 持久化。

## 页面要求

1. 为 Endpoint、EndpointInput 增加 testInput 类型；检查 client 详情归一化是否保留。捕获 JSON.parse(testBody) 及 headers/query 的深拷贝，在保存/保存并测试时提交。无效 JSON 不发请求，保留文本并提示修正。
2. 加载详情时 testInput 非 null 则精确恢复 payload/headers/query，包括 {}、false、0、null、数组和嵌套对象；否则保持旧行为使用 jsonExample、空 headers/query。切换接口不得串值。
3. testInput 的未保存状态单独计算和展示，不加入 endpointStamp/executionStamp，不导致已有测试或发布资格失效；离开页面需要纳入未保存提示。仅改变测试输入时“保存”仍可保存。
4. 保存开始时锁定发送输入；保存返回只更新对应输入基线，不覆盖发送后用户又修改的值。保存并测试执行本次捕获的输入，不偷取新输入；保留现有 session/sequence 隔离。
5. 保存时避免仅因返回新 rowVersion 替换正在编辑的测试值。冲突与网络失败保留输入，不自动重试写请求。独立的 publishSyncWarning/publishUnconfirmed 不受此改动破坏。
6. 手动测试参数值不写入 form.jsonExample；“导入 JSON”“填入示例”的既有明确动作可保持。脚本模式未使用的 headers/query 也按已保存值回填，流程模式请求源规则不变。

## 验证与交付

- 至少覆盖：保存后重载回填；仅输入变更不失效测试；旧数据回退；明确空对象；类型保持；发送后继续输入；切换接口隔离；无效JSON不发保存请求。
- 执行 npm test 和 npm run build；不修改后端、不重启现有服务、不提交当前任何改动、不操作现有业务库。
- 回执写入 `docs/设计/2026-10-13-测试工作台请求值保存-Antigravity前端回执.md`，报告实际测试统计与待浏览器验收项。
