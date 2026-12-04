#!/usr/bin/env bash
# Remove the fe-pg WS5 test cluster: containers, network and anonymous volumes. Touches only project fepg-ws5.
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/env.sh"
cd "$FEPG_CLUSTER_DIR"
export STARROCKS_OUTPUT   # compose needs the variable defined to parse the file
docker compose -f docker-compose.yml down --volumes --remove-orphans
