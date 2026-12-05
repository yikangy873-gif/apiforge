#!/usr/bin/env bash
# 启动本仓库演示用 PostgreSQL（默认端口 16332）。
# 自动识别工具目录；自定义安装通过 LINGYE_PG_BIN 指定。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
source "$ROOT/scripts/runtime.sh"
if [[ "$(uname -s)" == "Darwin" && -z "${LC_ALL:-}" ]]; then
  # macOS CoreFoundation aborts postgres startup with "multithreaded" when LC_ALL is unset.
  export LC_ALL=C
fi
PGDATA="${LINGYE_PGDATA:-$ROOT/pgdemo/data}"
lingye_pg_bin
LOG="${LINGYE_PG_LOG:-$ROOT/pgdemo/server.log}"

if [[ ! -d "$PGDATA" ]]; then
  echo "找不到数据目录: $PGDATA" >&2
  echo "请先按 docs/本机启动说明.md 初始化（initdb），或从本机已有 pgdemo/data 拷贝。" >&2
  exit 1
fi

if [[ -f "$PGDATA/postmaster.pid" ]]; then
  pid="$(head -1 "$PGDATA/postmaster.pid" 2>/dev/null || true)"
  if [[ -n "${pid:-}" ]] && kill -0 "$pid" 2>/dev/null; then
    echo "演示库已在运行 (pid $pid)。数据目录: $PGDATA"
    exit 0
  fi
  echo "警告: 存在 postmaster.pid 但进程不在。请先确认无残留 postgres，再决定是否删除该文件。" >&2
  echo "不要盲目删除 postmaster.pid。详见 docs/本机启动说明.md。" >&2
  exit 1
fi

exec "$PG_BIN/pg_ctl" -D "$PGDATA" -l "$LOG" -w start
