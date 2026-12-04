#!/usr/bin/env bash
# Start (or recreate) the reference Postgres 14 and load seed.sql.
# log_statement=all logs simple statements as "statement: ..." and extended-protocol
# executions as "execute <name>: ..." with a DETAIL line carrying the bound parameters.
set -euo pipefail
unset CDPATH
HERE="$(cd "$(dirname "$0")" && pwd)"
NAME=${PG_NAME:-fepg-ws4-pg}
NET=${PG_NET:-fepg-ws4-net}
PORT=${PG_PORT:-56401}
docker network inspect "$NET" >/dev/null || docker network create "$NET"
docker rm -f "$NAME" >/dev/null 2>&1 || true
docker run -d --name "$NAME" --network "$NET" -p "$PORT:5432" \
  -e POSTGRES_PASSWORD=fepg -e POSTGRES_DB=sr postgres:14 \
  -c log_statement=all -c 'log_line_prefix=%m [%p] ' -c log_parameter_max_length=-1
until docker exec "$NAME" pg_isready -U postgres -d sr -h 127.0.0.1 >/dev/null 2>&1; do sleep 1; done
sleep 2
docker exec -i "$NAME" psql -U postgres -d sr -v ON_ERROR_STOP=1 -q < "$HERE/../seed.sql"
echo "postgres up on localhost:$PORT (user postgres, password fepg, db sr)"
