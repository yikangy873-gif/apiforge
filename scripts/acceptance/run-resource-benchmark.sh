#!/usr/bin/env bash
# Builds this checkout only. The Java harness owns a new temporary PostgreSQL cluster.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
source "$ROOT/scripts/runtime.sh"
lingye_maven
lingye_pg_bin
export LANG=C LC_ALL=C LINGYE_PG_BIN="$PG_BIN"
LABEL="${1:-current}"
OUTPUT="${2:-/tmp/lingye-resource-$LABEL.json}"
RUN_DIR="$(mktemp -d /tmp/lingye-resource-benchmark.XXXXXX)"
"$MVN" -q -f "$ROOT/server/pom.xml" -DskipTests test-compile \
  org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath \
  -Dmdep.includeScope=test -Dmdep.outputFile="$RUN_DIR/dependencies.classpath"
CP="$ROOT/server/target/classes:$ROOT/server/target/test-classes:$(cat "$RUN_DIR/dependencies.classpath")"
"$JAVA_HOME/bin/javac" -encoding UTF-8 -cp "$CP" -d "$RUN_DIR/classes" \
  "$ROOT/scripts/acceptance/ResourceConcurrencyBenchmark.java"
"$JAVA_HOME/bin/java" -Xms256m -Xmx1024m -Duser.language=en -Duser.country=US \
  -cp "$RUN_DIR/classes:$CP" com.lingye.server.contract.ResourceConcurrencyBenchmark \
  --loops=100 --warmup=20 --seed=20261018 "--label=$LABEL" "--output=$OUTPUT"
