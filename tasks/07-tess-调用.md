# 07 正式调用抽查

> 历史验收记录，保留当时结果，不是当前操作指令。当前行为见 [功能清单](../docs/功能清单.md)；旧样例 ID、角色及尚未实现描述只适用于当时。

测的人：灵页测试 Tess
时间：2026-10-08 22:59（台北，UTC+8）。06 后端回执已在文末后，按 object 重测。
对象：已在跑的 `http://127.0.0.1:18080`。演示库 `127.0.0.1:16332` 只由后端自己连接。两个进程都没停，库里的数据没改。
没改产品代码，没改测试断言，没提交 Git。

应用 `staff_query`，接口 `/staff/by-id`，`POST /api/open/staff_query/staff/by-id`。详情：`published` true，`testStatus` passed，`responseShape` object。SQL 仍是 `:staff_id::numeric` 查 `bfm_staff` 的 9 列，示例值没有写进 SQL。

## 1. staff_id=1 返回张三这一条对象，没有 rows

预期：HTTP 成功。正文是张三这一条对象本身，没有 `rows`，也没有包成数组。字段是这条接口配置的全部列：staff_id、staff_name、staff_code、email、phone、address、created_date、state、state_date。姓名是张三，编号是 1。

实际：`{"staff_id":"1"}`，HTTP 200。正文：

```json
{"staff_id":1,"staff_name":"张三","staff_code":"S001","email":"zhangsan@example.com","phone":"13800000000","address":"台北","created_date":"2026-10-08 21:40:54.739915","state":"A","state_date":"2026-10-08 21:40:54.739915"}
```

没有 `rows`。staff_id 是数字 1。九个字段都在，没有多出来的字段。响应里没有口令。

结果：通过。对照的是接口详情里的 outputFields，不是另开数据库客户端去对表。

## 2. 不存在的编号返回空，不是成功的假数据

预期：不存在的编号不要返回张三或任何编造的一行。object 外形下，没有行时正文是 JSON null。

实际：`{"staff_id":"999999"}`，HTTP 200，正文就是 `null`。

结果：通过。

## 3. 缺 staff_id 要明确失败

预期：不给 staff_id 时失败，并说明缺的是这个参数。不能当成成功。

实际：正文 `{}`，HTTP 400，`{"message":"缺少参数 staff_id"}`。

结果：通过。

## 4. 未发布的接口不能当正式调用

预期：没发布的接口走正式调用地址时被拒绝，并说明还没发布。不能查出数据。

实际：在已有应用 `test` 下临时建了「未发布探针」，path `/tess-unpublished`。创建时 `published` 为 false，`testStatus` 为 untested。`POST /api/open/test/tess-unpublished` 正文 `{}`：HTTP 400，`{"message":"接口还没发布，不能调用。"}`。测完已删除，该应用接口列表恢复为空。员工查询那条没改。

结果：通过。

18080 和 16332 都还在听。没有另测 rows、array 两种外形。
