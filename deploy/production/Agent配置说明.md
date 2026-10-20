# 公共 Agent 配置说明

实际模板仍为 [deploy/agent-service/env.example](../agent-service/env.example)，对应[现有 Compose](../agent-service/compose.yaml)。本文件补充中文解释，不修改模板、镜像或运行行为。

| 字段 | 用途 / 填写要求 |
| --- | --- |
| `AGENT_ADMIN_USERNAME` | 独立管理台管理员用户名；没有默认通用账号 |
| `AGENT_ADMIN_PASSWORD` | 管理员密码，12–1024 字符，使用秘密管理器保存 |
| `AGENT_MASTER_KEY` | 随机 32 字节的标准 Base64 主密钥；迁移恢复必须保留原值，与平台主密钥独立 |
| `AGENT_DB_ADMIN_PASSWORD` | PostgreSQL 引导管理员密码 |
| `AGENT_DB_PASSWORD` | 非超级用户应用账号密码，应与引导管理员密码不同 |
| `AGENT_ALLOWED_ORIGINS` | 精确模型目标 origin 列表，含协议、主机、端口；不是管理台 CORS 白名单；空值拒绝全部模型目标 |
| `AGENT_PUBLIC_ORIGIN` | 浏览器访问管理台的精确 HTTPS origin，不含路径 |
| `AGENT_COOKIE_SECURE` | 生产应为 `true`，配合 HTTPS |
| `AGENT_BIND_HOST` | 管理台映射宿主机地址，模板默认 `127.0.0.1` |
| `AGENT_CONSOLE_PORT` | 管理台映射端口，默认 18181 |

`AGENT_DB_URL`、`AGENT_DB_USER`、`AGENT_PORT` 已由现有 Compose 设定。`AGENT_ADMIN_MODE` 默认会话登录；不要将开发环境的 `local-single-user` 放到生产。模型 API Key 在已认证管理台中录入，以密文保存在专库，不放前端构建参数或浏览器存储。

dotenv 含 `$`、`#` 或空格的值使用单引号，避免单引号和换行歧义；配置文件权限设为 600。只执行 `docker compose config --quiet` 做配置检查，不打印展开后的配置。

专库角色密码不会因 env 文件改值而自动轮换。主密钥丢失也无法从数据库还原；不能用新密钥反复启动旧密文库。备份和单实例升级步骤见[Agent 部署手册](../agent-service/README.md)。
