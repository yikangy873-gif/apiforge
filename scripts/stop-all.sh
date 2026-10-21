#!/usr/bin/env bash
# 只停止当前仓库的 Main / Boot / Vite 与指定演示集群；校验 PID 对应目录。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
source "$ROOT/scripts/runtime.sh"
RUN_DIR="$ROOT/scripts/run"
PGDATA="${LINGYE_PGDATA:-$ROOT/pgdemo/data}"

process_cwd() {
  if [[ -e "/proc/$1/cwd" ]]; then
    readlink "/proc/$1/cwd"
  elif command -v lsof >/dev/null 2>&1; then
    lsof -a -p "$1" -d cwd -Fn 2>/dev/null | sed -n 's/^n//p'
  fi
}
stop_owned() {
  local pid="$1" directory="$2" pattern="$3" cwd command_line
  [[ "$pid" =~ ^[0-9]+$ ]] || return 0
  kill -0 "$pid" 2>/dev/null || return 0
  cwd="$(process_cwd "$pid" || true)"
  command_line="$(ps -p "$pid" -o command= 2>/dev/null || true)"
  if [[ "$cwd" == "$directory" && "$command_line" == *"$pattern"* ]]; then
    echo "停止 $pattern (pid $pid)"
    kill "$pid"
  else
    echo "保留 pid $pid：目录或进程身份不匹配。" >&2
  fi
}
stop_recorded() {
  local file="$1" directory="$2" pattern="$3"
  [[ -f "$file" ]] || return 0
  stop_owned "$(cat "$file")" "$directory" "$pattern"
  rm -f "$file"
}
# 先停止 Vite，避免只结束 npm 父进程后遗留子进程。
if command -v lsof >/dev/null 2>&1; then
  for pid in $(lsof -tiTCP:5173 -sTCP:LISTEN 2>/dev/null || true); do
    stop_owned "$pid" "$ROOT/frontend" vite
  done
elif command -v ss >/dev/null 2>&1; then
  for pid in $(ss -ltnp 2>/dev/null | sed -n '/:5173 /s/.*pid=\([0-9]*\).*/\1/p'); do
    stop_owned "$pid" "$ROOT/frontend" vite
  done
fi
stop_recorded "$RUN_DIR/frontend.pid" "$ROOT/frontend" npm
stop_recorded "$RUN_DIR/backend.pid" "$ROOT/server" com.lingye.server.bootstrap.LingyeApplication
# 早期 start-boot.sh 记录的 18081 实例（已合并为单一后端），仍按记录清理。
stop_recorded "$RUN_DIR/boot.pid" "$ROOT/server" com.lingye.server.bootstrap.LingyeApplication
if [[ -f "$PGDATA/postmaster.pid" ]]; then
  lingye_pg_bin
  if "$PG_BIN/pg_ctl" -D "$PGDATA" status >/dev/null 2>&1; then
    "$PG_BIN/pg_ctl" -D "$PGDATA" -m fast -w stop
  else
    echo "演示库没有活动进程；保留 postmaster.pid 供检查。"
  fi
fi
echo "已处理当前仓库记录的进程。"
