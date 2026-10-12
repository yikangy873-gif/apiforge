#!/usr/bin/env bash
# 启动 Spring Boot 入口（默认 127.0.0.1:18081），不影响旧 Main 18080。
# 元库口令从演示数据源密文解密注入环境变量，不打印明文。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
source "$ROOT/scripts/runtime.sh"
SERVER="$ROOT/server"
RUN_DIR="$ROOT/scripts/run"
mkdir -p "$RUN_DIR"

export LINGYE_PORT="${LINGYE_PORT:-18081}"
export LINGYE_DATA="${LINGYE_DATA:-$ROOT/data}"
export LINGYE_META_URL="${LINGYE_META_URL:-jdbc:postgresql://127.0.0.1:16332/lingye_meta}"
export LINGYE_META_USER="${LINGYE_META_USER:-lingye}"

lingye_maven
JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/}java"

cd "$SERVER"

if lingye_port_busy "$LINGYE_PORT"; then
  echo "端口 ${LINGYE_PORT} 已有进程在听。" >&2
  exit 1
fi

"$MVN" -q -DskipTests compile
"$MVN" -q org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath \
  -DincludeScope=runtime -Dmdep.outputFile="$RUN_DIR/boot-rt-cp.txt"

if [[ -z "${LINGYE_META_PASSWORD:-}" ]]; then
  CP_COMPILE="target/classes:$(cat "$RUN_DIR/boot-rt-cp.txt")"
  PASS_FILE="$RUN_DIR/meta.pass"
  umask 077
  "$JAVA_BIN" -cp "$CP_COMPILE" com.lingye.server.bootstrap.MetaPasswordExporter "$LINGYE_DATA" "$PASS_FILE"
  export LINGYE_META_PASSWORD="$(cat "$PASS_FILE")"
  rm -f "$PASS_FILE"
fi

LOG="${LINGYE_BOOT_LOG:-/tmp/lingye-boot-${LINGYE_PORT}.log}"
PID_FILE="$RUN_DIR/boot.pid"
RT_CP="target/classes:$(cat "$RUN_DIR/boot-rt-cp.txt")"

nohup "$JAVA_BIN" -cp "$RT_CP" com.lingye.server.bootstrap.LingyeApplication >"$LOG" 2>&1 &
echo $! >"$PID_FILE"

for i in $(seq 1 45); do
  if curl -fsS --max-time 1 "http://127.0.0.1:${LINGYE_PORT}/actuator/health/readiness" >/dev/null 2>&1; then
    echo "Boot 已启动 pid=$(cat "$PID_FILE")  LINGYE_PORT=$LINGYE_PORT  LINGYE_DATA=$LINGYE_DATA"
    echo "日志: $LOG"
    echo "健康: curl -s http://127.0.0.1:${LINGYE_PORT}/actuator/health"
    echo "就绪: curl -s http://127.0.0.1:${LINGYE_PORT}/actuator/health/readiness"
    exit 0
  fi
  if ! kill -0 "$(cat "$PID_FILE")" 2>/dev/null; then
    echo "Boot 进程已退出，见日志: $LOG" >&2
    exit 1
  fi
  sleep 1
done
echo "Boot 启动超时，见日志: $LOG" >&2
exit 1
