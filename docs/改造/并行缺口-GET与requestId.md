# 并行缺口：GET query 绑定 + requestId（阶段5期间）

时间：2026-10-09（Asia/Taipei）  
执行：Bay（自写 Java，未用 Codex）

## 背景

- catalog / 元库：`staff_query`「按员工编号查询」`/staff/by-id` **仍为 POST**（未改员工配置）。
- 契约 `03-接口契约.md` §3：正式调用 GET 参数来自 query；POST/PUT/PATCH 来自 JSON body；响应可带 `requestId`（客户端可传 `X-Request-Id`）。

## 改动摘要

### 1. GET 从 query 绑定

规则（正式调用 `openInvoke`）：

| HTTP method（须与生效快照一致） | 参数来源 |
| --- | --- |
| **GET** | query string 同名键；按参数声明 `type` 把字符串转为 string/integer/number/boolean；忽略 body；未声明键忽略；同名多值取首次 |
| **POST**（等） | JSON body 顶层字段（原逻辑，类型严格，不做 query 字符串转换） |

涉及：`ParamBinder.payloadFromQuery` / `parseQuery`；`Platform.openInvoke(..., queryString)`；`ContractServer`（18080）、`OpenInvokeController`（18081）传入 query。

### 2. requestId

- **头优先**：响应头 `X-Request-Id`（缺省服务生成；客户端传入则回写）。
- **体**：失败时 Map/ObjectNode 带 `requestId`；管理成功 Map 也可带；正式成功业务外形不强制塞字段（避免污染 `data`）。

| 端口 | 实现 |
| --- | --- |
| 18080 `ContractServer` | 每请求解析/生成 + 写响应头；错误体与管理 Map 附带 |
| 18081 Boot | 既有 `RequestIdFilter`；`OpenInvokeController` 失败体补 `requestId`；管理错误仍走 `ApiError` |

共享工具：`com.lingye.server.support.RequestIds`。

## 改动文件

- `server/src/main/java/com/lingye/server/engine/ParamBinder.java`
- `server/src/main/java/com/lingye/server/contract/Platform.java`
- `server/src/main/java/com/lingye/server/contract/ContractServer.java`
- `server/src/main/java/com/lingye/server/openapi/OpenInvokeController.java`
- `server/src/main/java/com/lingye/server/bootstrap/web/RequestIdFilter.java`
- `server/src/main/java/com/lingye/server/support/RequestIds.java`（新建）
- `server/src/test/java/com/lingye/server/engine/ParamBinderTest.java`
- `server/src/test/java/com/lingye/server/contract/ContractOptimizeTest.java`（`getQueryBindingAndRequestIdHeader`）

未改：员工查询配置/SQL、16332、前端；无 git commit。

## 验收证明

- **catalog**：`by-id` method=POST → `GET .../staff/by-id?staff_id=1` 正确返回「要用 POST 调用」，且带 `X-Request-Id` + 体 `requestId`。
- **GET 绑定**（临时 method=GET 接口，测完已删）：
  - `GET http://127.0.0.1:18080/api/open/.../tmp-by-q?staff_id=1` → 200，张三；缺参 → 400「缺少参数 staff_id」+ requestId。
  - 18081 同样经本端发布后 GET query 成功，头含 `X-Request-Id`。
- **requestId**：18080/18081 管理 404、正式失败均有头；失败体有 `requestId`；客户端 `X-Request-Id: demo-req-18080` 回写成功。
- **mvn test**：32 tests，BUILD SUCCESS。
- **pid**（重启后）：18080 pid=582118（`com.lingye.server.Main`）；18081 pid=582463（`com.lingye.server.bootstrap.LingyeApplication`）。

## 说明

前端若已对 `by-id` 发 GET，需等该接口 method 改为 GET 并重新发布后，query 绑定才会命中；后端逻辑已就绪。POST body 调用不受影响。
