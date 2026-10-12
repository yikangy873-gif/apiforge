#!/usr/bin/env bash
# Shared local runtime discovery. Sourcing this file never starts or stops services.
LINGYE_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

lingye_maven() {
  if [[ -n "${MVN:-}" ]]; then
    command -v "$MVN" >/dev/null 2>&1 || { echo "MVN 不可执行: $MVN" >&2; return 1; }
  elif command -v mvn >/dev/null 2>&1; then
    MVN="$(command -v mvn)"
  elif [[ -x "$HOME/tools/apache-maven-3.9.9/bin/mvn" ]]; then
    MVN="$HOME/tools/apache-maven-3.9.9/bin/mvn"
  else
    echo "请安装 Maven 3.9+，或设置 MVN=/path/to/mvn" >&2
    return 1
  fi
  if [[ -z "${JAVA_HOME:-}" && -x /usr/libexec/java_home ]]; then
    JAVA_HOME="$(/usr/libexec/java_home -v 21)" || return 1
    export JAVA_HOME
  fi
}

lingye_pg_bin() {
  if [[ -n "${LINGYE_PG_BIN:-}" ]]; then
    PG_BIN="$LINGYE_PG_BIN"
  elif [[ -x /opt/homebrew/opt/postgresql@16/bin/pg_ctl ]]; then
    PG_BIN=/opt/homebrew/opt/postgresql@16/bin
  elif [[ -x /usr/lib/postgresql/16/bin/pg_ctl ]]; then
    PG_BIN=/usr/lib/postgresql/16/bin
  elif command -v pg_ctl >/dev/null 2>&1; then
    PG_BIN="$(dirname "$(command -v pg_ctl)")"
  else
    echo "找不到 PostgreSQL 工具，请设置 LINGYE_PG_BIN" >&2
    return 1
  fi
  [[ -x "$PG_BIN/pg_ctl" ]] || { echo "pg_ctl 不可执行: $PG_BIN/pg_ctl" >&2; return 1; }
}

lingye_port_busy() {
  if command -v lsof >/dev/null 2>&1; then
    lsof -nP -iTCP:"$1" -sTCP:LISTEN >/dev/null 2>&1
  elif command -v ss >/dev/null 2>&1; then
    ss -ltnH | awk -v port=":$1" '$4 ~ (port "$") { found=1 } END { exit !found }'
  else
    curl --connect-timeout 1 --max-time 2 -s -o /dev/null "http://127.0.0.1:$1/"
  fi
}

lingye_port_owned_by() {
  if command -v lsof >/dev/null 2>&1; then
    lsof -nP -a -p "$2" -iTCP:"$1" -sTCP:LISTEN >/dev/null 2>&1
  elif command -v ss >/dev/null 2>&1; then
    ss -ltnpH | awk -v port=":$1" -v owner="pid=$2," '$4 ~ (port "$") && index($0, owner) { found=1 } END { exit !found }'
  else
    echo "验证监听进程需要 lsof 或 ss" >&2
    return 1
  fi
}
