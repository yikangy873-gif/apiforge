#!/usr/bin/env bash
# Local launcher; an occupied port is reported, never terminated automatically.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
source "$ROOT/scripts/runtime.sh"
export LINGYE_DATA="${LINGYE_DATA:-$ROOT/data}"
export LINGYE_PORT="${LINGYE_PORT:-18080}"

if [[ "${LINGYE_SKIP_DEMO_DB:-0}" != 1 ]]; then
  bash "$ROOT/scripts/start-demo-db.sh"
fi
if lingye_port_busy "$LINGYE_PORT"; then
  echo "后端端口 $LINGYE_PORT 已占用，保留现有进程。"
else
  bash "$ROOT/scripts/start-backend.sh"
fi
if lingye_port_busy 5173; then
  echo "前端端口 5173 已占用，保留现有进程。"
else
  bash "$ROOT/scripts/start-frontend.sh"
fi
echo "页面: http://127.0.0.1:5173"
