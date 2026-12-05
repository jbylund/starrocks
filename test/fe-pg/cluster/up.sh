#!/usr/bin/env bash
# Start the fe-pg WS5 test cluster and wait until every node is alive.
#   up.sh [--output DIR] [--pg] [--fe-image IMG] [--be-image IMG]
#   --output DIR   build output holding fe/ (default: $STARROCKS_OUTPUT or <repo>/output)
#   --pg           start the observer with com.starrocks.pg.StarRocksFE (needs WS1 in the build)
#   --local-be [DIR]  run the BE from a local build (default <output>/be) instead of the release image;
#                  use it when the FE is built from main and the release BE is too old for it
set -euo pipefail
ARGS=()
while [ $# -gt 0 ]; do   # --instance must be seen before env.sh is sourced
    if [ "$1" = --instance ]; then export FEPG_INSTANCE=$2; set -- "${@:3}"; else ARGS+=("$1"); set -- "${@:2}"; fi
done
set -- "${ARGS[@]+"${ARGS[@]}"}"
source "$(dirname "${BASH_SOURCE[0]}")/env.sh"

while [ $# -gt 0 ]; do
    case "$1" in
        --output) STARROCKS_OUTPUT="$(CDPATH= cd "$2" && pwd)"; export STARROCKS_OUTPUT; shift 2 ;;
        --pg) export FEPG_OBSERVER_MAIN_CLASS=com.starrocks.pg.StarRocksFE; shift ;;
        --fe-image) export FEPG_FE_IMAGE="$2"; shift 2 ;;
        --be-image) export FEPG_BE_IMAGE="$2"; shift 2 ;;
        --local-be)
            if [ $# -gt 1 ] && [ "${2#--}" = "$2" ]; then FEPG_BE_OUTPUT="$(CDPATH= cd "$2" && pwd)"; shift; fi
            FEPG_LOCAL_BE=1; shift ;;
        *) echo "unknown argument: $1" >&2; exit 2 ;;
    esac
done

test -d "$STARROCKS_OUTPUT/fe/lib" || { echo "STARROCKS_OUTPUT=$STARROCKS_OUTPUT has no fe/lib; build first" >&2; exit 1; }
echo "output=$STARROCKS_OUTPUT observer_main_class=$FEPG_OBSERVER_MAIN_CLASS fe=$FEPG_FE_IMAGE be=$FEPG_BE_IMAGE"

cd "$FEPG_CLUSTER_DIR"
DC=(docker compose -f docker-compose.yml)
if [ "${FEPG_LOCAL_BE:-0}" = 1 ]; then
    export FEPG_BE_OUTPUT="${FEPG_BE_OUTPUT:-$STARROCKS_OUTPUT/be}"
    test -x "$FEPG_BE_OUTPUT/lib/starrocks_be" || { echo "no lib/starrocks_be under $FEPG_BE_OUTPUT; build the BE first" >&2; exit 1; }
    DC+=(-f docker-compose.localbe.yml)
    echo "local BE: $FEPG_BE_OUTPUT"
fi

wait_for() { # wait_for <description> <timeout-seconds> <command...>
    local what=$1 timeout=$2; shift 2
    local end=$((SECONDS + timeout))
    until "$@" >/dev/null 2>&1; do
        if [ $SECONDS -ge $end ]; then echo "timeout waiting for $what" >&2; return 1; fi
        sleep 3
    done
    echo "ready: $what"
}

alive_count() { # alive_count <SHOW statement> -> number of rows whose Alive column is true
    fepg_sql -e "$1" | awk -F'\t' 'NR==1{for(i=1;i<=NF;i++) if($i=="Alive") c=i; next} c && tolower($c)=="true"{n++} END{print n+0}'
}

"${DC[@]}" up -d postgres fe-leader
wait_for "leader FE healthy" 300 bash -c "[ \"\$(docker inspect -f '{{.State.Health.Status}}' fepg-$FEPG_INSTANCE-fe-leader)\" = healthy ]"

# Register nodes first (the way the operator does), then start them.
fepg_sql -e "ALTER SYSTEM ADD FOLLOWER \"$FEPG_IP_FOLLOWER:9010\""
fepg_sql -e "ALTER SYSTEM ADD OBSERVER \"$FEPG_IP_OBSERVER:9010\""
fepg_sql -e "ALTER SYSTEM ADD BACKEND \"$FEPG_IP_BE:9050\""
"${DC[@]}" up -d fe-follower fe-observer be

wait_for "3 frontends alive" 300 bash -c "[ \"\$($(declare -f fepg_sql alive_count); alive_count 'SHOW FRONTENDS')\" = 3 ]"
wait_for "backend alive" 300 bash -c "[ \"\$($(declare -f fepg_sql alive_count); alive_count 'SHOW BACKENDS')\" = 1 ]"

# The FE is built from upstream main, but the BE image is the newest release (4.1.x). Main's global late
# materialization plans _tablet_id_/_source_id_ columns that the 4.1 BE rejects, so turn it off for the cluster.
# One BE means one replica.
fepg_sql -e "SET GLOBAL enable_global_late_materialization = false"
fepg_sql -e "ADMIN SET FRONTEND CONFIG ('default_replication_num' = '1')"
wait_for "postgres healthy" 60 bash -c "[ \"\$(docker inspect -f '{{.State.Health.Status}}' fepg-$FEPG_INSTANCE-postgres)\" = healthy ]"
# The cluster is ready when the observer answers on its own MySQL port too.
wait_for "observer MySQL port" 120 docker exec fepg-$FEPG_INSTANCE-fe-observer mysql -h127.0.0.1 -P9030 -uroot -e 'select 1'

cat <<MSG

fepg-$FEPG_INSTANCE cluster is up.
  leader   mysql 127.0.0.1:$FEPG_PORT_LEADER_MYSQL   http $FEPG_PORT_LEADER_HTTP
  follower mysql 127.0.0.1:$FEPG_PORT_FOLLOWER_MYSQL   http $FEPG_PORT_FOLLOWER_HTTP
  observer mysql 127.0.0.1:$FEPG_PORT_OBSERVER_MYSQL   http $FEPG_PORT_OBSERVER_HTTP   pg 127.0.0.1:$FEPG_PORT_OBSERVER_PG (needs --pg)
  be       http  127.0.0.1:$FEPG_PORT_BE_HTTP
  postgres 127.0.0.1:$FEPG_PORT_POSTGRES (user postgres, password $FEPG_PG_PASSWORD)
MSG
