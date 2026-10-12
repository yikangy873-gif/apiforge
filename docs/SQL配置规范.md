# SQL 配置规范

2026-10-11。SQL 原文是执行依据；配置参数和响应外形，再保存、测试、发布。静态检查通过只说明平台能解析且策略允许，实际表、列、权限和数据库类型仍需测试验证。

## SQL 范围

- 支持 SELECT、INSERT、UPDATE、DELETE；多条语句按顺序在同一连接、同一事务执行。任一句失败后停止，后续语句标为跳过。
- 支持只读 CTE、子查询、JOIN、LATERAL、窗口函数、DISTINCT ON 和集合运算。具体样例及 PG12/16 验证见 [复杂 SQL 能力矩阵](复杂SQL能力矩阵.md)。
- `SELECT *`、`table.*`、`RETURNING *` 不能作为结果字段；乘法如 `2 * 3 AS total` 可以使用。表达式建议显式别名；最终结果不允许重复列名。
- INSERT 必须声明列名；UPDATE、DELETE 必须有 WHERE。写入必须设置每句最多写入行数。
- 独立写入 CTE 无法可靠统计整句影响行数，执行前拒绝。即使外层也是 UPDATE/INSERT/DELETE，也不能用外层计数替代内层写入数。可拆为按顺序执行的多条语句。
- 不支持 DDL、数据库管理命令、事务控制语句、任意脚本语言或动态表名/字段名拼接。

## 参数与测试值

请求字段名与 SQL 占位符同名：`:staffId`、`:staffId::numeric`。名称为 ASCII 字母或下划线开头，后接字母、数字或下划线，最多 63 字符。重复引用只定义一次，注释、字符串、美元引用中的文本不是绑定参数。

SQL 识别会补入缺少的参数；已有类型和人工配置保留。JSON 导入先预览再应用，按请求字段名合并，不删除缺少字段。`sourceKey` 仅用于兼容旧配置和导入溯源，不是请求字段映射。

| 配置 | 行为 |
| --- | --- |
| 必填 `required` | 请求缺键时报错 |
| 可空 `nullable` | 请求显式 null 是否可用 |
| 默认值 `hasDefault/defaultValue` | 仅请求缺键时使用；0、false、空字符串和 null 都有独立含义 |
| 示例 `exampleValue` | 仅填充测试输入，不参与正式缺值处理 |
| 说明 `description` | 参数文档说明 |

不能同时必填且配置默认值；可选、不可空时必须有默认值。旧配置未声明可空时延续 `nullable = !required`，不自动给旧接口加默认值。可选参数不会自动删除 SQL 条件。

POST 接收 JSON 顶层对象。GET 接收 query 并按声明类型转换；GET 不支持显式 JSON null，测试时应省略字段或改用 POST。query 字符串 `null` 不代表 JSON null。

## 数组与 JSON

新类型首批仅支持 POST：

- `type: "array"` + `itemType: "integer" | "number" | "string" | "boolean"`。只接受同类型标量的一维数组，不接受 null 元素。使用 JDBC 类型化数组绑定，空数组表示零项。
- `type: "json" | "jsonb"`。整个对象或数组作为单个参数绑定，在 SQL 内用 JSON 运算提取字段。请求内容不会插入 SQL 原文。
- 结构化参数的显式 cast 需与声明类型相容，不能通过请求拼接数据库类型名称。原有标量在 SQL 中转类型（例如文本转 numeric）保持兼容。

```sql
-- 可选筛选：staffId 可选、可空
SELECT staff_id, staff_name
FROM staff
WHERE (:staffId::bigint IS NULL OR staff_id = :staffId::bigint);

-- 列表筛选：ids 声明 array/integer；空数组返回零行
SELECT staff_id, staff_name
FROM staff
WHERE staff_id = ANY(:ids::bigint[]);

-- JSON 条件：filter 声明 jsonb
SELECT staff_id, staff_name
FROM staff
WHERE staff_name = (:filter::jsonb ->> 'name');

-- 固定字段排序：sort 声明 string，使用白名单 CASE
SELECT staff_id, staff_name
FROM staff
ORDER BY CASE WHEN :sort = 'name' THEN staff_name END, staff_id;

-- 多语句写后查：POST，设置写入上限
UPDATE staff SET staff_name = :name WHERE staff_id = :id;
SELECT staff_id, staff_name FROM staff WHERE staff_id = :id;
```

## 结果与响应

整段执行成功后，最后一个实际结果集是最终结果，包含 DML RETURNING。零行也保留 JDBC 字段元数据；没有结果集时来源为空。数据库 NULL 返回 JSON null。

响应外形：`rows` → `{"rows":[]}`，`array` → `[]`，`object` → 首行对象或 null。模板使用现有单一占位符语法；测试预览与正式调用使用同一渲染规则。失败或未知执行不会伪装成成功响应。

每句返回行数超限会失败回滚。成功后的表格最多预览 100 行；最终报文按完整结果生成，超过 256 KiB 省略预览正文，不把截断内容显示成完整报文。原始结果行和报文不保存到接口配置的历史测试记录。

`responseEncoding: "legacy"` 保持旧 JSON/JSONB 和 SQL 数组的字符串表现；选择 `"structured"` 后返回对象/数组。编码保存在修订中，需重新测试并发布才影响正式调用；仅保存草稿不改线上编码。

## 测试与发布

“保存并测试”先保存，再测试服务端返回的修订；“测试当前配置”可以预览未保存内容，但不能作为发布证明。响应结构、业务码、SQL、参数、限制或数据源变化后需重新验证。历史测试保留供查看，并显示是否过期。

测试回滚事务性写入；正式成功调用才提交。事务回滚不能撤销序列变化、外部函数副作用等所有数据库外部效果。结果未知不自动重试。回退历史版本会生成新草稿，重新测试、发布后才切换线上版本。
