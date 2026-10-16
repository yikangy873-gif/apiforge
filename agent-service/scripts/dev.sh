#!/usr/bin/env bash
# Local development only: owned state, loopback ports, no business database or process reuse.
set +x
set -euo pipefail
umask 077
export LC_ALL=C
AGENT_SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
AGENT_SERVICE_DIR="$(cd -- "$AGENT_SCRIPT_DIR/.." && pwd -P)"
AGENT_REPO_ROOT="$(cd -- "$AGENT_SERVICE_DIR/.." && pwd -P)"
AGENT_STATE="$AGENT_SERVICE_DIR/.local/dev"
AGENT_PGDATA="$AGENT_STATE/pgdata"
AGENT_LOCAL_DB_PORT=18432
AGENT_LOCAL_HTTP_PORT=18180
AGENT_LOCAL_CONSOLE_PORT=5180
AGENT_STARTED_DB=0
AGENT_STARTED_SERVICE=0
AGENT_STARTED_CONSOLE=0

fail() { printf '%s\n' "$*" >&2; exit 1; }
require_command() { command -v "$1" >/dev/null 2>&1 || fail "Required command is unavailable: $1"; }
owned_state() {
  [[ ! -L "$AGENT_SERVICE_DIR/.local" && ! -L "$AGENT_STATE" && ! -L "$AGENT_PGDATA" ]] || fail 'Refusing symlinked development state.'
  [[ -f "$AGENT_STATE/owner" && ! -L "$AGENT_STATE/owner" ]] || fail 'This directory has no development ownership record.'
  [[ "$(cat "$AGENT_STATE/owner")" == "$AGENT_REPO_ROOT" ]] || fail 'Development state belongs to another checkout.'
}
prepare_state() {
  [[ ! -L "$AGENT_SERVICE_DIR/.local" && ! -L "$AGENT_STATE" ]] || fail 'Refusing symlinked development state.'
  mkdir -p "$AGENT_SERVICE_DIR/.local"
  if [[ ! -d "$AGENT_STATE" ]]; then
    mkdir "$AGENT_STATE"
    printf '%s\n' "$AGENT_REPO_ROOT" > "$AGENT_STATE/owner"
  fi
  owned_state
  chmod 700 "$AGENT_STATE"
}
prepare_secrets() {
  require_command openssl
  local key
  for key in master.key database-admin.password database.password; do
    [[ ! -L "$AGENT_STATE/$key" ]] || fail 'Refusing a symlinked secret file.'
    if [[ ! -f "$AGENT_STATE/$key" ]]; then
      [[ ! -f "$AGENT_PGDATA/PG_VERSION" ]] || fail 'A persisted database is missing its original secret files; restore them before starting.'
      openssl rand -base64 32 > "$AGENT_STATE/$key"
    fi
    chmod 600 "$AGENT_STATE/$key"
  done
}
pg_tools() {
  if [[ -z "${AGENT_PG_BIN:-}" ]]; then
    if [[ -x /opt/homebrew/opt/postgresql@16/bin/pg_ctl ]]; then
      AGENT_PG_BIN=/opt/homebrew/opt/postgresql@16/bin
    else
      require_command pg_ctl
      AGENT_PG_BIN="$(dirname -- "$(command -v pg_ctl)")"
    fi
  fi
  local tool
  for tool in pg_ctl initdb psql pg_dump; do [[ -x "$AGENT_PG_BIN/$tool" ]] || fail "Missing PostgreSQL tool: $tool"; done
  [[ "$("$AGENT_PG_BIN/pg_ctl" --version)" == *' 16.'* ]] || fail 'This local script requires PostgreSQL 16.'
}
port_available() {
  python3 - "$1" <<'PY'
import socket, sys
with socket.socket() as sock:
    try:
        sock.bind(('127.0.0.1', int(sys.argv[1])))
    except OSError:
        sys.exit('Required loopback port is occupied; no existing process was stopped.')
PY
}
db_running() {
  [[ -f "$AGENT_PGDATA/postmaster.pid" ]] || return 1
  local pid directory port executable command_line
  pid="$(sed -n '1p' "$AGENT_PGDATA/postmaster.pid")"
  directory="$(sed -n '2p' "$AGENT_PGDATA/postmaster.pid")"
  port="$(sed -n '4p' "$AGENT_PGDATA/postmaster.pid")"
  [[ "$pid" =~ ^[0-9]+$ && "$directory" == "$AGENT_PGDATA" && "$port" == "$AGENT_LOCAL_DB_PORT" ]] || fail 'PostgreSQL process metadata does not match this development database.'
  kill -0 "$pid" 2>/dev/null || return 1
  executable="$(ps -p "$pid" -o comm=)"
  command_line="$(ps -p "$pid" -o args=)"
  [[ "${executable##*/}" == postgres && "$command_line" == *"$AGENT_PGDATA"* ]] || fail 'Refusing to control a process that is not this PostgreSQL instance.'
}
process_running() {
  local name="$1" pid recorded_start actual_start command_line executable expected
  [[ -f "$AGENT_STATE/$name.pid" ]] || return 1
  [[ ! -L "$AGENT_STATE/$name.pid" ]] || fail 'Refusing a symlinked PID record.'
  pid="$(sed -n '1p' "$AGENT_STATE/$name.pid")"
  recorded_start="$(sed -n '2p' "$AGENT_STATE/$name.pid")"
  [[ "$pid" =~ ^[0-9]+$ && -n "$recorded_start" ]] || fail 'Invalid owned process record.'
  if ! kill -0 "$pid" 2>/dev/null; then rm -- "$AGENT_STATE/$name.pid"; return 1; fi
  actual_start="$(ps -p "$pid" -o lstart=)"
  command_line="$(ps -p "$pid" -o args=)"
  executable="$(ps -p "$pid" -o comm=)"
  case "$name" in
    service) expected="$AGENT_STATE/service.jar"; [[ "${executable##*/}" == java ]] || fail 'Refusing to stop a non-Java process.' ;;
    console) expected="$AGENT_REPO_ROOT/agent-console/node_modules/vite/bin/vite.js"; [[ "${executable##*/}" == node ]] || fail 'Refusing to stop a non-Node process.' ;;
    *) fail 'Unknown owned process type.' ;;
  esac
  [[ "$recorded_start" == "$actual_start" && "$command_line" == *"$expected"* ]] || fail 'PID identity changed; no signal was sent.'
}
record_process() {
  local name="$1" pid="$2" started
  started="$(ps -p "$pid" -o lstart=)" || fail 'The development process exited during startup.'
  printf '%s\n%s\n' "$pid" "$started" > "$AGENT_STATE/$name.pid"
  chmod 600 "$AGENT_STATE/$name.pid"
}
stop_process() {
  local name="$1" pid step
  if process_running "$name"; then
    pid="$(sed -n '1p' "$AGENT_STATE/$name.pid")"
    kill -TERM "$pid"
    for ((step=0; step<100; step++)); do
      if ! kill -0 "$pid" 2>/dev/null; then rm -f -- "$AGENT_STATE/$name.pid"; return; fi
      sleep 0.2
    done
    process_running "$name" || return
    fail 'An owned process did not exit after SIGTERM; inspect its local log before taking further action.'
  fi
}
db_stop() {
  if db_running; then "$AGENT_PG_BIN/pg_ctl" -D "$AGENT_PGDATA" -m fast -w stop >/dev/null; fi
}
db_init() {
  prepare_state
  prepare_secrets
  pg_tools
  if [[ ! -f "$AGENT_PGDATA/PG_VERSION" ]]; then
    [[ ! -e "$AGENT_PGDATA" ]] || fail 'Refusing to initialize an existing unrecognized data directory.'
    "$AGENT_PG_BIN/initdb" -D "$AGENT_PGDATA" --username=shared_agent_owner \
      --pwfile="$AGENT_STATE/database-admin.password" --auth-host=scram-sha-256 --auth-local=scram-sha-256 \
      --encoding=UTF8 --locale=C > "$AGENT_STATE/initdb.log" 2>&1
  fi
  [[ "$(cat "$AGENT_PGDATA/PG_VERSION")" == 16 ]] || fail 'The owned data directory is not PostgreSQL 16.'
  if ! db_running; then
    port_available "$AGENT_LOCAL_DB_PORT"
    "$AGENT_PG_BIN/pg_ctl" -D "$AGENT_PGDATA" -l "$AGENT_STATE/postgres.log" \
      -o "-p $AGENT_LOCAL_DB_PORT -h 127.0.0.1 -c unix_socket_directories=''" -w start >/dev/null
    AGENT_STARTED_DB=1
  fi
  if [[ ! -f "$AGENT_STATE/database-initialized" ]]; then
    (
      export PGPASSWORD="$(cat "$AGENT_STATE/database-admin.password")"
      export AGENT_DB_PASSWORD="$(cat "$AGENT_STATE/database.password")"
      "$AGENT_PG_BIN/psql" -X --no-password -h 127.0.0.1 -p "$AGENT_LOCAL_DB_PORT" \
        -U shared_agent_owner -d postgres -v ON_ERROR_STOP=1 > "$AGENT_STATE/database-init.log" 2>&1 <<'SQL'
\getenv app_password AGENT_DB_PASSWORD
SELECT format('CREATE ROLE shared_agent LOGIN PASSWORD %L', :'app_password')
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'shared_agent') \gexec
SELECT 'CREATE DATABASE shared_agent_dev OWNER shared_agent'
WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname = 'shared_agent_dev') \gexec
REVOKE ALL ON DATABASE shared_agent_dev FROM PUBLIC;
GRANT CONNECT ON DATABASE shared_agent_dev TO shared_agent;
SQL
    )
    : > "$AGENT_STATE/database-initialized"
  fi
}
java_tools() {
  if [[ -z "${AGENT_JAVA_HOME:-}" ]]; then
    if [[ -x /usr/libexec/java_home ]]; then AGENT_JAVA_HOME="$(/usr/libexec/java_home -v 21)";
    else AGENT_JAVA_HOME="${JAVA_HOME:-}"; fi
  fi
  [[ -x "$AGENT_JAVA_HOME/bin/java" ]] || fail 'Set AGENT_JAVA_HOME to a Java 21 JDK.'
  [[ "$("$AGENT_JAVA_HOME/bin/java" -version 2>&1)" == *'"21.'* ]] || fail 'Java 21 is required.'
  if [[ -z "${AGENT_MVN:-}" ]]; then
    if command -v mvn >/dev/null 2>&1; then AGENT_MVN="$(command -v mvn)";
    elif [[ -x "$HOME/tools/apache-maven-3.9.9/bin/mvn" ]]; then AGENT_MVN="$HOME/tools/apache-maven-3.9.9/bin/mvn";
    else fail 'Set AGENT_MVN to the Maven executable.'; fi
  fi
}
wait_http() {
  local url="$1" step
  for ((step=0; step<120; step++)); do
    if curl --silent --fail --max-time 1 "$url" >/dev/null 2>&1; then return; fi
    sleep 0.5
  done
  fail 'Development startup timed out. Inspect the protected files in agent-service/.local/dev/.'
}
start_all() {
  local admin_password="${AGENT_ADMIN_PASSWORD:-}"
  [[ "${AGENT_ADMIN_MODE:-session}" == local-single-user || ( -n "${AGENT_ADMIN_USERNAME:-}" && ${#admin_password} -ge 12 ) ]] || fail 'Supply AGENT_ADMIN_USERNAME and AGENT_ADMIN_PASSWORD (at least 12 characters) through the environment.'
  require_command python3; require_command curl; require_command node; require_command npm
  prepare_state
  process_running service || port_available "$AGENT_LOCAL_HTTP_PORT"
  if [[ "${AGENT_SKIP_CONSOLE:-0}" != 1 ]]; then process_running console || port_available "$AGENT_LOCAL_CONSOLE_PORT"; fi
  db_init
  java_tools
  if ! process_running service; then
    JAVA_HOME="$AGENT_JAVA_HOME" "$AGENT_MVN" -q -f "$AGENT_SERVICE_DIR/pom.xml" -DskipTests package > "$AGENT_STATE/build.log" 2>&1
    cp "$AGENT_SERVICE_DIR/target/agent-service-0.1.0-SNAPSHOT.jar" "$AGENT_STATE/service.jar"
    export AGENT_PORT="$AGENT_LOCAL_HTTP_PORT" AGENT_DB_USER=shared_agent
    export AGENT_DB_URL="jdbc:postgresql://127.0.0.1:$AGENT_LOCAL_DB_PORT/shared_agent_dev"
    export AGENT_DB_PASSWORD="$(cat "$AGENT_STATE/database.password")"
    export AGENT_MASTER_KEY="$(cat "$AGENT_STATE/master.key")"
    export AGENT_COOKIE_SECURE=false AGENT_PUBLIC_ORIGIN="${AGENT_PUBLIC_ORIGIN:-http://127.0.0.1:$AGENT_LOCAL_CONSOLE_PORT}"
    export SERVER_ADDRESS=127.0.0.1
    nohup "$AGENT_JAVA_HOME/bin/java" -jar "$AGENT_STATE/service.jar" > "$AGENT_STATE/service.log" 2>&1 &
    record_process service "$!"
    AGENT_STARTED_SERVICE=1
  fi
  wait_http "http://127.0.0.1:$AGENT_LOCAL_HTTP_PORT/health/ready"
  if [[ "${AGENT_SKIP_CONSOLE:-0}" != 1 ]] && ! process_running console; then
    if [[ ! -f "$AGENT_REPO_ROOT/agent-console/node_modules/vite/bin/vite.js" ]]; then
      npm --prefix "$AGENT_REPO_ROOT/agent-console" ci > "$AGENT_STATE/npm.log" 2>&1
    fi
    (
      cd "$AGENT_REPO_ROOT/agent-console"
      # Frontend gets neither administrator credentials nor database/model/master-key environment values.
      unset AGENT_ADMIN_PASSWORD AGENT_DB_PASSWORD AGENT_MASTER_KEY AGENT_DB_ADMIN_PASSWORD
      exec nohup node "$AGENT_REPO_ROOT/agent-console/node_modules/vite/bin/vite.js" \
        --host 127.0.0.1 --port "$AGENT_LOCAL_CONSOLE_PORT" --strictPort
    ) > "$AGENT_STATE/console.log" 2>&1 &
    record_process console "$!"
    AGENT_STARTED_CONSOLE=1
  fi
  if [[ "${AGENT_SKIP_CONSOLE:-0}" == 1 ]]; then
    printf 'Agent API: http://127.0.0.1:%s\n' "$AGENT_LOCAL_HTTP_PORT"
    return
  fi
  wait_http "http://127.0.0.1:$AGENT_LOCAL_CONSOLE_PORT/"
  printf 'Console: http://127.0.0.1:%s\n' "$AGENT_LOCAL_CONSOLE_PORT"
}
backup_db() {
  owned_state; pg_tools
  db_running || fail 'Start this development database before backing it up.'
  mkdir -p "$AGENT_STATE/backups"
  local output="$AGENT_STATE/backups/shared_agent-$(date -u +%Y%m%dT%H%M%SZ)-$$.dump"
  (
    export PGPASSWORD="$(cat "$AGENT_STATE/database.password")"
    "$AGENT_PG_BIN/pg_dump" -Fc --no-owner --no-acl --no-password -h 127.0.0.1 -p "$AGENT_LOCAL_DB_PORT" \
      -U shared_agent -d shared_agent_dev -f "$output"
  )
  chmod 600 "$output"
  printf 'Database backup: %s\nMaster key is not included; preserve it separately in protected storage.\n' "$output"
}
rollback_start() {
  # Each cleanup has its own exit scope: an identity refusal must not prevent
  # cleanup of other resources started by this invocation. Never reuse stop-all.
  if [[ "$AGENT_STARTED_CONSOLE" == 1 ]]; then (set -e; owned_state; stop_process console); fi
  if [[ "$AGENT_STARTED_SERVICE" == 1 ]]; then (set -e; owned_state; stop_process service); fi
  if [[ "$AGENT_STARTED_DB" == 1 ]]; then (set -e; owned_state; db_stop); fi
}
startup_exit() {
  local status="$?"
  trap - EXIT INT TERM
  if [[ "$status" != 0 ]]; then
    set +e
    rollback_start
  fi
  exit "$status"
}
guard_startup() {
  # EXIT also covers fail()'s explicit exit and errors inside shell functions.
  trap startup_exit EXIT
  trap 'exit 130' INT
  trap 'exit 143' TERM
}
case "${1:-help}" in
  init) guard_startup; require_command python3; db_init; trap - EXIT INT TERM; printf 'Owned development database is ready on 127.0.0.1:%s.\n' "$AGENT_LOCAL_DB_PORT" ;;
  start) guard_startup; start_all; trap - EXIT INT TERM ;;
  stop)
    [[ -d "$AGENT_STATE" ]] || { printf 'No owned development state.\n'; exit 0; }
    owned_state; pg_tools; stop_process console; stop_process service; db_stop
    printf 'Owned development processes stopped; data and secrets retained.\n' ;;
  status)
    [[ -d "$AGENT_STATE" ]] || { printf 'Not initialized.\n'; exit 0; }
    owned_state; pg_tools
    for name in service console; do if process_running "$name"; then printf '%s: running\n' "$name"; else printf '%s: stopped\n' "$name"; fi; done
    if db_running; then printf 'database: running\n'; else printf 'database: stopped\n'; fi ;;
  backup) backup_db ;;
  help|-h|--help) printf 'Usage: agent-service/scripts/dev.sh {init|start|stop|status|backup}\ninit starts only the owned PostgreSQL 16 database. start requires administrator credentials in the environment.\n' ;;
  *) fail 'Unknown action. Use help.' ;;
esac
