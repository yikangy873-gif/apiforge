# 浏览器冒烟测试

用真实浏览器走一遍主链路：新建应用 → 新建接口（仅 Groovy）→ 保存 → 测试 → 发布 v1 → 调用 → 改版发布 v2 → 直接回退发布到 v1（生成 v3）。每次发布后都用页面给出的调用地址真实调用一次，核对返回。页面出现脚本异常或控制台报错也算失败。

## 本机运行

```sh
cd e2e
npm ci
npx playwright install chromium   # 首次
npx playwright test
```

- 自带一套隔离环境：后端用文件目录模式，数据在 `e2e/.cache/data`（每次启动清空，结束后保留供排查），监听 `127.0.0.1:28080`；Vite 前端在 `127.0.0.1:25173`，代理到这个后端。不读取本机 `catalog.env` / `backend.env`，不连现用元库、Redis 和业务数据库。
- 端口被占用时直接失败，不会复用已有服务。可用 `E2E_BACKEND_PORT`、`E2E_FRONTEND_PORT` 换端口。
- 启动时会先 `mvn compile` 后端；已编译过可设 `E2E_SKIP_BUILD=1` 跳过。
- 失败时在 `test-results/` 留下截图、录像和 trace，用 `npx playwright show-trace <trace.zip>` 逐步回放。

## 自动运行

`.github/workflows/e2e-smoke.yml`：推送到 `main` 或提 PR，且改动涉及 `server/`、`frontend/`、`e2e/` 时自动运行；也可在 Actions 页面手动触发。失败时上传 `smoke-report`（截图、录像、trace，保留 7 天）。

## 写法约定

- 按页面上的角色和名称定位（`getByRole('button', { name: '保存' })`），不依赖样式类名；页面文案改了，同步改这里。
- 冒烟只保护主链路，新增场景另起用例，保持这条在 1 分钟内跑完。
