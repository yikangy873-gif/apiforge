# 公共 Agent 第一阶段暂停交接

暂停时间：2026-10-15 14:04（Asia/Taipei）。用户明确要求暂停，等待另一个会话整理并提交代码后，再通知继续。

## 工作树与操作边界

- 独立工作树：`/Users/yangyikang/.codex/worktrees/shared-agent-phase1/lingye`。
- 起点 / 当前 HEAD：`145a6a7863d208359d0dbe08d37fa481be793ec4`，detached HEAD。
- 原工作区：`/Users/yangyikang/lp/lingye`。本任务没有合回原目录，没有提交 Git、切换分支或删除文件。
- 本任务新增代码主要在 `agent-service/`、`agent-console/`、`deploy/agent-service/`。全部修改保留，尚未提交。
- 原目录其他会话的最新业务源码尚未同步到本工作树；这里既有 `server/`、`frontend/` 仍是旧提交基线，不能用于覆盖原目录。
- 保留 `.local` 日志、测试报告、构建产物与工作树。暂停没有停止现有业务前后端服务。
- 暂停前只运行过独立测试及其临时 PostgreSQL；这些测试在暂停前已经结束。本任务未启动常驻公共服务或管理台，也未启用屏幕控制/自动化浏览器。

## 已停止的工作

- `agy_console` 子代理已结束。实际 agy PID `35308` 与 wrapper `35294` 均核实退出；第二轮 CLI 收到 SIGINT，退出码 1；PTY session `52535` 已结束。
- agy conversation：`cd08ee00-adb0-4416-bce7-087706c40397`。第二轮日志：`agent-console/.local/agy-20261015-135206-*`；第一轮：`agy-20261015-132749-*`。
- `model_transport` 子代理已完成暂停交接并结束，没有未完成写入或后台服务。
- `sql_validation` 子代理已中断。最后核对时，工作台适配器源码与测试目录均未创建；没有把适配器代码合入现有后端。
- 最后进程核对：本工作树 cwd 下只有此次只读核验命令自身，没有残留 agy 或开发服务进程。

## 已完成的代码与合同

1. 独立 Java 21 / Spring Boot 4 公共服务，独立 PostgreSQL/Flyway 存储、健康接口与配置；无接口系统 Maven 依赖。
2. 管理员会话、CSRF、Origin 校验、登录限速、请求体大小与 JSON 深度/重复键/尾随内容限制；模型密钥 AES-GCM 加密、接入凭据摘要存储与轮换。
3. 模型连接 CRUD、乐观锁、两类测试、配置变更后测试失效、启用检查；接入系统租户/模型授权、按 client+tenant+agent 的默认设置。
4. Chat Completions / Responses 通信、JSON Schema/JSON/text 三种输出模式、目标 origin 白名单、响应/输出上限、超时/取消、无自动模型重试或切换。
5. SQL Agent 独立任务 API、持久化任务/幂等记录、并发和排队上限、完整资源范围的活动任务约束、取消/过期/重启中断、最多两次修复、澄清续轮。
6. SQL 严格输出合同、只读 AST/表字段/参数/输出验证；未验证语法、未知函数、数组绑定、非空运行时合同和响应外壳均阻断。`ready` 只代表静态提案可预览，`runtimeVerified=false`。
7. OpenAPI、运行时导出的 JSON Schema、8 个示例、管理/任务 API 文档和工作台适配器合同。
8. agy 已实现独立 Vue 管理台：登录、模型配置及抽屉、接入系统、Agent 设置、任务概况。第二轮行为修复已部分落盘，尚未完成验收。
9. 已写独立 Dockerfile、Compose、Nginx、环境示例、专库初始化 SQL、本地开发脚本和部署静态检查脚本；部署文档未完成。

## 已确认的验证

