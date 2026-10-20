# HTTP 与 Groovy 运行补验

日期：2026-10-20。后端源码基线 `21691f0`；本次没有修改后端源码。

## 运行产物与服务

18080 已从文件资源旧 release 切换至 `scripts/run/backend-releases/20261020-http-groovy-21691f0/classes`，核对实际 Java 命令行，不仅核对 Git。受保护的 `scripts/run/agent-acceptance/backend.env` 仅更新 classes 路径，原文件备份保留。已刷新现有发布缓存，written=2、failed=0；管理端应用数保持 7，未执行既有业务 SQL。

本机五个应用入口均由 LaunchAgent 托管：18080 旧 HTTP、18081 Boot、18180 公共 Agent、5173 工作台、5180 模型管理台。公共 Agent 使用已有受保护启动脚本，明确 `local-single-user`，只有一个服务实例。plist、环境文件、密钥与日志不提交。PostgreSQL 16332/18432、Redis 16379 保留原进程；这些数据库依赖尚未统一为 LaunchAgent，重启机器后须先恢复依赖。

`bash scripts/managed-local.sh status` 检查注册状态和五个实际健康入口；`start` 加载本机已安装但尚未注册的配置，不重启运行中的实例。这个脚本不负责在新机器安装私有配置或启动数据库。

## 本次真实 HTTP 验证

执行：

```sh
LINGYE_CLASSES_DIR="$PWD/scripts/run/backend-releases/20261020-http-groovy-21691f0/classes" python3 scripts/acceptance/http-groovy.py
bash scripts/managed-local.sh status
```

隔离临时文件元库及随机端口，外部接口仅为临时 loopback echo 服务。PUT、DELETE 两种方法分别完成创建、无授权测试拒绝、显式授权测试、发布、正式 HTTP 调用、历史修订试跑；Groovy 请求前组装数据、响应后映射并拼接 rows；中文、双引号、反斜杠、换行原样传递。全部通过，外呼总数严格为 6；临时后端和 echo 服务退出，临时目录删除。未调用真实模型、生产接口或既有业务数据库。

后端 601 项完整 Maven verify 是上一批实施验收结果，来源为 [原实施回执](../superpowers/plans/2026-10-20-http-methods-groovy-calls.md)，不是本次重新运行。运行服务健康通过不等于生产多用户授权或任意业务脚本验证通过。

## 前端授权修复与最终复验

由实际 agy CLI 在 `frontend/` 实施：历史试跑在清空状态前捕获本次授权值，勾选时发送 true，提交后及切换版本后恢复 false。新增一个行为测试覆盖这三个场景；工作台和历史试跑文案明确 SQL 事务回滚不能撤销外部 HTTP 操作。

主任务最终独立运行 `npm test -- --run`：57 个文件、691 项全部通过；`npm run build`（vue-tsc + Vite）通过。构建仍有既有大 chunk 提示。第一次在修改尚未完成时的全量运行有 1 项旧文案断言失败；同步断言后的最终全量已通过。
