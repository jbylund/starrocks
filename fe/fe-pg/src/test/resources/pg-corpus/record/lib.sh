#!/usr/bin/env bash
# Shared helpers. Source this file.
# RAW_DIR receives one raw Postgres log slice per run: <client>__<variant>.log
export PG_NAME=${PG_NAME:-fepg-ws4-pg}
export PG_PORT=${PG_PORT:-56401}
export PGPASSWORD=fepg
unset CDPATH
RECORD_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$RECORD_DIR/../../../../../../.." && pwd)"
RAW_DIR=${RAW_DIR:-$REPO_ROOT/.venv-fepg/raw}
PY=${PY:-$REPO_ROOT/.venv-fepg/bin/python}
mkdir -p "$RAW_DIR"

# run_logged <name> <command...>: run the command, save only the Postgres log lines it caused.
run_logged() {
  local name=$1; shift
  local before after
  before=$(docker logs "$PG_NAME" 2>&1 | wc -l)
  "$@"
  sleep 1
  after=$(docker logs "$PG_NAME" 2>&1 | wc -l)
  docker logs "$PG_NAME" 2>&1 | sed -n "$((before+1)),${after}p" > "$RAW_DIR/$name.log"
  echo "recorded $name: $((after-before)) log lines"
}
