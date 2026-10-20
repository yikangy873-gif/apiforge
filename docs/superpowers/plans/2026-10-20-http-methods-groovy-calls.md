# PUT/DELETE 与 Groovy 外部接口调用实施计划

> 按 subagent-driven-development 分离解释器/网络实现及整合审查；前端必须使用实际 agy CLI。用户已要求实现并确认同时支持无 SQL 和 SQL 后调用，不再询问是否继续。

**Goal:** 现有接口编辑页支持 GET、POST、PUT、DELETE；Groovy 可转换请求再调用 HTTP，也可合并 HTTP 响应后返回，SQL 可选。

**Architecture:** 沿用 script 模式和 responseScript，空 SQL 时跳过数据源/事务，非空 SQL 保留原执行链。解释器增加 request、params 和受控 http.request；只允许部署明确列出的 HTTP origin，无任意 Groovy 网络权限。测试真实外部调用必须显式选择，发布请求正常执行；外部操作不宣称可回滚，不自动重试。

**Tech Stack:** Java21、现有 Groovy AST 白名单解释器、JDK HttpClient、Vue3、Vitest、JUnit。

## 使用合同

```groovy
def result = http.request([
    method: 'POST',
    url: 'https://partner.example/orders',
    body: [orderId: request.body.orderId]
])
return [code: 200, data: result.body]
```

SQL 后调用使用相同脚本，rows 为最后一个 SQL 结果集；无 SQL 时 rows=[]。request 包含 body/query/headers，params 为已绑定参数；http.request 返回 status/headers/body，JSON 自动编码和解析，文本响应为字符串。入站 GET 仅可发出 GET。纯脚本结果和旧返回脚本一样限对象、数组或 null。

## 1. 请求方法与整合（根任务）

Files: contract/Platform.java、ContractServer.java、openapi/OpenInvokeController.java、PublishedRouteHandlerMapping.java、sql/SqlAnalysis.java；新增 ExtendedHttpMethodTest.java。

- [ ] 先用 PUT/DELETE 保存、测试、发布、两种路径、JDK/Boot 实际 HTTP 请求验证现有限制确实失败。
- [ ] 保存、SQL分析和两种HTTP入口允许四方法；GET保持只读，PUT/DELETE按JSON body绑定，不改变管理端DELETE。
- [ ] 验证修订/发布路由和调用日志保留原方法，不将PUT/DELETE归一成POST。

## 2. 受控 Groovy HTTP（独立实现）

Files: transform/GroovyResponseTransform.java、新增 transform/GroovyHttpClient.java 及对应测试。

- [ ] 先测试 request/params、预处理后HTTP、HTTP后映射、JSON特殊字符、超时/超限/取消/调用数量、非允许地址与重定向拒绝。
- [ ] 保留 AST 解释器，新增 RuntimeContext(request,params,http,deadlineNanos)、HttpInvoker.request(Map)；旧evaluate方法继续可用，requiresHttp(script)用于检测真实调用需求。
- [ ] GroovyHttpClient实现AutoCloseable，提供Settings.configured()及invoker(deadlineNanos,allowCalls,readOnly)。HTTP仅允许精确origin，禁用重定向、自动重试和任意系统/文件操作，控制连接/整体超时、头部、请求/响应体和最多4次调用。
- [ ] 测试一律使用本机临时HTTP服务，不调用生产地址。规格审查通过后做质量审查。

## 3. 执行链与发布历史（根任务）

Files: Platform.java、ResponseRenderer.java、ParameterPolicy.java及脚本/PG/HTTP专项测试。

- [ ] 纯脚本无需SQL或数据源；正常请求、草稿测试、历史试跑、发布快照、恢复、Redis调用统一执行同一脚本。
- [ ] SQL后转换传入原请求和绑定参数；HTTP仅执行一次，不在序列化/记录日志时重复调用。
- [ ] test请求字段allowExternalCalls默认false，未显式允许则在执行前拒绝HTTP脚本；历史试跑同样需要选择且不解锁当前草稿。纯脚本标记事务not_applicable；外部副作用提示独立于SQL事务状态。
- [ ] 原有SQL绑定、测试证明、数据源变更失效、大小及超时预算保持；纯脚本采用无数据源测试证明，配置变化仍失效。

## 4. 编辑器（实际 agy CLI）

Files: frontend/src/types.ts、api/client.ts、publishedContract.ts、publishedState.ts、EditorView.vue、editor组件和相关测试。

- [ ] 方法下拉增加PUT更新/替换、DELETE删除，端到端类型/解析/发布展示/实际调用保留四方法。
- [ ] SQL留空时允许保存、测试和发布有效Groovy，无数据源要求；纯脚本参数可手工维护，不依赖SQL占位符。
- [ ] 当前返回脚本区域说明request/params/rows/http.request，给出前后数据转换示例，不增加管理页面。
- [ ] 当前及历史测试区提供真实HTTP调用选择；明确外部操作不可回滚，切换接口/关闭测试区清除选择；不自动开启，不持久化授权。
- [ ] 先行为测试再实现，完整Vitest及类型/构建验证。

## 5. 验收与记录

- [ ] 根任务独占server/target运行专项及完整verify；前端独立测试/构建，浏览器真实操作只用临时合成应用和测试服务。
- [ ] 规格及质量审查；确认外部失败不误记SQL事务结果、无重复HTTP、无超限缓冲、GET只读、无真实生产调用。
- [ ] 更新有效合同、项目现状和计划索引，清楚记录测试范围及部署origin配置。保留本轮前的独立文件MVP，无文件接口配置功能回归。
- [ ] 本机更新先核对受管进程和产物；验收后关闭本次临时浏览器/服务，保留正常应用及数据。

Commands: `LC_ALL=C LINGYE_PG_BIN=/opt/homebrew/opt/postgresql@16/bin /Users/yangyikang/tools/apache-maven-3.9.9/bin/mvn -f server/pom.xml verify`; `npm --prefix frontend test -- --run`; `npm --prefix frontend run build`; `git diff --check`。

## 2026-10-20 验收回执

实现已落地：接口配置、SQL 分析、发布合同、管理台调用链和旧 API 均支持 GET/POST/PUT/DELETE；Groovy 可通过 `request`、`params`、`rows` 和受控 `http.request` 完成请求前组装、外部调用及响应后拼接。纯 Groovy 可不配置数据源，SQL + Groovy 保留原 SQL 执行链。测试入口默认拒绝外部调用，当前测试和历史版本试跑都需要本次明确勾选，授权不持久化。

验证结果：

- 前端 Vitest：57 个测试文件、690 个测试通过。
- 前端构建：`vue-tsc --noEmit && vite build` 通过；仅有产物 chunk 大小提示。
- 后端专项：Groovy 响应转换 15、HTTP 客户端 16、Groovy 合同 4、请求方法流程 4、SQL Agent 45 均通过。
- 后端完整 `mvn verify` 使用本机 PostgreSQL 隔离实例复跑，共 601 项测试、0 失败/错误/跳过；测试期间的数据库连接池和临时实例已由测试框架关闭。外部 HTTP 仅使用测试内临时服务，没有访问生产地址。
