#!/usr/bin/env bash
# Shared settings for up.sh / down.sh. Source it; do not run it.
FEPG_CLUSTER_DIR="$(CDPATH= cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
FEPG_REPO_ROOT="$(CDPATH= cd "$FEPG_CLUSTER_DIR/../../.." && pwd)"
export STARROCKS_OUTPUT="${STARROCKS_OUTPUT:-$FEPG_REPO_ROOT/output}"

# Instance: several independent clusters can run at once, one per agent. Each has its own compose project,
# container names, network, subnet and host port range.
#   instance  port base  subnet octet
#   ws5       56500      56
#   ws2       56200      52
#   ws3       56300      53
#   ws4       56400      54
#   coord     56600      60
export FEPG_INSTANCE="${FEPG_INSTANCE:-ws5}"
case "$FEPG_INSTANCE" in
    ws5) _base=56500; _octet=56 ;;
    ws2) _base=56200; _octet=52 ;;
    ws3) _base=56300; _octet=53 ;;
    ws4) _base=56400; _octet=54 ;;
    coord) _base=56600; _octet=60 ;;
    *) echo "unknown FEPG_INSTANCE=$FEPG_INSTANCE (ws5, ws2, ws3, ws4, coord)" >&2; return 1 2>/dev/null || exit 1 ;;
esac
export COMPOSE_PROJECT_NAME="fepg-$FEPG_INSTANCE"
export FEPG_PORT_BASE=$_base
export FEPG_PORT_POSTGRES=$((_base + 1))
export FEPG_PORT_LEADER_MYSQL=$((_base + 10))
export FEPG_PORT_LEADER_HTTP=$((_base + 11))
export FEPG_PORT_FOLLOWER_MYSQL=$((_base + 12))
export FEPG_PORT_FOLLOWER_HTTP=$((_base + 13))
export FEPG_PORT_OBSERVER_MYSQL=$((_base + 14))
export FEPG_PORT_OBSERVER_HTTP=$((_base + 15))
export FEPG_PORT_BE_HTTP=$((_base + 20))
export FEPG_PORT_OBSERVER_PG=$((_base + 32))

_net="172.31.$_octet"
export FEPG_SUBNET="${FEPG_SUBNET:-$_net.0/24}"
export FEPG_IP_LEADER="${FEPG_IP_LEADER:-$_net.10}"
export FEPG_IP_FOLLOWER="${FEPG_IP_FOLLOWER:-$_net.11}"
export FEPG_IP_OBSERVER="${FEPG_IP_OBSERVER:-$_net.12}"
export FEPG_IP_BE="${FEPG_IP_BE:-$_net.20}"
export FEPG_IP_PG="${FEPG_IP_PG:-$_net.30}"

# Images. The BE has no local build on macOS, so it comes from Docker Hub. See README for the choice.
export FEPG_FE_IMAGE="${FEPG_FE_IMAGE:-starrocks/fe-ubuntu:4.1.7}"
export FEPG_BE_IMAGE="${FEPG_BE_IMAGE:-starrocks/be-ubuntu:4.1.8}"
export FEPG_PG_PASSWORD="${FEPG_PG_PASSWORD:-fepg}"

# Main class of the observer. up.sh --pg sets the PG class.
export FEPG_OBSERVER_MAIN_CLASS="${FEPG_OBSERVER_MAIN_CLASS:-com.starrocks.StarRocksFE}"

fepg_sql() { # run SQL on the leader through its own container
    docker exec -i "fepg-$FEPG_INSTANCE-fe-leader" mysql -h127.0.0.1 -P9030 -uroot -B "$@"
}
