# 员工机构关联查询实施计划

> 执行：按 executing-plans 与测试先行实施；后端独立文件并行，frontend 只由实际 agy CLI 修改。保留当前所有未提交增量，在已授权的本机工作目录继续。

**Goal:** 按 phone 关联 bfm_staff → bfm_staff_org → bfm_org，输出员工与机构五字段，兼容完整 data.info 数组响应及用户确认的最终平面单对象响应，真实模型重复生成与隔离执行验收。

**Architecture:** 保留服务端固定 query-plan.v1。单表合同不变；2–3 张选表使用封闭的关联计划，由程序校验关系图、生成唯一表别名和 INNER JOIN SQL，复用响应编译器及静态校验。禁止自由 SQL/Groovy 回退。

**Tech Stack:** Java 21/Jackson/JUnit/PostgreSQL；Vue/Vitest 前端由 agy。

## 固定合同

```json
{"status":"planned","questions":[],"table":"ids_busi.bfm_staff","joins":[{"left":"ids_busi.bfm_staff.staff_id","right":"ids_busi.bfm_staff_org.staff_id"},{"left":"ids_busi.bfm_staff_org.org_id","right":"ids_busi.bfm_org.org_id"}],"fields":[{"source":"ids_busi.bfm_staff.staff_name","outputField":"staffName"},{"source":"ids_busi.bfm_staff.staff_code","outputField":"staffCode"},{"source":"ids_busi.bfm_org.org_name","outputField":"orgName"},{"source":"ids_busi.bfm_staff.staff_id","outputField":"staffId"},{"source":"ids_busi.bfm_org.org_id","outputField":"orgId"}],"filters":[{"source":"ids_busi.bfm_staff.phone","requestPath":"phone"}]}
```

sources 是真实元数据派生的完整表列标记，只用于查找，不能直接拼接成 SQL。计划不包含别名、joinType、表达式、常量值。程序统一 INNER JOIN、等值、必填过滤、全量行，不加 DISTINCT/LIMIT/排序。输出保留最新响应字段顺序。

本期关联键限同名且类型兼容、至少一端为元数据主键/唯一列；不凭模型创造关系。所有选表必须被 n-1 条关系连成无环图；拒绝自连接、重复边、断图、错类型和越界表列。请求路径全部绑定；字段必须完整映射响应样例，避免 staffId/orgId 混淆。内连接不保留无机构员工，多机构和重复关系均保留匹配行。

用户追加确认：顶层平面对象是最终返回对象，不是数组行示例。程序输出受限 `rows.singleOrNull()` 转换：0条为null、1条为对象、超过1条固定报错，不加LIMIT或悄悄取首行。调用方须声明 `supportsSingleObjectResponse=true`，由工作台服务端固定注入，浏览器不能覆盖。只选员工表却要求机构字段时，在模型调用前返回明确补选表/说明映射的澄清，不把缺字段变成示例常量或MODEL_OUTPUT_INVALID。

- [x] 平面对象编译、能力协商、运行器0/1/多条和安全字段校验；首轮预检缺字段无模型调用，自定义别名及已回答映射可继续模型解释并经严格编译校验。
- [x] 单对象真实模型重复生成、隔离真实产物执行，与旧列表路径同时验收。

## 1. 编译器（独占 SqlQueryPlan.java、SqlJoinPlan.java、SqlJoinPlanTest.java）

- [x] 增加失败测试：三表完整结果、别名/全限定列、映射错误、断图/循环/越界/错类型、自连接、遗漏参数/输出、选表与 join 顺序无关、外连接/聚合/模糊查询拒绝、单表兼容。
- [x] 实现多表 Schema/提示词与确定性编译；复用 SqlPlanResponse、参数类型和受限 CAST；现有三次调用预算保持。
- [x] 运行单元与现有完整 Agent 测试，确认无自由代码路径和遗漏 JOIN 校验。

## 2. 集成与前端

- [x] 集成测试证明三表 context 下调用关联计划 schema，最终 proposal 经现有校验；错误关联有限修复，单表仍工作。
- [x] 实际 agy 修改支持范围说明及必要断言，保持单一生成按钮、手动应用、测试门禁；不扩大 UI 或修改其他模块。
- [x] 独立复跑四个 SQL Agent 前端专项与 vue-tsc/Vite 构建；必要时新页面验证三表生成/应用。

## 3. 隔离与真实模型验收

- [x] 新建 scripts/verify-sql-join-plan.sh 与 scripts/acceptance/SqlJoinPlanAcceptance.java，沿用独占临时 PG 和目录核对；合成三表数据真实执行 SQL/绑定/返回转换。
- [x] 覆盖无手机号结果、有员工无关系、孤立关系、多员工、多机构、重复关系、中文/null/引号/大整数和注入形状参数；比较完整返回 JSON，不写用户业务库。
- [x] 核对运行身份/单实例/产物并更新公共 Agent 本机 jar，保留数据库和密钥。
- [x] 真实模型五种明确关系表述各两次，检查10轮 ready、canApply、SQL/脚本一致、五字段/参数与范围；将真实最终产物送隔离库复验。
- [x] 同步现状、计划索引、合同、验收证据，清理本次浏览器与屏幕控制，保留应用服务。

验证入口：`source scripts/runtime.sh`、`lingye_maven`；Agent `"$MVN" -q -f agent-service/pom.xml test`；server SQL Agent 与 Groovy 专项；前端 `npm --prefix frontend test -- src/sqlAgent.test.ts src/sqlAgentConversation.test.ts src/components/editor/SqlAgentChatPane.test.ts src/components/editor/SqlAgentDrawer.behavior.test.ts` 和 `npm --prefix frontend run build`。

完成证据：[三表与单对象验收](../../改造/2026-10-16-SQL三表关联验收.md)。真实最终20个用例全部通过，其中2次本地客户端内存分配异常以独立复跑补验，不能表述为无故障连续20/20；原始失败保留。


## 4. 单表切换回归收尾（2026-10-16）

- [x] 先复现显式一表被旧 JOIN 草稿扩大为三表；改为非空显式选表权威，空选表仍从 SQL 自动识别，server四专项63项通过。
- [x] 实际 agy 完成三表切单表、异步旧结果丢弃、追问失效和旧提案应用门禁回归；保留用户 JSON 与草稿 SQL，不新增全局去重。
- [x] 主任务独立复跑四个前端专项109项、vue-tsc/Vite构建及差异检查通过；历史真实单表复验和临时草稿应用证据保留，没有重复真实模型调用。
- [x] 更新现状/索引/验收记录并归档分轮失败及最终通过证据；检查无本次 agy/屏幕控制进程残留，保留应用服务。
