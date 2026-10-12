#!/usr/bin/env bash
# 启动前端开发服务器（vite --host 127.0.0.1，端口 5173，/api 代理到 18080）。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
source "$ROOT/scripts/runtime.sh"
FE="$ROOT/frontend"
RUN_DIR="$ROOT/scripts/run"
mkdir -p "$RUN_DIR"

cd "$FE"
if [[ ! -d node_modules ]]; then
  npm install
fi

if lingye_port_busy 5173; then
  echo "5173 已有进程在听。若是旧的 vite，请先 scripts/stop-all.sh。" >&2
  exit 1
fi

LOG="${LINGYE_FRONTEND_LOG:-/tmp/lingye-5173.log}"
PID_FILE="$RUN_DIR/frontend.pid"

nohup npm run dev -- --strictPort >"$LOG" 2>&1 &
echo $! >"$PID_FILE"
sleep 1
if ! kill -0 "$(cat "$PID_FILE")" 2>/dev/null; then
  echo "前端启动失败，见日志: $LOG" >&2
  exit 1
fi
echo "前端已启动 pid=$(cat "$PID_FILE")"
echo "浏览器: http://127.0.0.1:5173"
echo "日志: $LOG"
