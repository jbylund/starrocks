#!/usr/bin/env bash
# Record pgJDBC (latest) with JDK 21 and Maven from the sr-dev container.
# The sr-dev container only mounts the scratch tree, so the jar must live under it.
# Needs the Postgres container to be reachable as host.docker.internal:$PG_PORT.
set -euo pipefail
unset CDPATH
source "$(dirname "$0")/lib.sh"
VER=${PGJDBC_VERSION:-42.7.15}
LIB=$REPO_ROOT/.venv-fepg/pgjdbc
SRDEV=${SRDEV:-/Users/joseph.bylund/scratch/fe-pg-tools/sr-dev}
mkdir -p "$LIB/classes"
# PGJDBC_JAR may point at a jar you already have. Otherwise fetch it with Maven through the
# repositories in ~/.m2/settings.xml (that needs working credentials for them).
JAR=${PGJDBC_JAR:-$LIB/postgresql-$VER.jar}
if [ ! -f "$JAR" ]; then
  "$SRDEV" mvn -q org.apache.maven.plugins:maven-dependency-plugin:3.6.1:copy \
    -Dartifact=org.postgresql:postgresql:$VER -DoutputDirectory="$LIB"
fi
"$SRDEV" javac -cp "$JAR" -d "$LIB/classes" "$RECORD_DIR/pgjdbc/Record.java"
URL="jdbc:postgresql://host.docker.internal:$PG_PORT/sr"
java_run() { "$SRDEV" java -cp "$JAR:$LIB/classes" Record "$1"; }
run_logged "pgjdbc__default" java_run "$URL?ApplicationName=fepg-rec"
run_logged "pgjdbc__simple" java_run "$URL?preferQueryMode=simple"
