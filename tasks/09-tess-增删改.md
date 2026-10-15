# 09 员工增删改抽查

> 历史验收记录，保留当时结果，不是当前操作指令。当前行为见 [功能清单](../docs/功能清单.md)；旧样例 ID、角色及尚未实现描述只适用于当时。

测的人：灵页测试 Tess
时间：2026-10-08 23:28（台北，UTC+8）
当时依据：旧任务 08 的 Bay 回执（派工文件已被后续说明替代并删除，见 [清理记录](../docs/文档清理记录.md)）。三个接口当时都已发布。Bay 试完已把 staff_id 6 删掉，我按任务自己再走了一遍新增、修改、删除。
对象：已在跑的 http://127.0.0.1:18080。没有停 18080，没有动 16332 集群，没有改产品代码，没有改断言，没有提交 Git。

应用 staff_query。三条都是 object、已发布、maxAffectedRows 为 1。SQL 里仍是 :staff_id::numeric，没有把周八、新竹、嘉义写进 SQL。

测之前先查：staff_id 6 是 null。1 张三、2 李四、3 王五、4 赵六、5 陈七都在。

## 1. 新增 staff_id=6 能查到

预期：正式新增成功，再用按编号查询能查到周八，地址是新竹。正文是对象，没有 rows。

实际：POST /api/open/staff_query/staff，正文 {"staff_id":"6","staff_name":"周八","staff_code":"S006","email":"zhouba@example.com","phone":"13400000006","address":"新竹","state":"A"}。HTTP 200。对象本身，staff_id 6，staff_name 周八，address 新竹，created_date 和 state_date 都是 2026-10-08 23:28:47.920018。

接着 POST /api/open/staff_query/staff/by-id，{"staff_id":"6"}。HTTP 200。同一条对象，地址仍是新竹。

结果：通过。

## 2. 修改后地址真的变了

预期：把 6 的地址改成嘉义。修改的返回和再次查询都是嘉义，不是新竹。

实际：POST /api/open/staff_query/staff/update，同一条入参但 address 为「嘉义」。HTTP 200。对象本身，address 嘉义。created_date 仍是 2026-10-08 23:28:47.920018，state_date 变为 2026-10-08 23:28:47.957169。

再查 staff_id 6：HTTP 200，address 嘉义，state_date 与修改返回一致。

结果：通过。

## 3. 删除后再查是空

预期：删除 6 之后，按编号查询不再返回这一条。

实际：POST /api/open/staff_query/staff/delete，{"staff_id":"6"}。HTTP 200。返回的是删掉的那一条，address 已是嘉义。

再查 staff_id 6：HTTP 200，正文 null。

结果：通过。

## 4. 1 到 5 还在

预期：这一轮新增、修改、删除之后，1 到 5 仍在，内容不被改掉。

实际：删除 6 之后再查，都是 HTTP 200 的对象。1 张三 台北，2 李四 新北，3 王五 台中，4 赵六 高雄，5 陈七 台南。created_date 和 state_date 仍是 2026-10-08 21:40:54.739915，和测之前一样。

结果：通过。

## 5. 缺必填会失败

预期：新增时缺必填参数要失败，并指出缺哪个，不能写成成功，也不能留下 6。

实际：在新增之前，少 staff_name 的正文是 HTTP 400，{"message":"缺少参数 staff_name"}。少 staff_id 是 HTTP 400，{"message":"缺少参数 staff_id"}。当时查 6 仍是 null。

结果：通过。

## 6. 没发布不能调用

预期：未发布接口走正式地址要被拒绝，不能查出或改掉数据。

实际：在已有应用 test 下临时建了「未发布探针」/tess-unpublished，published 为 false，testStatus 为 untested。POST /api/open/test/tess-unpublished 正文 {}：HTTP 400，{"message":"接口还没发布，不能调用。"}。测完已删除，该应用接口列表恢复为空。员工查询这几条没有改。

结果：通过。

测完库里的状态和 Bay 回执交过来时一样：6 不在，1 到 5 还在。
