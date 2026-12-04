#!/bin/bash
# Entrypoint for the fe-pg WS5 test cluster BE. Registration is done by up.sh through ALTER SYSTEM.
set -euo pipefail
BE_HOME=/opt/starrocks/be
if [ "${FEPG_LOCAL_BE:-0}" = 1 ]; then
    # Locally built BE (up.sh --local-be), mounted read-only: link the binaries, copy conf, keep data private.
    mkdir -p "$BE_HOME/storage" "$BE_HOME/log"
    # start_be.sh writes into bin/ (pid file) and lib/ (udf-runtime), so those are real directories:
    # bin/ and conf/ are copied, lib/ holds a symlink per entry, everything else is linked whole.
    for d in /opt/output/be/*; do
        n=$(basename "$d")
        case "$n" in
            conf|storage|log) ;;
            bin) cp -r "$d" "$BE_HOME/bin" ;;
            lib) mkdir -p "$BE_HOME/lib"; for f in "$d"/*; do ln -sfn "$f" "$BE_HOME/lib/$(basename "$f")"; done ;;
            *) ln -sfn "$d" "$BE_HOME/$n" ;;
        esac
    done
    cp -r /opt/output/be/conf "$BE_HOME/conf"
fi
test -x "$BE_HOME/bin/start_be.sh" || { echo "no start_be.sh under $BE_HOME" >&2; exit 1; }
cat >> "$BE_HOME/conf/be.conf" <<CONF

# fepg-ws5 overrides
priority_networks = ${FEPG_SUBNET}
mem_limit = 3G
CONF
cd "$BE_HOME"
exec bash "$BE_HOME/bin/start_be.sh" --logconsole
