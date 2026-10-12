# Fin：页面

交给：灵页前端 Fin
状态：页面已改连 http://127.0.0.1:18080，不再默认 localStorage。2026-10-08 21:00（UTC+8）。视觉是浅色、左侧导航、蓝色主按钮，没有用 Element Plus。新建接口不预置 SQL / JSON / 参数。发布后的调用地址和审核没做。没有 git commit。

浏览器没有配 `VITE_API_BASE` 时请求同源 `/api`（契约路径不变）。后端响应没有 CORS，所以 Vite 开发代理把 `/api` 转到 `http://127.0.0.1:18080`，没有改后端。`VITE_API_BASE` 仍可覆盖基址。Node 里直接打 18080。DELETE 204 空响应按成功处理。密码不进日志、不回显。测试连接和测试脚本失败只显示后端原因，不假装成功，也不在本地再造一条结果。结果未知不自动再请求。

第八节 WITH 实测（页面的 `testScript`，经 Vite 代理 `http://127.0.0.1:5173/api/.../test`，再由 18080 落库）：当时 `GET /api/datasources` 是 `[]`，没有已连接数据源，接口也没挂数据源，没有装数据库。HTTP 200。响应原文：`committed` false，`outcome` "failed"，`rolledBack` true，`limitExceeded` null，`outputFields` []，`message` "请先选择数据源"，`statements` 一句 `status` "failed"、`returnedFields` []、`message` "请先选择数据源"。SQL 仍是第八节原文，含 `:staffId::numeric`，没有写入本次 payload（staffId 20261008、orderId 18080）或示例值 999。同一条 `lastTest` 能用 `GET http://127.0.0.1:18080/api/apps/{appId}/endpoints/{endpointId}` 读到，不是本地假数据。测完已删掉这个应用，`GET /api/apps` 回到 `[]`。

怎么启动：

```
cd /home/box/lp/lingye/frontend
npm install
npm run dev
```

浏览器打开 http://127.0.0.1:5173 。`npm test` 5 条通过，`npm run build` 已通过。没有 git commit。

没有配 `VITE_API_BASE` 时也不再走 localStorage。应用、接口、数据源、测试连接、测试脚本、发布都走上面的 HTTP。`src/api/localStore.ts` 只留给已有的存储单测，页面不调用它。

取舍：接口下拉只列出已连接的源。连接信息一改就作废，取消编辑也不会把作废恢复。密码只在请求体里提交，查询结果和界面都不回显，代码里没有 console 输出。出参只在测试结果 `outputFields` 有值且仍对应当前配置时显示。「贴入样例」才会写入需求第八节 WITH 原文，新建页本身是空的。

页面：
1. 应用管理：先建应用，再进入应用。
2. 应用下的接口列表，新建接口。
3. 接口配置，这是重点，必须做成下面这样，不要只放一段说明：
   - 新建时名称、路径、JSON、SQL、参数都是空的。填了 JSON 示例才出现参数表，并可改类型和必填。
   - SQL 要能看出每一句：第几句、读还是写、有没有 WHERE、最多影响几行。没有 WHERE 的更新或删除，保存时就拦住。
   - 超时、最多返回行数、写入最多影响行数是可改的输入，不是写死的字。
   - 测试结果单独一块：每一句成功或失败、影响行数、实际返回字段。一句失败要写明整单已撤回。超时或断线写“结果未知”。
4. 数据源管理：测试连接、失败留住已填内容、密码不回显、被引用时删除前提示。

不要改后端契约。缺接口就写在本文件末尾，交给 Bay。先不提交 Git。

## 缺的后端接口（交给 Bay）

下面是 `src/api/client.ts` 已经按这个形状调用的契约。密码不得出现在任何查询响应里，也别写进日志。没测过的 PostgreSQL 版本不要标成兼容；库类型本期就是 PostgreSQL 12 及以上。测试脚本必须接受需求说明书第八节那份 WITH 原文：整段是一句只读，参数只有 `staffId` 和 `orderId`，`:staffId::numeric` 里的 `::numeric` 要原样保留，它是类型转换，不是另一个参数，也不能改写成示例值。

通用：

- 接口配置里的 `timeoutSec`、`maxReturnRows`、`maxAffectedRows` 都要落库，默认可以是 5、1000、1，但以请求里的数为准。
- 测试和正式调用分开。本期页面没有正式调用。测试接口的响应 `committed` 必须是 `false`，测试成功也不提交。
- 一句失败：停住后面的语句，`rolledBack: true`，整单不算通过。
- 写请求超时或断线且不能确认是否提交：对应语句 `status: "unknown"`，`outcome: "unknown"`。不要自动再执行一次。
- 超限时 `limitExceeded` 只能是 `timeout`、`maxReturnRows`、`maxAffectedRows` 之一，并在 `message` 里写明是哪一项。没超就是 `null`。
- 发布门禁只看当前这份配置是否整份测试通过。不要返回调用地址，不要做审核流。

### 应用

`GET /api/apps`

响应：`[{ id, name, code, endpointCount, createdAt, updatedAt }]`

`POST /api/apps`

请求：`{ name, code }`

响应：同上的单个应用。

`GET /api/apps/:appId`

响应：单个应用。

