#!/usr/bin/env bash
# 旧日志迁移：把数据目录里的文件日志（open-calls.jsonl、open-calls-archive/、open-calls.json）导入日志库。
# 按主键去重，可重复执行；只读文件，不修改、不删除。连接配置与后端相同，口令只走环境变量，不打印。
# 用法：LINGYE_ENV_FILE=<后端用的环境文件> scripts/calllog/import-file-logs.sh dry-run|apply [数据目录]
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
source "$ROOT/scripts/runtime.sh"
MODE="${1:-dry-run}"
if [[ "$MODE" != "dry-run" && "$MODE" != "apply" ]]; then echo "用法: $0 dry-run|apply [数据目录]" >&2; exit 2; fi
if [[ -n "${LINGYE_ENV_FILE:-}" ]]; then source "$LINGYE_ENV_FILE"; fi
DATA="${2:-${LINGYE_DATA:-$ROOT/data}}"

lingye_maven
JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/}java"
CLASSES="${LINGYE_CLASSES_DIR:-}"
CP_FILE="$(mktemp)"
trap 'rm -f "$CP_FILE"' EXIT
cd "$ROOT/server"
if [[ -z "$CLASSES" ]]; then "$MVN" -q -DskipTests compile; CLASSES="$ROOT/server/target/classes"; fi
"$MVN" -q org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath -DincludeScope=runtime -Dmdep.outputFile="$CP_FILE"
ARGS=("$DATA")
[[ "$MODE" == "dry-run" ]] && ARGS+=(--dry-run)
"$JAVA_BIN" -cp "$CLASSES:$(cat "$CP_FILE")" com.lingye.server.calllog.CallLogImport "${ARGS[@]}"
