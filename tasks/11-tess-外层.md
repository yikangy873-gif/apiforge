# 11 自定义外层抽查

> 历史验收记录，保留当时结果，不是当前操作指令。当前行为见 [功能清单](../docs/功能清单.md)；旧样例 ID、角色及尚未实现描述只适用于当时。

测的人：灵页测试 Tess
时间：2026-10-08 23:46（台北，UTC+8）
当时依据：旧任务 10 的 Bay 回执（派工文件已被后续说明替代并删除，见 [清理记录](../docs/文档清理记录.md)）。占位符名字不限定 data，规则按回执。
没有改产品代码，没有改断言，没有提交 Git，没有停 18080，没有动 16332。

员工查询「按员工编号查询」详情里 responseTemplate 是 `{"data": {{data}}}`，responseShape 仍是 object，published 为 true，testStatus 为 passed。

## 1. staff_id=1 是 {"data":{张三}}

预期：正式调用正文是 `{"data":{九个字段}}`，没有 rows，也不是裸对象。

实际：POST /api/open/staff_query/staff/by-id，正文 {"staff_id":"1"}。HTTP 200。正文：

```json
{"data":{"staff_id":1,"staff_name":"张三","staff_code":"S001","email":"zhangsan@example.com","phone":"13800000000","address":"台北","created_date":"2026-10-08 21:40:54.739915","state":"A","state_date":"2026-10-08 21:40:54.739915"}}
```

外层只有 data。九个字段都在。staff_id 是数字 1。

结果：通过。

## 2. 不存在的编号是 {"data":null}

预期：没有这一行时正文是 {"data":null}，不插入数据。

实际：{"staff_id":"999"} 和 {"staff_id":"999999"} 都是 HTTP 200，正文都是 {"data":null}。

结果：通过。

## 3. 外壳不合法时保存失败

预期：按回执拒绝，并说明原因。已保存的外壳不被改掉。占位符名字可以自己定，不写死 data。

实际：在应用「测试」下临时建了「外壳探针」/tess-tpl-object，外壳 `{"dataObj": {{dataObj}}}`。创建 HTTP 200，GET 详情回显同一字符串。随后这些保存都是 HTTP 400，field 为 responseTemplate，详情里的外壳仍是原来的 `{"dataObj": {{dataObj}}}`：

- `{"dataObj": "{{dataObj}}"}`：返回外壳的 {{dataObj}} 不能写在 JSON 字符串引号里。
- `{"a": {{a}}, "b": {{b}}}`：返回外壳必须有且只有一处 {{名字}}。
- `{"a": 1}`：同样是必须有且只有一处。
- responseTemplate 传数字 1：返回外壳必须是文本。
- `{"data": {{ data }}}`：空格不算占位符，同样是必须有且只有一处。

结果：通过。

## 4. 不填外壳时旧的 object 仍有效

预期：外壳清空后，正式调用仍按 responseShape object。有行是这一条对象本身，没有行是 null。没有 data 外壳，也没有 rows。

实际：把这条临时接口的 responseTemplate 存成空字符串。GET 回显 `""`，responseShape 仍是 object。测试通过后发布，再正式调用 POST /api/open/test/tess-tpl-object。

- {"staff_id":"1"}：HTTP 200，正文是张三这一条裸对象，九个字段，没有 data，没有 rows。
- {"staff_id":"999"}：HTTP 200，正文是 null，不是 {"data":null}。

测完已删除。应用「测试」的接口列表恢复为空。员工查询的外壳仍是 `{"data": {{data}}}`，published 和 testStatus 没变。再查 1、2、5，内容和时间戳与之前一样。

结果：通过。
