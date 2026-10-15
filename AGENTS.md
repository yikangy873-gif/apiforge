# 公共 Agent 第一阶段协作约定

- 第一阶段范围：公共 Agent 服务、独立模型管理台、SQL 工作台 Agent；灵页 Vue Agent 暂不动。先读 `docs/superpowers/plans/2026-10-15-shared-agent-service.md` 与 `2026-10-15-sql-agent.md`。
- 用户于 2026-10-15 完成隔离验收后明确授权“提交主分支，运行最新版本验收”。该授权取代本轮历史计划中的暂停、禁止提交及禁止重启限制；仅运行本机开发验收版，不代表生产部署或推送远端授权。
- 独立工作树 `/Users/yangyikang/.codex/worktrees/shared-agent-phase1/lingye` 和备份均保留。主目录 `/Users/yangyikang/lp/lingye` 接收已验证的本任务提交。基线链为 `145a6a7 → 74cb9bc → 70e9b96`，通过 Git 对齐，不整目录覆盖旧共享文件。
- Codex 负责 `agent-service/`、`deploy/agent-service/`、`server/` 接入层、公共合同与集成。前端 `agent-console/` 和 `frontend/` 由用户指定的实际 agy CLI 处理，显式设置任务工作目录；无前端源码修改时可直接运行验证。
- 同一共享文件由一个整合步骤修改；保留其他会话未提交文件。不得对主目录执行破坏性的 reset、clean 或无差别 stash。
- 更新服务前核对实际 PID、启动命令、目录和监听端口；保留现有 PostgreSQL、业务数据目录、master.key 和 catalog.env。不得凭陈旧 PID 文件或端口批量停止进程。
- SQL 工作台当前仅支持本机单用户开发模式。部署前接统一登录与真实租户授权；不得自动执行、保存或发布 Agent 生成的业务 SQL。
- 密钥及私有运行配置留在被忽略的受保护本地目录，不写 Git 或浏览器存储。模型地址白名单使用用户明确提供的地址，不启用通配符。
- 屏幕控制按需启用。验收后关闭本次屏幕控制服务及自动化测试浏览器，检查进程已退出；保留用户的 Codex 主程序、正常浏览器和供用户验收的应用服务。
