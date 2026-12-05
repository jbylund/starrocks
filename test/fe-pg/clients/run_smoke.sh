#!/usr/bin/env bash
# Run the per-client smoke tests against one PG endpoint.
#   run_smoke.sh [--instance ws5|ws2|ws3|ws4|coord] --kind postgres|fepg [--host H] [--port P] [--built M0|M1|M2|M3] [--client psql,pgjdbc,...] [-- pytest args]
# Defaults: fepg -> the instance's observer PG port (base+32); postgres -> the instance's reference container (base+1).
# Checks needing a milestone later than --built are expected failures. Validate the harness itself with
#   run_smoke.sh --kind postgres        (every check must pass)
set -euo pipefail
HERE="$(CDPATH= cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(CDPATH= cd "$HERE/../../.." && pwd)"
PY="${FEPG_PYTHON:-$ROOT/.venv-fepg/bin/python}"
KIND=fepg; BUILT=M3; CLIENTS="psql,pgjdbc,psycopg3,psycopg2,sqlalchemy"; EXTRA=()
while [ $# -gt 0 ]; do
    case "$1" in
        --instance) export FEPG_INSTANCE=$2; shift 2 ;;
        --kind) KIND=$2; shift 2 ;;
        --host) export FEPG_SMOKE_HOST=$2; shift 2 ;;
        --port) export FEPG_SMOKE_PORT=$2; shift 2 ;;
        --user) export FEPG_SMOKE_USER=$2; shift 2 ;;
        --password) export FEPG_SMOKE_PASSWORD=$2; shift 2 ;;
        --dbname) export FEPG_SMOKE_DBNAME=$2; shift 2 ;;
        --built) BUILT=$2; shift 2 ;;
        --client) CLIENTS=$2; shift 2 ;;
        --json-out) EXTRA+=(--json-out "$2"); shift 2 ;;
        --) shift; EXTRA+=("$@"); break ;;
        *) echo "unknown argument: $1" >&2; exit 2 ;;
    esac
done
export FEPG_SMOKE_KIND=$KIND
FILES=()
IFS=, read -ra C <<<"$CLIENTS"
for c in "${C[@]}"; do FILES+=("$HERE/test_$c.py"); done
cd "$HERE"
exec "$PY" -m pytest -p no:cacheprovider --built "$BUILT" -ra "${EXTRA[@]}" "${FILES[@]}"
