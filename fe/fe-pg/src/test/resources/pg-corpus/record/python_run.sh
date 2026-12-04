#!/usr/bin/env bash
# Record psycopg 3, psycopg2 and SQLAlchemy (both drivers). Needs .venv-fepg (see README).
set -euo pipefail
unset CDPATH
source "$(dirname "$0")/lib.sh"
export PG_PORT
run_logged psycopg3__default "$PY" "$RECORD_DIR/psycopg3_run.py"
run_logged psycopg2__default "$PY" "$RECORD_DIR/psycopg2_run.py"
run_logged sqlalchemy__psycopg "$PY" "$RECORD_DIR/sqlalchemy_run.py" psycopg
run_logged sqlalchemy__psycopg2 "$PY" "$RECORD_DIR/sqlalchemy_run.py" psycopg2
