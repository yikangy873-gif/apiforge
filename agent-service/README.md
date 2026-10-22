# 公共 Agent 服务

独立 Java 21 / Spring Boot 4 服务，代码包为 `com.sharedagent`；使用专属 PostgreSQL 数据库和独立主密钥。`agent-console/` 是配套 Vue 管理台，公共服务构建与启动不依赖业务系统的 `server/`、`frontend/` 或 `scripts/runtime.sh`。

当前提供 `sql-interface` / `sql.generate.v1` 公共任务 API、模型连接管理、接入系统授权及按 client + tenant + agent 的配置。SQL 的 `ready` 表示通过选定结构快照的静态校验，始终 `runtimeVerified=false`；不连接业务数据库、不执行 SQL、不自动保存或发布接口。SQL 工作台适配器、独立管理台、对话与未保存草稿已合入 main 并运行本机开发验收版，未部署生产。Vue Agent 未接入。[一期集成验收](../docs/改造/2026-10-15-公共Agent一期集成验收.md) 使用模拟模型；[后续工作记录](../docs/改造/2026-10-15-SQL-Agent对话改版工作记录.md) 已记录两轮真实配置模型生成、请求 string 类型保真与隔离 PostgreSQL 执行。复杂业务矩阵和目标部署仍待验证，见 [项目现状](../docs/项目现状.md) 与 [计划索引](../docs/计划索引.md)。

首版仅支持一个公共服务实例连接一套专属数据库。内存执行队列、会话与并发配额不支持多副本；重启会使管理员会话失效，并把未完成任务标为 `interrupted`，不会自动重放模型调用。不要启动两个 Java 进程、扩副本，或对同一个数据库做新旧实例重叠的滚动升级。


## 工作台内管理（2026-10-16）

SQL 规范和模型管理整合到业务工作台左侧导航，公共 Agent 后端仍独立运行。规范是实际系统提示词的只读展示。当前本机免登录模式必须显式设置 `AGENT_ADMIN_MODE=local-single-user`、`AGENT_PUBLIC_ORIGIN=http://127.0.0.1:5173`；保留 Origin、Host、loopback 和写操作 CSRF 校验。默认会话登录模式不变，生产统一登录尚未接入。

启动脚本支持 `AGENT_SKIP_CONSOLE=1`，仅启动专库和 API，不再启动 5180 独立页面。免登录模式无需管理员用户名/密码，已有模型白名单、数据库、master.key 和模型密文继续保留。修改已有托管实例前须核对进程和托管信息，不能新开重复实例。

## 本地依赖

- Bash 3.2+、Python 3、OpenSSL、curl 和系统 `ps`；以普通用户运行，PostgreSQL `initdb` 不支持 root。
- Java 21 JDK；Maven 3.9+（容器构建使用 Maven 3.10.0）；Node.js 22 和 npm。
- PostgreSQL **16** 服务端工具：`pg_ctl`、`initdb`、`psql`、`pg_dump`；恢复另需 `pg_restore`。只安装 PostgreSQL 客户端不够。
- 运行部署静态检查另需 Python 的 PyYAML。模拟脚本测试只用 Python 标准库。

macOS 可使用已安装的 Homebrew `postgresql@16`、Java 21、Node 22；脚本会查找 `/opt/homebrew/opt/postgresql@16/bin`，Java 使用 `/usr/libexec/java_home -v 21`。Intel Homebrew 或其他位置应显式设置 `AGENT_PG_BIN` 和 `AGENT_JAVA_HOME`。不需要启动 Homebrew PostgreSQL 常驻服务。

Linux 安装 PostgreSQL 16 服务端工具和 JDK 21，并指定实际路径，例如 Debian/Ubuntu 常见的 `AGENT_PG_BIN=/usr/lib/postgresql/16/bin`。发行版仓库是否提供 16 取决于发行版；先以 `pg_ctl --version` 核对。设置 `AGENT_JAVA_HOME` 或 `JAVA_HOME` 为 JDK 21 根目录，`AGENT_MVN` 可指定不在 PATH 中的 Maven 可执行文件。无需启停系统 PostgreSQL 服务。

