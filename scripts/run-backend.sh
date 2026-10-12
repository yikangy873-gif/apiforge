#!/usr/bin/env bash
# Foreground entry for process managers. Build first with start-backend.sh or Maven.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
source "$ROOT/scripts/runtime.sh"
ENV_FILE="${LINGYE_ENV_FILE:-$ROOT/scripts/run/catalog.env}"
if [[ -f "$ENV_FILE" ]]; then source "$ENV_FILE"; fi
export LINGYE_DATA="${LINGYE_DATA:-$ROOT/data}"
export LINGYE_PORT="${LINGYE_PORT:-18080}"
JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/}java"
CP="$ROOT/server/target/classes:$(cat "$ROOT/scripts/run/classpath.txt")"
cd "$ROOT/server"
exec "$JAVA_BIN" -cp "$CP" com.lingye.server.Main