`PUT /api/apps/:appId`

请求：`{ name, code }`

响应：单个应用。

`DELETE /api/apps/:appId`

删掉应用及其下面的接口。响应空。

### 应用下的接口

`GET /api/apps/:appId/endpoints`

响应：`[{ id, appId, name, path, method, datasourceId, datasourceName, testStatus }]`

`testStatus`：`untested` | `passed` | `failed` | `unknown`。

`POST /api/apps/:appId/endpoints`

请求：`{ name, path, method, datasourceId, jsonExample, params, sql, timeoutSec, maxReturnRows, maxAffectedRows }`

`method` 只有 `POST` 或 `GET`。`params` 是 `[{ sourceKey, name, type, required }]`，`type` 为 `integer` | `number` | `string` | `boolean` | `null`。`sql` 原样保存，不要改写 `::numeric`。

响应：接口全文，另有 `id, appId, contentType: "application/json", testStatus, testedStamp, outputFields, lastTest, createdAt, updatedAt`。新建时 `testStatus` 为 `untested`，`outputFields` 为空，`lastTest` 为 `null`。不要预置 SQL。

`GET /api/apps/:appId/endpoints/:endpointId`

响应：同上全文。

`PUT /api/apps/:appId/endpoints/:endpointId`

请求同创建。配置相对上次测试有变化时，把 `testStatus` 打回 `untested`，清掉 `outputFields` 和 `lastTest`。`sql` 仍原样保存。

`DELETE /api/apps/:appId/endpoints/:endpointId`

响应空。

`POST /api/apps/:appId/endpoints/:endpointId/test`

请求：`{ method, datasourceId, sql, params, payload, timeoutSec, maxReturnRows, maxAffectedRows }`

`payload` 是本次请求 JSON，不是配置时的示例值。示例值不能写进 SQL。

必须能原样执行第八节那份 WITH。参数只绑定 `staffId`、`orderId`。`::numeric` 保留。

响应：

```json
{
  "committed": false,
  "outcome": "passed",
  "rolledBack": false,
  "limitExceeded": null,
  "outputFields": ["manualrecovery"],
  "message": "",
  "statements": [
    { "index": 1, "status": "success", "affectedRows": 0, "returnedFields": ["manualrecovery"], "message": "" }
  ]
}
```

`statements[].status`：`success` | `failed` | `unknown` | `skipped`。失败时 `outcome` 为 `failed`，`rolledBack` 为 `true`，后面的句子不要报成功。`outputFields` 只放这次实际返回的列，没通过就空数组。不要用 JSON 示例凑出参。

同时在服务端拒绝：没有 WHERE 的 UPDATE/DELETE、SELECT 或 RETURNING 的星号、重复列名、没写列名的 INSERT、DDL（CREATE/DROP/ALTER/GRANT/REVOKE/TRUNCATE）、脚本里的 BEGIN/COMMIT/ROLLBACK、GET 里的写入、Groovy 或别的脚本语言、把嵌套 JSON 当 SQL。这些拒绝不要当成测试通过。

`POST /api/apps/:appId/endpoints/:endpointId/publish`

当前配置没有整份测试通过时：`{ "ok": false, "blocked": true, "message": "整份脚本还没测过，不能发布。" }`（未通过、结果未知也要拦住，并说明原因）。

已通过时只表示门禁打开：`{ "ok": true, "blocked": false, "message": "..." }`。不要带调用地址，不要进入审核。

### 数据源

`GET /api/datasources`

响应不要密码：`[{ id, name, dbType, host, port, database, schema, username, options, status, references, createdAt, updatedAt }]`

`dbType` 固定 `postgresql`。`status`：`untested` | `connected` | `stale`。`references`：`[{ appId, appName, endpointId, endpointName, path }]`。

`POST /api/datasources`

请求：`{ name, dbType, host, port, database, schema, username, password, options }`

连上即可保存，不要扫表。响应同列表单项，不含密码。没测成功就不要标 `connected`。

`GET /api/datasources/:id`

响应同上，不含密码。编辑回显也不要带密码。

`PUT /api/datasources/:id`

请求同上，`password` 空字符串表示不修改。地址、端口、库名、Schema、用户名、密码、类型、连接选项任一变了，状态改为 `stale`，不能再当已连接，也不能被接口选中，直到重新测试成功。响应不含密码。

`POST /api/datasources/:id/invalidate`

用户一改连接信息就调用。把上次成功立刻作废，响应为 `stale` 的数据源，不含密码。

`POST /api/datasources/test-connection`

请求：`{ id, name, dbType, host, port, database, schema, username, password, options }`。编辑时密码可以不传，表示用已保存的密码。

成功：`{ "ok": true }`。失败：`{ "ok": false, "reason": "具体原因" }`。失败不要让调用方丢掉已填字段。不要把密码写进日志。

`GET /api/datasources/:id/references`

响应：引用这个源的接口数组。没有则为 `[]`。

`DELETE /api/datasources/:id`

有引用且没有 `force=true` 时返回 409：`{ "deleted": false, "references": [ ... ] }`。

`DELETE /api/datasources/:id?force=true` 在调用方已经向用户展示过引用之后才真正删除。响应：`{ "deleted": true, "references": [ ... ] }`。
