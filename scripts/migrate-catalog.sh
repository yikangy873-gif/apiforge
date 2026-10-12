#!/usr/bin/env bash
# JSON → lingye_meta 迁移。口令仅环境变量，不打印。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
source "$ROOT/scripts/runtime.sh"
SERVER="$ROOT/server"
RUN_DIR="$ROOT/scripts/run"
mkdir -p "$RUN_DIR" "$ROOT/docs/改造/reports"

export LINGYE_DATA="${LINGYE_DATA:-$ROOT/data}"
export LINGYE_META_URL="${LINGYE_META_URL:-jdbc:postgresql://127.0.0.1:16332/lingye_meta}"
export LINGYE_META_USER="${LINGYE_META_USER:-lingye}"

lingye_maven
JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/}java"
cd "$SERVER"
"$MVN" -q -DskipTests compile
"$MVN" -q org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath \
  -DincludeScope=runtime -Dmdep.outputFile="$RUN_DIR/migrate-cp.txt"
CP="target/classes:$(cat "$RUN_DIR/migrate-cp.txt")"

if [[ -z "${LINGYE_META_PASSWORD:-}" ]]; then
  PASS_FILE="$RUN_DIR/meta.pass"
  umask 077
  "$JAVA_BIN" -cp "$CP" com.lingye.server.bootstrap.MetaPasswordExporter "$LINGYE_DATA" "$PASS_FILE"
  export LINGYE_META_PASSWORD="$(cat "$PASS_FILE")"
  rm -f "$PASS_FILE"
fi

MODE="${1:-dry-run}"
REPORT="$ROOT/docs/改造/reports/migrate-${MODE}.md"
ARGS=(--data "$LINGYE_DATA" --url "$LINGYE_META_URL" --user "$LINGYE_META_USER" --password-env LINGYE_META_PASSWORD --report "$REPORT")
if [[ "$MODE" == "dry-run" ]]; then
  ARGS+=(--dry-run)
elif [[ "$MODE" != "apply" ]]; then
  echo "用法: $0 dry-run|apply" >&2
  exit 2
fi

"$JAVA_BIN" -cp "$CP" com.lingye.server.migrate.CatalogMigrator "${ARGS[@]}"
