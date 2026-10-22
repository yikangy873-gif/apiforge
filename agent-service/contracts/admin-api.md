# Public Agent console contract v1

All requests same-origin, JSON. Server defaults 18180. The integrated workbench on 5173 proxies /admin/v1 to 18180 behind a loopback/Host/Origin guard. The legacy standalone console on 5180 remains source-compatible but is no longer the workbench navigation target.
Errors: HTTP status with {code,message,requestId}. Response lists are bare arrays. Timestamps ISO UTC.

## Auth

2026-10-16: explicit `AGENT_ADMIN_MODE=local-single-user` enables passwordless development access. Requires a loopback `AGENT_PUBLIC_ORIGIN`, loopback socket peer and matching local Host; Origin remains checked. GET session returns `{username,mode:"local-single-user",csrfToken}` without a login form. Writes still require `X-CSRF-Token`; browser memory only. Default mode remains authenticated sessions for other deployments. This is not production identity/tenant authorization.

## Read-only SQL specification

- GET `/admin/v1/sql-specification` → `{scope:"global",readOnly:true,contractVersion:"sql.generate.v1",prompt:string}`.
- `prompt` is returned directly from the generation system-prompt source. It is not user editable and has no PUT/POST operation.
- Workbench sidebar order after 调用日志: SQL 规范, 模型管理. No specification tab inside endpoint editor.

## Session-mode authentication
- POST /admin/v1/session {username,password} -> {username,csrfToken}; HttpOnly SameSite=Strict session cookie. No hardcoded default login.
- GET /admin/v1/session -> {username,csrfToken} or 401.
- DELETE /admin/v1/session -> 204.
- Every authenticated mutating request sends X-CSRF-Token from session response. Keep session/CSRF only in memory. Never store passwords, tokens or keys in localStorage.

## Model connections
- GET /admin/v1/model-connections -> Connection[]
- POST /admin/v1/model-connections -> Connection (201)
- PUT /admin/v1/model-connections/{id} -> Connection (optimistic version required)
- DELETE /admin/v1/model-connections/{id}?version=N -> 204; 409 when default/in use.
- POST /admin/v1/model-connections/{id}/test {kind:"connection"|"output"} -> {passed:boolean,message:string,latencyMs:number}; expected provider errors returned passed:false. Uses saved config only.
- POST /admin/v1/model-connections/draft-test {kind, id?, protocol, baseUrl, modelId, authMode, apiKey?, clearApiKey?, outputMode, timeoutSec, maxOutputTokens, reasoningEffort} -> same result. Probes the unsaved form configuration (test first, then save); persists nothing. Blank apiKey with id uses the stored key. A pass is kept in memory for 15 minutes; when both kinds passed, saving exactly that configuration (same profile, probed fields and effective key) records connectionTest/outputTest as passed, so an enabled connection can switch models without being disabled first.

Connection write: {name,protocol:"chat_completions"|"responses",baseUrl,modelId,authMode:"bearer"|"none",apiKey?:string,clearApiKey?:boolean,outputMode:"json_schema"|"json_object"|"text",timeoutSec:5..45,maxOutputTokens:256..16384,reasoningEffort:""|"low"|"medium"|"high",enabled:boolean,version?:number}.
Connection read: same nonsecret fields plus {id,credentialConfigured:boolean,connectionTest:"untested"|"passed"|"failed",outputTest:"untested"|"passed"|"failed",testedAt:string|null,version:number}. NEVER returns apiKey. Blank/omitted apiKey on edit preserves stored secret; clearApiKey explicit clears. Updates invalidate tests if connection/generation configuration changes. Cannot enable without passing both tests on current configuration.

## Clients
- GET /admin/v1/clients -> Client[]
- POST /admin/v1/clients {name,tenantIds:string[],modelProfileIds:string[],enabled:boolean,maxConcurrent:1..2} -> {client:Client,credential:string}; credential shown ONCE with copy and close.
- PUT /admin/v1/clients/{id} {name,tenantIds,modelProfileIds,enabled,maxConcurrent,version} -> Client.
- POST /admin/v1/clients/{id}/rotate {version} -> {client:Client,credential:string}.
- DELETE /admin/v1/clients/{id}?version=N -> 204; rejects enabled/default active references.
Client: {id,name,tenantIds,modelProfileIds,enabled,maxConcurrent,agentIds:["sql-interface"],version,createdAt}.
Vue agent is unavailable; no activation or Vue controls.

## Agent configuration
- GET /admin/v1/agents -> [{id:"sql-interface",name:"SQL 接口 Agent",available:true,contractVersion:"sql.generate.v1"}].
- GET /admin/v1/agents/sql-interface/settings -> Setting[]
- PUT /admin/v1/agents/sql-interface/settings {clientId,tenantId,modelProfileId,enabled,version?:number} -> Setting.
Setting: {clientId,tenantId,modelProfileId,enabled,version}. Only client-authorized enabled & tested connections accepted.
Do not save an unscoped global default. Agent page chooses client + tenant, then model connection.

## Tasks
- GET /admin/v1/tasks -> [{id,clientId,tenantId,actorId,agentId,status,createdAt,updatedAt,errorCode}]; no private context/proposal shown to platform administrator.
- POST /admin/v1/tasks/{id}/cancel -> 204.
- GET /health/live -> {status:"UP"}.

## Design
Use docs/设计/2026-10-15-公共Agent-模型配置设计.png as visual reference. Standalone 公共 Agent 服务 console, navy sidebar 模型服务 / Agent 配置 / 接入系统 / 任务记录. Model page list + editing drawer; real API, no fake success/demo model records. Empty states, loading/errors, keyboard and narrow view support. On model page SQL Agent binding is a link to Agent configuration because defaults are scoped per client+tenant. Secret input starts empty on edit with 已配置 status; no reveal of stored keys.

## 版本与测试补充

每次模型测试完成都会递增 Connection.version；前端随后 GET 列表刷新状态和版本。测试失败自动 enabled=false。修改协议、地址、模型、认证/密钥、输出模式、超时、token或推理配置会清除两项测试，须 enabled=false 保存、重测，再启用。仅修改名称或启停不清测试。新建 Agent setting 可省略 version 或传0。
