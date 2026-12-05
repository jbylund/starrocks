#!/bin/bash
# Entrypoint for the fe-pg WS5 test cluster FEs.
# /opt/output/fe (read-only) is the build output under test. Build a private STARROCKS_HOME from it:
# the immutable parts are symlinked, bin/ and conf/ are copied so they can be patched.
set -euo pipefail

SRC=/opt/output/fe
RUN=/opt/fe-run
ROLE=${FEPG_ROLE:?}

test -d "$SRC/lib" || { echo "no $SRC/lib: STARROCKS_OUTPUT does not hold a built fe" >&2; exit 1; }

mkdir -p "$RUN/meta" "$RUN/log" "$RUN/temp"
for d in lib webroot spark-dpp hive-udf arthas datadog; do
    if [ -e "$SRC/$d" ]; then ln -sfn "$SRC/$d" "$RUN/$d"; fi
done
rm -rf "$RUN/bin" "$RUN/conf"
cp -a "$SRC/bin" "$RUN/bin"
cp -a "$SRC/conf" "$RUN/conf"

MAIN_CLASS=${STARROCKS_FE_MAIN_CLASS:-com.starrocks.StarRocksFE}
if ! grep -q 'STARROCKS_FE_MAIN_CLASS' "$RUN/bin/start_fe.sh"; then
    # start_fe.sh predates WS1's seam: patch the copy (never the mounted output) to honour the variable.
    sed -i 's/ com\.starrocks\.StarRocksFE / ${STARROCKS_FE_MAIN_CLASS:-com.starrocks.StarRocksFE} /' "$RUN/bin/start_fe.sh"
    echo "fepg: start_fe.sh has no STARROCKS_FE_MAIN_CLASS support; patched the private copy"
fi
export STARROCKS_FE_MAIN_CLASS="$MAIN_CLASS"

cat >> "$RUN/conf/fe.conf" <<CONF

# fepg-ws5 overrides
priority_networks = ${FEPG_SUBNET}
sys_log_level = INFO
JAVA_OPTS = "-Dlog4j2.formatMsgNoLookups=true -Xmx${FEPG_JAVA_XMX:-2g} -XX:+UseG1GC -Djava.security.policy=\${STARROCKS_HOME}/conf/udf_security.policy"
CONF

# PG settings read by fe-pg (WS1). Harmless for the stock main class. Cleartext is fine inside the test network.
cat > "$RUN/conf/pg.conf" <<CONF
pg_port = 5432
pg_require_tls = false
CONF

ARGS=(--logconsole)
if [ "$ROLE" != leader ]; then
    ARGS+=(--helper "${FEPG_HELPER:?}")
fi
echo "fepg: role=$ROLE main_class=$MAIN_CLASS args=${ARGS[*]}"
cd "$RUN"
exec bash "$RUN/bin/start_fe.sh" "${ARGS[@]}"
