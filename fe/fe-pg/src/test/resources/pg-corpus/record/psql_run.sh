#!/usr/bin/env bash
# Record psql: the host psql (latest major) and the psql of the postgres:18 container.
set -euo pipefail
unset CDPATH
source "$(dirname "$0")/lib.sh"
HERE="$RECORD_DIR"
host_psql() { psql -X -h localhost -p "$PG_PORT" -U postgres -d sr -f "$HERE/psql_session.sql" >/dev/null; }
cont_psql() { docker exec -i -e PGPASSWORD=fepg "$PG_NAME" psql -X -h 127.0.0.1 -U postgres -d sr -f - >/dev/null < "$HERE/psql_session.sql"; }
HOSTV=$(psql --version | sed -E 's/.* ([0-9]+)\..*/\1/')
run_logged "psql__v$HOSTV" host_psql
run_logged "psql__vcont" cont_psql
# tab completion through a pty (best effort)
run_logged "psql__tab_v$HOSTV" "$PY" "$HERE/psql_tab.py"
