# 公共 Agent 单实例部署

本目录包含独立服务与管理台的 Dockerfile、Compose、Nginx、初始化 SQL 及无秘密的 `env.example`。构建上下文是仓库根目录；Dockerfile 专属 ignore 文件限制复制范围，排除本地数据、秘密、日志及依赖产物。当前仅完成源码和静态检查，本机没有 Docker，未验证镜像构建、`docker compose config`、容器运行或容器恢复。

## 准备配置

目标环境需要 Docker Engine / Docker Desktop 和 Compose v2。生产使用受信 TLS 入口，将外部 HTTPS 请求转发至宿主机 `127.0.0.1:18181`；管理台和 `/admin`、`/v1` API 使用同一个外部 origin。代理应保留浏览器 `Origin`，并对管理面限制访问。示例 Nginx 不终止 TLS，不能直接当公网 HTTPS 入口。

以下命令从仓库根目录执行，只在计划部署时运行：

```bash
umask 077
mkdir -p agent-service/.local
cp deploy/agent-service/env.example agent-service/.local/deploy.env
chmod 600 agent-service/.local/deploy.env
```

在受保护编辑器中填写 `deploy.env`；不要覆盖已有配置文件。用户名自定、管理员密码 12–1024 字符，专属 PostgreSQL bootstrap 管理员与应用角色使用两个不同的随机密码。用 `openssl rand -base64 32` 生成一次 `AGENT_MASTER_KEY` 并安全保存；不能在每次启动时重生，也不能使用业务系统的主密钥。避免将真实秘密粘贴进工单、命令行参数、日志或聊天。

`AGENT_PUBLIC_ORIGIN` 必须是用户打开的精确 HTTPS origin，例如 `https://agents.example.internal`，`AGENT_COOKIE_SECURE=true`。`AGENT_ALLOWED_ORIGINS` 是允许访问的模型目标 origin，包含协议、主机和端口；空白将拒绝所有模型目标。它不是管理台 CORS 列表。应只放受信模型服务，并在部署网络限制不必要的出站访问。

此文件是 Compose dotenv 格式，不是要求 `source` 的 shell 脚本。含 `$`、`#` 或空格的值用单引号保持字面含义，密码管理器应避免生成带单引号或换行的值；勿打印展开后的 Compose 配置。Compose 环境变量仍可被宿主机 Docker 管理员查看，应把宿主机和配置文件按秘密边界保护。前端构建参数不接收任何秘密。

```bash
export AGENT_DEPLOY_ENV="$PWD/agent-service/.local/deploy.env"
agent_compose() {
  docker compose --env-file "$AGENT_DEPLOY_ENV" -f deploy/agent-service/compose.yaml "$@"
}
agent_compose config --quiet
agent_compose build
agent_compose up -d
agent_compose ps
curl --fail http://127.0.0.1:18181/health/ready
```

默认 Compose project 是 `shared-agent`；数据卷为该 project 的 `shared_agent_data`。数据库不发布宿主机端口，仅挂接内部 database 网络；服务连接 database 和 application 网络，允许访问指定模型；只发布管理台的 loopback 端口。若改变 project 名，将得到另一套数据卷，不代表旧数据被迁移。

PostgreSQL entrypoint 仅在空数据卷执行 `init-database.sql`：建立 `shared_agent` 专库及非超级用户应用角色，`shared_agent_owner` 只用于 bootstrap。后续修改 dotenv 中的数据库密码不会自动修改已有角色密码，应执行受控数据库密码轮换并同步服务配置；不要通过删除卷来解决鉴权失败。

首次 Java 启动由 Flyway 执行应用 schema 迁移；健康检查通过后再登录管理台，配置模型、执行两项测试并启用，最后注册接入系统及 scoped Agent 配置。供应商连通性与 SQL 实际执行均不是 `/health/ready` 的含义。

## 单实例升级与迁移

首版必须只有一个 `agent-service` 实例写入这套数据库。任务调度、取消、全局并发限制和管理员会话依赖进程内状态，数据库没有分布式任务认领或租约。不要 `--scale agent-service=2`、跨主机共享此专库运行两份服务，或启用新旧实例并行的滚动升级。

升级前停止接入方发起新任务，等待现有任务结束或明确取消，并完成数据库与主密钥备份。可预先构建镜像；切换时先 `agent_compose stop console agent-service`，保留 PostgreSQL 和数据卷，再使用新版本 `agent_compose up -d`。检查 Flyway 与 readiness，登录验证后再恢复入口。未完成任务重启后会标记 `interrupted`，不自动重试；用户需明确发起新任务。

不手工修改已应用的 Flyway 脚本或 schema history。未来变更用新的版本化迁移。数据库迁移失败时保持服务停止并分析错误；不要假定旧 JAR 能读新 schema。回退必须使用兼容版本，必要时在空专库恢复升级前备份并配套原主密钥，确认恢复后再切换。PostgreSQL 16 的逻辑 dump 可作为升级/迁移输入，但跨大版本升级仍应在新目标演练；不要跨大版本直接复制 `PGDATA`。

