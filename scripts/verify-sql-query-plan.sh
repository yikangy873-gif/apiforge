#!/usr/bin/env bash
# Requires freshly compiled agent-service/target/classes and server/target/classes.
# Runs no Maven tests, no real model calls, and never connects to an existing database.
# Optional argument: a public result JSON to compare with the fixed compiler output and execute.
set -euo pipefail
[[ $# -le 1 ]] || { echo "用法: $0 [external-output.json]" >&2; exit 1; }
if [[ $# == 1 && ! -r "$1" ]]; then
  echo "无法读取外部公共结果: $1" >&2
  exit 1
fi
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/runtime.sh"
lingye_maven
lingye_pg_bin

if [[ -n "${JAVA_HOME:-}" ]]; then
  acceptance_java="$JAVA_HOME/bin/java"
  acceptance_javac="$JAVA_HOME/bin/javac"
else
  acceptance_java="$(command -v java)"
  acceptance_javac="$(command -v javac)"
fi
for acceptance_class in \
  "$LINGYE_ROOT/agent-service/target/classes/com/sharedagent/sql/SqlQueryPlan.class" \
  "$LINGYE_ROOT/server/target/classes/com/lingye/server/transform/GroovyResponseTransform.class"; do
  [[ -f "$acceptance_class" ]] || { echo "先编译 agent-service 与 server；缺少 $acceptance_class" >&2; exit 1; }
done

acceptance_dir="$(mktemp -d "${TMPDIR:-/tmp}/lingye-query-plan-acceptance.XXXXXX")"
acceptance_pg_data="$acceptance_dir/pg"
acceptance_initialized=false
cleanup() {
  local acceptance_status=$?
  trap - EXIT
  if [[ "$acceptance_initialized" == true ]]; then
    if "$PG_BIN/pg_ctl" -D "$acceptance_pg_data" status > /dev/null 2>&1; then
      if ! "$PG_BIN/pg_ctl" -D "$acceptance_pg_data" -w -m immediate stop >> "$acceptance_dir/postgresql.log" 2>&1; then
        echo "临时 PostgreSQL 停止失败，保留目录: $acceptance_pg_data" >&2
        acceptance_status=1
      fi
    fi
    if "$PG_BIN/pg_ctl" -D "$acceptance_pg_data" status > /dev/null 2>&1; then
      echo "临时 PostgreSQL 仍在运行，保留目录: $acceptance_pg_data" >&2
      acceptance_status=1
    else
      rm -rf "$acceptance_pg_data"
    fi
  fi
  echo "验收证据: $acceptance_dir"
  exit "$acceptance_status"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

# These dependency goals only resolve classpaths; they do not compile or run module tests.
"$MVN" -q -f "$LINGYE_ROOT/agent-service/pom.xml" dependency:build-classpath \
  -Dmdep.includeScope=runtime "-Dmdep.outputFile=$acceptance_dir/agent-classpath.txt" > "$acceptance_dir/dependencies.log" 2>&1
"$MVN" -q -f "$LINGYE_ROOT/server/pom.xml" dependency:build-classpath \
  -Dmdep.includeScope=runtime "-Dmdep.outputFile=$acceptance_dir/server-classpath.txt" >> "$acceptance_dir/dependencies.log" 2>&1
acceptance_classpath="$LINGYE_ROOT/agent-service/target/classes:$LINGYE_ROOT/server/target/classes:$(cat "$acceptance_dir/agent-classpath.txt"):$(cat "$acceptance_dir/server-classpath.txt")"
mkdir "$acceptance_dir/classes"
"$acceptance_javac" --release 21 -encoding UTF-8 -cp "$acceptance_classpath" -d "$acceptance_dir/classes" \
  "$LINGYE_ROOT/scripts/acceptance/SqlQueryPlanAcceptance.java"
acceptance_classpath="$acceptance_dir/classes:$acceptance_classpath"
acceptance_port="$("$acceptance_java" -cp "$acceptance_classpath" SqlQueryPlanAcceptance --allocate-port)"

LC_ALL=C "$PG_BIN/initdb" -D "$acceptance_pg_data" --username=lingye_plan_acceptance \
  --auth-local=trust --auth-host=trust --encoding=UTF8 --locale=C > "$acceptance_dir/initdb.log" 2>&1
acceptance_initialized=true
"$PG_BIN/pg_ctl" -D "$acceptance_pg_data" -l "$acceptance_dir/postgresql.log" -w \
  -o "-p $acceptance_port -h 127.0.0.1 -c unix_socket_directories=''" start > "$acceptance_dir/start.log" 2>&1
"$acceptance_java" -Dfile.encoding=UTF-8 -cp "$acceptance_classpath" SqlQueryPlanAcceptance \
  "$acceptance_port" "$acceptance_pg_data" "$acceptance_dir" "$@" 2>&1 | tee "$acceptance_dir/acceptance.log"
