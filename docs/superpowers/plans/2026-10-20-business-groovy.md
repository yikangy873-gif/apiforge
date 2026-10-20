# Business Groovy Implementation Plan

> Execute task by task with subagent-driven-development; 前端原由 agy CLI 执行，因地区限制不可用，用户明确授权本次 Codex 接手。

**Goal:** 用户自写业务 Groovy，支持所列 import、类/辅助方法和 `invoke(Map params, String currentEnv)` 入口；平台不代写样例业务逻辑。

**Architecture:** 保留轻量响应转换器；另加有界 AST 业务脚本解释器，不执行用户 JVM 字节码。受支持 import 提供受控 API 兼容面，不开放任意 Java 包/反射/系统命令。业务 JDBC 通过既有 SqlSession、数据源准入和 SQL 限额执行；`default` 映射当前接口绑定数据源。当前环境由服务器配置，默认 local。类式脚本不另填 SQL。仅 Groovy 模式保留按需数据源绑定。

**Tech Stack:** Java21、Groovy AST、既有 SqlSession/ScriptPolicy、Vue3、Vitest。

## 运行器合同

新增 `com.lingye.server.transform.BusinessGroovy`：
- static boolean supports(String script)：识别含 import 或 class 的业务脚本。
- static void validate(String script)
- static boolean usesDatabase(String script), usesHttp(String script)
- static Object evaluate(String script, Context context)
- record Context(Map<String,Object> request, Map<String,Object> params, List<Map<String,Object>> rows, String currentEnv, long deadlineNanos, Database database, GroovyResponseTransform.HttpInvoker http)
- interface Database { List<Map<String,Object>> query(String sql, Map<String,Object> params); int update(String sql, Map<String,Object> params); List<Integer> batch(String sql, List<Map<String,Object>> rows); Object transaction(int propagation, int isolation, java.util.function.Supplier<Object> body); }

类入口 invoke 的 params 为完整 Body（GET 为完整 Query），不是参数映射表；顶层脚本原 params/rows/request 不变。Script class 的实例和字段每次执行独立。支持用户给出的导入类及样例使用的 API；不能以 import 被接受冒充全部第三方库方法兼容。

## Task 1: 业务 AST 运行器

- [x] 新增 BusinessGroovy.java 与测试；先验证旧解释器拒绝用户要求，再实现独立类入口。
- [x] import 白名单、类/方法/字段、类型转换、循环/闭包、try/catch/throw、算术、集合、字符串、日期和 JSON；JDBC/事务对象是受控句柄。
- [x] 预算和超时异常不可由业务 catch 吞掉；禁止注解/依赖解析、动态反射/类加载、文件和进程访问；遍历/递归/数据大小均有界。
- [x] 合成测试覆盖所列导入与用户样例结构，不提交用户具体业务脚本。

## Task 2: JDBC 和平台集成

- [x] 新增受控业务 Database 适配器，用 SqlSession supplier 及既有 SQL policy 执行 named params/query/update/batch。
- [x] 顶层顺序事务，正式调用提交；测试/历史试跑各事务结束回滚，错误路径日志事务也回滚。嵌套 REQUIRES_NEW 不偷偷降级；不支持的传播等级明确拒绝。
- [x] 事务、语句、行数和时间预算可累计；错误/超时不授予测试通过。PostgreSQL sequence 本身不随回滚还原，需明确报告。
- [x] Platform 保存/冻结数据源/测试证明/发布/历史试跑接入，ResponseRenderer 路由 class 脚本；保持旧轻量 Groovy 回归。

## Task 3: 已批准界面补充

- [x] 按用户例外授权由 Codex 实现已批准双栏设计；仅 Groovy 的数据源改为可选依赖，JDBC脚本要求绑定，不再一律隐藏/清空。
- [x] 规范列明支持导入、入口、default/currentEnv、数据库和事务行为；逻辑由用户编辑，不预填业务写入脚本。

## Task 4: 验收

- [x] 独立单元/集成测试：类方法、导入、JSON、日期、批量与失败回滚、超时不可吞、跨请求隔离、外部调用授权、SQL空时绑定依赖及发布证明。
- [x] 合成隔离 PostgreSQL 测试正式提交、测试全部回滚、错误日志分事务；不操作用户业务库。
- [x] 前后端完整测试和构建、代码审查、同步现状和索引，更新受管服务后核对实际产物。

最终验收见 [记录](../../改造/2026-10-20-仅Groovy操作优化.md)：前端699项通过；后端全量629项出现1项既有时序断言失败，随后49项复验和打包通过，不记作一次全量全绿。