- 最近一次完整后端 Maven 测试通过：当时 112 项（模型 62、SQL 26、管理员权限 14、加密 3、集成 7），0 失败/错误。
- 随后补充 JSON 边界、资源唯一性/能力授权、凭据轮换后，单独重跑 `ServiceIntegrationTest`：10 项，0 失败/错误，8.785 秒。它覆盖当前后端新增变更。
- 当前 `agent-service/target/surefire-reports/` 合计 115 项绿色报告，来自上述两次运行，不能称为最后一次单独跑了 115 项全量测试。
- 集成验证使用真实临时 PostgreSQL、真实 HTTP 服务和本机模拟模型；验证持久化重启、幂等/过期、跨 client/tenant/actor 隔离、取消丢弃迟到结果、有限修复、追问续轮等。没有调用用户真实模型。
- agy 首轮由协调子代理独立复跑：6 个测试文件 / 19 项通过，TypeScript/Vite 构建通过。第二轮修改发生在这之后，当前前端尚未重新测试/构建，不应报告为最终通过。
- OpenAPI/YAML/JSON 解析、Schema 与示例、引用/路径参数/请求头检查通过；提案和澄清示例通过真实 Java 校验器。
- 部署脚本 `bash -n` 及 4 项 Python/PyYAML 静态检查通过。未运行 Docker、Compose 实际解析、镜像构建、本地 dev 启停或备份恢复。

## 明确待办

### 管理台（继续由实际 agy CLI 处理）

- 模型页接入抽屉新增 saving/saveError/updated 状态与事件，保存后保持抽屉。
- 测试后 GET 刷新连接与 version；配置变更先禁用保存、两项重测后再启用。抽屉侧已部分实现，页级接线需核对。
- Agent 设置切换 client 时清除旧 tenant；连续保存更新 version；新建 version=0。
- 客户端防重复提交、弹窗内错误和一次性凭据流程；任务取消失败提示。
- 完整核对焦点、ESC、窄屏、退出失败状态；补行为回归并重跑测试/构建和视觉验收。
- 第二轮已落盘 strictPort、焦点工具及公共弹窗接入、退出错误/窄屏/登录文案、模型抽屉版本刷新与忙碌接口，但尚未验证完整组合。

### 部署与公共服务收尾

- `agent-service/scripts/dev.sh` 两项已知问题尚未修：未设置 AGENT_ADMIN_PASSWORD 时 `${#...}` 配合 set -u 提前报错；ERR trap 不能保证 fail() 内 exit 1 触发启动回滚。
- 补 `agent-service/README.md`、部署与数据库/独立主密钥备份恢复说明；执行独立 dev 启停/恢复验证。
- Docker 本机不可用，不能宣称容器部署已验证。
- 汇总最终后端完整验证、前后端真实 HTTP 联调；用户尚未提供真实模型配置，不能声称真实供应商已连通。
- 更新两份计划的完成状态，注明能力限制和实际验收范围。

### SQL 工作台接入（尚未实现）

- 用户已选择“本机单用户开发版，部署前再接统一登录”。公共服务仍保留租户/接入系统隔离；本机后端提供固定身份，不能信任浏览器自报身份。
- 固定合同见 `agent-service/contracts/workbench-adapter.md`。计划后端仅新增 sqlagent 包，通过现有 MetadataController 共用有界缓存取得真实结构，不另建业务连接池。
- 本机适配器默认关闭，显式 local-single-user 模式；localhost/loopback 边界、精确 Origin/CSRF；服务凭据只放后端环境。生产需换成统一登录身份解析。
- 适配器准备/任务读写/取消/应用前校验、真实结构和草稿/源版本摘要、公共提案到实际 ParamRow/响应配置映射及真实 ParamBinder 校验均未实现。
- 工作台 SQL 工具栏入口、助手对话框、预览/差异/应用/一次撤销尚未实现；前端仍交给 agy。不能自动保存、执行或发布。
- 必须先核对另一个会话整理提交后的新 HEAD 和变更边界，再同步稳定业务基线到独立工作树并逐文件整合；禁止整目录覆盖原目录。
- 灵页 Vue Agent 完全未接入，保持不动。

## 继续时顺序

等待用户明确通知继续 → 核对其他会话整理后的提交/原目录状态 → 恢复 agy 第二轮未完修复 → 修部署脚本并补公共服务验收 → 在稳定基线上实施本机 SQL 工作台适配器与前端接入 → 单独审查和回归 → 按用户届时授权决定整合方式。暂停期间不得自行恢复。
