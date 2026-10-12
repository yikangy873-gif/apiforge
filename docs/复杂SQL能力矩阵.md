# 复杂 SQL 能力矩阵

2026-10-11。范围是本项目允许的 PostgreSQL 查询/受控 DML，不代表支持所有 PostgreSQL 语法。已用隔离 PG12.22 与 PG16.14 跑相同回归；每项区分静态分析、执行结果与明确限制。最终测试数量/命令见 [配置流程验收](改造/2026-10-11-配置流程验收.md)。

| 场景 | 静态分析 | PG12 / PG16 实际执行与结果 | 回归依据 |
| --- | --- | --- | --- |
| 需求第八节原始 WITH | 只读，staffId/orderId，最终 manualrecovery | 原文执行，样例返回 manualrecovery=1 | ContractPgTest、PgLocalTest |
| 乘法 `2 * 3 AS total` | 通过，不误判通配符 | total=6，number | ContractPgTest、SqlAnalyzeContractTest |
| 多层只读 CTE | 通过 | total=6 | ComplexSqlPgTest |
| 窗口 `row_number() OVER` | 通过 | id 1/2/3，rn 1/2/3 | ComplexSqlPgTest |
| LATERAL | 通过 | doubled 2/4/6 | ComplexSqlPgTest |
| DISTINCT ON | 通过 | 同组保留 id=3 | ComplexSqlPgTest |
| UNION / UNION ALL | 通过，检查各支列数 | 合并/保留重复值结果正确 | PgLocalTest、ComplexSqlPgTest |
| EXCEPT / INTERSECT | 通过 | 集合结果正确 | PgLocalTest |
| 左 / 右外连接中的 NULL | 通过 | 输出 SQL NULL 为 JSON null | PgLocalTest |
| INSERT / UPDATE / DELETE RETURNING | POST 通过 | 真实 HTTP 试运行回滚、发布后正式提交，独立 JDBC 核对持久化；零匹配返回空行 | CrudPgTest、ContractPgTest |
| DELETE 超出写入上限 | 静态允许带 WHERE 语句 | 试运行及正式调用均失败回滚，两行原记录完整保留 | CrudPgTest |
| SELECT 后 RETURNING / RETURNING 后 SELECT | 通过 | 最后一个实际结果集为最终结果 | ContractPgTest、ResultSelectorTest |
| 多语句写后查 | 通过 | 查到事务内 n=7，测试后写入回滚 | ComplexSqlPgTest |
| 第二句失败 | 通过静态检查，实库失败 | 前句事务写入回滚，后续跳过 | ContractPgTest、ScriptExecutorTest |
| 重复绑定、`:id::numeric` | 识别一次 | 类型化参数绑定，不改 SQL 原文 | SqlTextTest、ContractPgTest |
| 注释/美元引用的分号 | 不拆错语句 | 原文及命名绑定保留；嵌套块注释有专门词法回归 | SqlTextTest、SqlAnalysisTest |
| 标量数组 ANY | POST，数组元素类型与 cast 匹配 | integer/number/string/boolean；空数组零项 | StructuredParamPgTest |
| JSON / JSONB 参数 | POST，完整对象或数组 | 嵌套结构及恶意字符串均作为值绑定 | StructuredParamPgTest |
| structured 出参编码 | 明确在修订选择 | JSON/JSONB/SQL 数组返回对象/数组；旧 legacy 仍字符串 | StructuredParamPgTest |

## 在执行前拒绝

| 结构 | 原因与替代 |
| --- | --- |
| SELECT 星号 / RETURNING 星号 | 返回字段不明确；逐个写列名 |
| UPDATE / DELETE 没有 WHERE | 不允许全表修改 |
| GET 包含写入 | GET 仅允许只读逻辑，改 POST 后仍需行数限制 |
| `WITH changed AS (UPDATE … RETURNING …) SELECT …` | 外层结果数不能代表内层写入数 |
| `WITH changed AS (UPDATE … RETURNING …) UPDATE other …` | 外层 DML 的计数也不能代表内层写入数；当前整句拒绝 |
| DDL / BEGIN / COMMIT / ROLLBACK / 管理命令 | 超出受控接口执行范围 |
| 重复实际结果列名 | JDBC 层拒绝，避免 Map 中后列覆盖前列 |
| 数组嵌套、混合类型、null 元素 | 首批只接受同类型的一维标量数组 |
| GET 数组/JSON 或显式 JSON null | 首批未定义其 query 编码，使用 POST 或省略标量键 |

独立写入 CTE 的拒绝已用“内层写 3 行、外层写 1 行”的不同表样例核验：分析 invalid，测试事务 not_started，两表均不变。普通只读 CTE 引导的顶层 DML 与“独立写 CTE”不同，仍按顶层真实写入计数执行。

## 结果与版本边界

- 静态预测只在列名可确认时提供；无别名表达式显示待实库验证，不把表达式原文当数据库列名。
- JSON 结果编码由修订的 responseEncoding 决定，改变草稿不自动升级线上快照。
- 每句执行上限与前端预览截断是两回事：超 maxReturnRows 失败回滚；成功后只预览前 100 行。
- 不把外层 SELECT 行数、未知计数或某个驱动返回值当成所有 CTE/触发器写入数量。当前门禁按语句能可靠取得的影响数工作，不宣称覆盖任意触发器或外部副作用的总量。
- PostgreSQL 新语法、扩展类型、过程/函数副作用、任意 SQL 模板语言未列为全面支持；解析器无法确认时显示未验证并保留执行门禁。