## 本地启动

以下命令在仓库根目录的 Bash 中执行。管理员密码通过交互读取，勿直接写在命令历史中：

```bash
export AGENT_JAVA_HOME="$(/usr/libexec/java_home -v 21)"  # macOS；Linux 换成实际 JDK 路径
# export AGENT_PG_BIN=/usr/lib/postgresql/16/bin         # Linux 示例
# export AGENT_MVN=/absolute/path/to/mvn
read -r -p 'Administrator username: ' AGENT_ADMIN_USERNAME
read -r -s -p 'Administrator password (12–1024 characters): ' AGENT_ADMIN_PASSWORD
printf '\n'
export AGENT_ADMIN_USERNAME AGENT_ADMIN_PASSWORD
# 填真实模型服务的精确 origin；留空会拒绝全部模型目的地。
export AGENT_ALLOWED_ORIGINS='https://model.example.internal:443'
bash agent-service/scripts/dev.sh start
unset AGENT_ADMIN_PASSWORD
```

这会初始化专库、构建 Java 包、安装缺失的管理台依赖并启动三个独立本地进程：

| 用途 | 地址 |
|---|---|
| 管理台 | `http://127.0.0.1:5180` |
| 公共 API / 健康检查 | `http://127.0.0.1:18180` |
| 专属 PostgreSQL / 数据库名 | `127.0.0.1:18432` / `shared_agent_dev` |

使用 `127.0.0.1` 打开管理台，与脚本的 `AGENT_PUBLIC_ORIGIN` 保持一致。Vite 代理 `/admin`、`/health`。浏览器不得持有服务调用凭据。配置修改后须停止本脚本拥有的实例，再带新环境启动；对已有实例再次运行 `start` 不会替换其环境。

```bash
bash agent-service/scripts/dev.sh status
bash agent-service/scripts/dev.sh backup
bash agent-service/scripts/dev.sh stop
```

`init` 只初始化并启动专属数据库；`stop` 保留数据、主密钥和日志。状态保存在 `agent-service/.local/dev/`，由 `owner` 文件绑定当前 checkout。数据目录、PID、启动时间及命令行身份不匹配时拒绝控制；端口占用时退出，不停止占用者。启动失败只尝试回滚本次已成功登记的进程，保留此前运行的服务；身份变化时保留该进程并报告错误。SIGKILL、断电或进程登记前中断不能保证自动回滚，须先核对 `status` 和受保护日志后人工处理，勿按端口批量杀进程。

`.local/dev/` 下 `master.key`、`database.password`、`database-admin.password` 使用 0600 权限；目录为 0700，不入 Git。已有数据库缺失原秘密文件时脚本拒绝自动生成替代秘密。迁移 checkout 时使用逻辑备份恢复，不复制 PID、owner 或正在运行的 PostgreSQL 数据目录。

## 标准构建与独立运行

```bash
export JAVA_HOME="$AGENT_JAVA_HOME"
mvn --batch-mode --no-transfer-progress -f agent-service/pom.xml verify
npm --prefix agent-console ci
npm --prefix agent-console test
npm --prefix agent-console run build
```

可直接运行构建产物，不需要业务系统运行时：

```bash
# 先在受保护的进程环境中设置下表中的必需项；数据库必须已建立。
export SERVER_ADDRESS=127.0.0.1
java -jar agent-service/target/agent-service-0.1.0-SNAPSHOT.jar
```

| 环境变量 | 含义 |
|---|---|
| `AGENT_PORT` | 默认 `18180` |
| `AGENT_DB_URL` / `AGENT_DB_USER` / `AGENT_DB_PASSWORD` | 专属 JDBC 地址、非超级用户应用角色及密码 |
| `AGENT_MASTER_KEY` | Base64 编码的随机 32 字节 AES 主密钥；稳定持久化，不能每次启动重新生成 |
| `AGENT_ADMIN_USERNAME` / `AGENT_ADMIN_PASSWORD` | 管理员登录；无默认值，密码 12–1024 字符，修改需重启服务 |
| `AGENT_PUBLIC_ORIGIN` | 浏览器使用的精确 scheme + host + port，无路径；生产必须显式设置 |
| `AGENT_COOKIE_SECURE` | 默认 `true`；本机 HTTP 开发才设 `false` |
| `AGENT_ALLOWED_ORIGINS` | 逗号分隔的模型目标 origin 白名单；空值拒绝所有目标 |

