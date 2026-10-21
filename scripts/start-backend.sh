#!/usr/bin/env bash
# 编译并启动灵页后端（Spring Boot 主类 com.lingye.server.bootstrap.LingyeApplication，默认 127.0.0.1:18080）。
# 元库按 LINGYE_CATALOG_MODE 由平台自行连接：postgres 模式读取 LINGYE_META_*，文件模式无需 PostgreSQL。
# 与当前演示进程同类：cwd=server，classpath=target/classes + 依赖 jar。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
source "$ROOT/scripts/runtime.sh"
SERVER="$ROOT/server"
RUN_DIR="$ROOT/scripts/run"
mkdir -p "$RUN_DIR"

export LINGYE_PORT="${LINGYE_PORT:-18080}"
export LINGYE_DATA="${LINGYE_DATA:-$ROOT/data}"

lingye_maven

cd "$SERVER"

if lingye_port_busy "$LINGYE_PORT"; then
  echo "端口 ${LINGYE_PORT} 已有进程在听。若是旧的灵页后端，请先 scripts/stop-all.sh 或自行结束该 java。" >&2
  exit 1
fi

"$MVN" -q -DskipTests compile
"$MVN" -q org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath \
  -DincludeScope=runtime -Dmdep.outputFile="$RUN_DIR/classpath.txt"

CP="target/classes:$(cat "$RUN_DIR/classpath.txt")"
LOG="${LINGYE_BACKEND_LOG:-/tmp/lingye-${LINGYE_PORT}.log}"
PID_FILE="$RUN_DIR/backend.pid"

JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/}java"
nohup bash "$ROOT/scripts/run-backend.sh" >"$LOG" 2>&1 &
echo $! >"$PID_FILE"
for ((i=0; i<30; i++)); do
  if ! kill -0 "$(cat "$PID_FILE")" 2>/dev/null; then
    echo "后端启动失败，见日志: $LOG" >&2
    exit 1
  fi
  if curl -fsS --max-time 1 "http://127.0.0.1:${LINGYE_PORT}/api/apps" >/dev/null 2>&1 \
    && lingye_port_owned_by "$LINGYE_PORT" "$(cat "$PID_FILE")"; then
    break
  fi
  sleep 0.5
done
if (( i == 30 )); then
  echo "后端尚未就绪，进程保留供排查，见日志: $LOG" >&2
  exit 1
fi
echo "后端已启动 pid=$(cat "$PID_FILE")  LINGYE_PORT=$LINGYE_PORT  LINGYE_DATA=$LINGYE_DATA"
echo "日志: $LOG"
echo "验证: curl -s http://127.0.0.1:${LINGYE_PORT}/api/apps"
