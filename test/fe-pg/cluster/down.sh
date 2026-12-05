#!/usr/bin/env bash
# Remove the fe-pg WS5 test cluster: containers, network and anonymous volumes. Touches only project fepg-ws5.
set -euo pipefail
ARGS=()
while [ $# -gt 0 ]; do   # --instance must be seen before env.sh is sourced
    if [ "$1" = --instance ]; then export FEPG_INSTANCE=$2; set -- "${@:3}"; else ARGS+=("$1"); set -- "${@:2}"; fi
done
set -- "${ARGS[@]+"${ARGS[@]}"}"
source "$(dirname "${BASH_SOURCE[0]}")/env.sh"
cd "$FEPG_CLUSTER_DIR"
export STARROCKS_OUTPUT   # compose needs the variable defined to parse the file
docker compose -f docker-compose.yml down --volumes --remove-orphans
