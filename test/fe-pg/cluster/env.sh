#!/usr/bin/env bash
# Shared settings for up.sh / down.sh. Source it; do not run it.
FEPG_CLUSTER_DIR="$(CDPATH= cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
FEPG_REPO_ROOT="$(CDPATH= cd "$FEPG_CLUSTER_DIR/../../.." && pwd)"
export STARROCKS_OUTPUT="${STARROCKS_OUTPUT:-$FEPG_REPO_ROOT/output}"
export COMPOSE_PROJECT_NAME=fepg-ws5

# Host ports (WS5 range 56500-56599).
export FEPG_PORT_POSTGRES=56501
export FEPG_PORT_LEADER_MYSQL=56510
export FEPG_PORT_LEADER_HTTP=56511
export FEPG_PORT_FOLLOWER_MYSQL=56512
export FEPG_PORT_FOLLOWER_HTTP=56513
export FEPG_PORT_OBSERVER_MYSQL=56514
export FEPG_PORT_OBSERVER_HTTP=56515
export FEPG_PORT_BE_HTTP=56520
export FEPG_PORT_OBSERVER_PG=56532

export FEPG_SUBNET="${FEPG_SUBNET:-172.31.56.0/24}"
export FEPG_IP_LEADER="${FEPG_IP_LEADER:-172.31.56.10}"
export FEPG_IP_FOLLOWER="${FEPG_IP_FOLLOWER:-172.31.56.11}"
export FEPG_IP_OBSERVER="${FEPG_IP_OBSERVER:-172.31.56.12}"
export FEPG_IP_BE="${FEPG_IP_BE:-172.31.56.20}"
export FEPG_IP_PG="${FEPG_IP_PG:-172.31.56.30}"

# Images. The BE has no local build on macOS, so it comes from Docker Hub. See README for the choice.
export FEPG_FE_IMAGE="${FEPG_FE_IMAGE:-starrocks/fe-ubuntu:4.1.7}"
export FEPG_BE_IMAGE="${FEPG_BE_IMAGE:-starrocks/be-ubuntu:4.1.8}"
export FEPG_PG_PASSWORD="${FEPG_PG_PASSWORD:-fepg}"

# Main class of the observer. up.sh --pg sets the PG class.
export FEPG_OBSERVER_MAIN_CLASS="${FEPG_OBSERVER_MAIN_CLASS:-com.starrocks.StarRocksFE}"

fepg_sql() { # run SQL on the leader through its own container
    docker exec -i fepg-ws5-fe-leader mysql -h127.0.0.1 -P9030 -uroot -B "$@"
}
