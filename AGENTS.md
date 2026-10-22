# 项目协作与接手入口

## 先读什么

- 先读 `docs/项目现状.md`，再读 `docs/计划索引.md`；按任务选择前后端交接和具体合同。
- 公共 Agent / SQL Agent 任务还须读 `docs/superpowers/plans/2026-10-15-shared-agent-service.md`、`docs/superpowers/plans/2026-10-15-sql-agent.md` 和 `agent-service/contracts/workbench-adapter.md`。对话流程追加读 `2026-10-15-sql-agent-conversation.md`（同计划目录）。
- 当前说明以项目现状和源码为准；有日期的验收、回执、暂停记录只证明当时状态。未完成计划保留在计划索引，不因旧清单未勾选就重复开发已完成功能。
- 开工核对 `git status --short --branch`、近期提交和实际进程。2026-10-15 整理时主目录为 `main / 4d164f8`，这只是快照，不是固定起点。

## 当前范围与分工

- 当前仓库是 SQL 接口配置平台，含公共 Agent 服务和独立模型管理台。公共 Agent 一期已合入主分支并在本机运行；灵页 Vue Agent 属第二阶段，尚未接入，不自动开展其改造。
- 模块边界：后端 `server/`，公共 Agent `agent-service/` 与 `deploy/agent-service/`，前端 `frontend/` 与模型管理台 `agent-console/`；公共合同与集成跨模块时由一个整合步骤收口。由谁、用什么工具实现属于个人本地约定，写在被 Git 忽略的 `AGENTS.local.md`（可能不存在），不入库。
- 同一共享文件由一个整合步骤修改；保留其他会话未提交文件。不得对主目录执行破坏性的 reset、clean 或无差别 stash。
- 独立工作树 `/Users/yangyikang/.codex/worktrees/shared-agent-phase1/lingye` 和备份均保留。主目录 `/Users/yangyikang/lp/lingye` 接收已验证提交，通过 Git 对齐，不整目录覆盖共享文件。两处 HEAD 可能不同，使用前分别核对。

## 已有授权与运行保护

- 用户于 2026-10-15 完成隔离验收后明确授权“提交主分支，运行最新版本验收”。该授权取代历史计划中的暂停、禁止提交和禁止重启限制；仅限已授权工作的本机开发验收，不代表生产部署或推送远端授权。
- 更新服务前核对实际 PID、启动命令、目录、监听端口及 LaunchAgent 托管情况；保留现有 PostgreSQL、业务数据目录、master.key 和 catalog.env。不得凭陈旧 PID 文件或端口批量停止进程。
- 本机后端可能使用 `LINGYE_CLASSES_DIR` 指向已验证 release；Git HEAD、`target/classes` 与实际运行产物需分别核对，不能仅编译或看提交就声称服务已更新。
- SQL 工作台 Agent 当前仅支持本机单用户开发模式。部署前接统一登录与真实租户授权；不得自动执行、保存或发布 Agent 生成的业务 SQL。应用仅回填当前草稿，测试、保存、发布各走原有显式流程。
- 公共 Agent 是单实例服务；不允许多个实例共用专库运行。`ready` 是静态校验结果，`runtimeVerified=false`，不等于业务执行正确。
- 密钥及私有运行配置留在被忽略的受保护本地目录，不写 Git 或浏览器存储。模型地址白名单使用用户明确提供的地址，不启用通配符。
- 屏幕控制按需启用。验收后关闭本次屏幕控制服务及自动化测试浏览器，检查进程已退出；保留用户的 Codex 主程序、正常浏览器和供用户验收的应用服务。

## 完成时维护

- 变更影响现状、入口、合同或待办时，同步更新对应文档；新进展补到验收记录，避免只追加日志却让首页长期过时。
- 历史测试数量必须带来源和范围，不写成当次复跑结果；文档整理核对链接、路径、差异和计划保留情况即可，不为改文档启停服务或调用真实模型。