跨主机迁移也使用空专库逻辑恢复、原主密钥和受保护配置。仅搬 Java/前端产物不包含服务状态；复制工作树或容器 writable layer 不能替代数据库和主密钥备份。更新域名时同步 `AGENT_PUBLIC_ORIGIN`、TLS 入口和接入方 URL，服务凭据不放跳转链接。

## 数据库备份

以下命令沿用前面的 `agent_compose` 函数，不将数据库密码放入命令参数：

```bash
umask 077
mkdir -p agent-service/.local/backups
AGENT_BACKUP="$PWD/agent-service/.local/backups/shared-agent-$(date -u +%Y%m%dT%H%M%SZ).dump"
agent_compose exec -T db sh -ec '
  export PGPASSWORD="$AGENT_DB_PASSWORD"
  exec pg_dump -Fc --no-owner --no-acl --no-password \
    -h 127.0.0.1 -U shared_agent -d shared_agent
' > "$AGENT_BACKUP"
test -s "$AGENT_BACKUP"
chmod 600 "$AGENT_BACKUP"
```

只有 `pg_dump` 返回成功且文件非空才保留为有效候选备份；单独执行后面的 `test` 不能替代检查 dump 退出码。数据库一致性快照仍可能包含生成中的任务，恢复后会被标记中断。要求业务时点一致时，先暂停新任务并等当前任务完成。

dump 含模型密文、调用方凭据摘要、配置、任务结构快照及 Flyway 历史，但不包含 `AGENT_MASTER_KEY`、管理员环境配置或数据库角色密码。将原主密钥独立托管，记录与备份的对应关系；将恢复所需配置和角色密码存入秘密管理器。离机保留、校验和与定期恢复演练由部署方实施。不能仅备份 dump，也不能把主密钥只留在数据库同一卷。

## 恢复到空专库

1. 在隔离目标准备**新的空数据卷**和兼容程序版本。恢复服务配置中的原主密钥；数据库 bootstrap / app 密码可以是新目标的新值。先仅执行 `agent_compose up -d db`，等待数据库健康。确认该 project / 卷不属于现用实例。
2. 入口保持关闭，Java 与管理台暂不启动。将 dump 恢复到初始化脚本建立的空 `shared_agent` 库：

```bash
agent_compose exec -T db sh -ec '
  export PGPASSWORD="$AGENT_DB_PASSWORD"
  exec pg_restore --exit-on-error --single-transaction --no-owner --no-acl \
    --no-password -h 127.0.0.1 -U shared_agent -d shared_agent
' < /absolute/path/to/protected-backup.dump
```

3. 检查恢复成功，再启动单个 `agent-service` 和 `console`。已有对象冲突时停止排查，不向现用数据库加 `--clean`。恢复不会复制 PostgreSQL 超级用户角色，应用仍以专属非超级用户连接。
4. 验证 Flyway、readiness、管理员登录、连接配置读取与原模型密钥可用于连接测试、client/tenant 配置，以及重启后没有自动重新调用模型。模型测试可能计费，使用获准的测试连接。确认后才开放入口，最后移走恢复材料。

演练应有可核验的结果，不能把 `pg_restore` 退出 0 等同于模型密钥已恢复。此仓库目前未执行容器恢复演练。

## 主密钥丢失或更换

AES-GCM 模型密文无法靠数据库备份反推出原主密钥。优先从秘密管理器恢复对应的原 `AGENT_MASTER_KEY`；不要反复随机生成 key 尝试解密。服务启动时会解密已有模型密钥做检查；主密钥格式错误或与已有密文不匹配都会导致启动失败，不能先用新 key 启动再进入管理台修改旧密文。

若原主密钥确实不可恢复，原模型 API Key 也不能从本系统取回。目前没有原地清除旧密文或重加密工具。保持调用入口关闭，备份并保留旧专库；建立一套全新的空专库，生成并托管新主密钥，以新库启动单实例。在管理台重新建立模型连接、输入供应商密钥、完成两项测试，再建立接入系统和 scoped Agent 配置。新接入凭据与模型标识需要同步更新到各业务后端后才能重新开放入口。不要把旧 profiles 密文复制到新库；旧任务不自动重放。这是重新初始化服务，不是恢复旧密钥；供应商密钥也遗失时需向供应商重新签发。

目前没有批量主密钥轮换/重加密工具；主密钥更换须另行安排有原密钥参与的受控迁移或新库重新初始化，并更新独立备份。管理员登录和 client 凭据摘要不依赖该 AES 主密钥，但原始接入凭据只展示一次，遗失时需在管理台轮换并更新调用方后端。怀疑密钥泄露时，还应撤销相应供应商/接入凭据。

禁止用 `docker compose down -v` 当普通停机或升级操作，它会删除数据卷。正常停机用 `agent_compose stop`，再次启动沿用同一 project、卷和主密钥。