首次启动自动执行 `src/main/resources/db/migration/` 的 Flyway 迁移。应用角色只拥有此专库，不能借用业务角色。`/health/live` 表示进程可响应，`/health/ready` 检查专库；二者都不能证明模型连接可用。

## 配置模型与接入系统

管理员登录后创建模型连接，填写 Chat Completions 或 Responses 协议、实际 base URL 与模型 ID。API Key 只在管理 API 写入，AES-GCM 加密保存在专库中，读取只返回是否已配置。新建或修改连接配置时先在表单上完成连接测试和结构化输出测试，两项通过后才能保存（草稿测试证明只在内存保留 15 分钟），启用中的连接因此可以直接换模型；测试会调用配置的模型，可能计费。地址的 origin 必须属于部署白名单，修改白名单需重启。

随后创建接入系统并安全保存只展示一次的凭据，限定 tenant 和模型授权，在 Agent 配置中为该 client + tenant 选择 SQL 默认模型并启用。接入凭据只放业务后端环境。真实工作台结构读取、参数映射、应用前校验及执行测试属于接入系统，详见 [工作台适配器合同](contracts/workbench-adapter.md)。

接口细节见 [OpenAPI](contracts/openapi.yaml)、[管理 API](contracts/admin-api.md)、[任务 API](contracts/task-api.md) 和 `contracts/examples/`。

## 本地备份、恢复与检查

`dev.sh backup` 对正在运行的专库生成 PostgreSQL custom-format 逻辑备份（`backups/*.dump`），不包含主密钥、数据库角色密码或管理员配置。将 dump、原 `master.key`、必要配置分别存入访问受控的备份系统；不要只留在同一磁盘。备份含结构快照和任务数据，仍按敏感数据管理。

恢复到**全新的测试 checkout / 空专库**，不要覆盖当前数据。新 checkout 使用 `dev.sh init` 建立应用角色与空库，不启动 Java。将原 `master.key` 从安全备份恢复到新 `.local/dev/master.key`，设为 0600；保留新集群生成的数据库密码与 owner。然后使用 PostgreSQL 16 的 `pg_restore`：

```bash
export PGPASSWORD="$(cat agent-service/.local/dev/database.password)"
"$AGENT_PG_BIN/pg_restore" --exit-on-error --single-transaction --no-owner --no-acl \
  --no-password -h 127.0.0.1 -p 18432 -U shared_agent -d shared_agent_dev \
  /absolute/path/to/protected-backup.dump
unset PGPASSWORD
```

确认原开发实例已停止或使用独立测试环境，避免固定端口冲突；不要并行运行同端口的两个 checkout。首次启动恢复实例前保持外部接入关闭，使用与备份兼容的程序版本。检查 Flyway、登录、连接配置、重新测试模型以及未完成任务被中断且未自动重发，才能视为恢复验收。本轮已完成同机 PostgreSQL 16 新库与独立 JAR 的逻辑恢复验证，包括原密钥、配置与未完成任务不重发；证据见 [一期验收](../docs/改造/2026-10-15-公共Agent一期集成验收.md)。目标部署环境仍需按上述步骤单独演练，不能将同机验证视为 Docker、异机或跨版本恢复通过。

生产单实例部署、升级、容器备份恢复和主密钥丢失处理见 [部署说明](../deploy/agent-service/README.md)。

只检查部署文件和模拟脚本行为、不启动任何服务：

```bash
python3 agent-service/scripts/check-deployment.py
python3 agent-service/scripts/test-dev-script.py
```

模拟测试用临时脚本副本和假 executable 覆盖 PostgreSQL、Java、Node、网络探测与信号发送，不证明真实进程启停或容器运行。当前机器未安装 Docker；镜像构建、Compose 启动及容器恢复仍需在目标 Docker 环境验收。
