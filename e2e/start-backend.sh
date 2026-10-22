#!/usr/bin/env bash
# 冒烟测试专用后端：文件目录模式、独立数据目录 e2e/.cache/data、只监听 127.0.0.1。
# 不读取本机 catalog.env / backend.env，并清掉继承的 LINGYE_* 变量，确保不会连到现用元库或 Redis。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
source "$ROOT/scripts/runtime.sh"
PORT="${E2E_BACKEND_PORT:-28080}"
CACHE="$ROOT/e2e/.cache"
mkdir -p "$CACHE"

lingye_maven
cd "$ROOT/server"
if [[ "${E2E_SKIP_BUILD:-}" != "1" ]]; then
  "$MVN" -B -q -DskipTests compile
fi
"$MVN" -B -q org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath \
  -DincludeScope=runtime -Dmdep.outputFile="$CACHE/classpath.txt"

while IFS= read -r name; do unset "$name"; done < <(env | sed -n 's/^\(LINGYE_[A-Za-z0-9_]*\)=.*/\1/p')
# 每次启动清空上一轮数据；结束后保留，便于失败时排查（已被 Git 忽略）。
DATA="$CACHE/data"
rm -rf "$DATA" && mkdir -p "$DATA"
export LINGYE_DATA="$DATA" LINGYE_PORT="$PORT"

JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/}java"
"$JAVA_BIN" -cp "target/classes:$(cat "$CACHE/classpath.txt")" com.lingye.server.bootstrap.LingyeApplication &
PID=$!
trap 'kill "$PID" 2>/dev/null || true; wait "$PID" 2>/dev/null || true' EXIT INT TERM
wait "$PID"
