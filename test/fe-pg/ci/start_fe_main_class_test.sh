#!/usr/bin/env bash
# Script test for the STARROCKS_FE_MAIN_CLASS seam in bin/start_fe.sh.
# Inside a container from the FE image it starts a standalone FE from a built output with
# STARROCKS_FE_MAIN_CLASS=com.starrocks.pg.StarRocksFE, checks that a second start is refused, and stops it
# with stop_fe.sh.
#
#   start_fe_main_class_test.sh --output DIR [--image IMG]
#   --output DIR   build output holding fe/ (a ./build.sh --fe result)
#   --image IMG    FE image (default: $FEPG_FE_IMAGE, then starrocks/fe-ubuntu:4.1.7)
set -euo pipefail

OUTPUT=
IMAGE=${FEPG_FE_IMAGE:-starrocks/fe-ubuntu:4.1.7}
while [ $# -gt 0 ]; do
    case "$1" in
        --output) OUTPUT="$(CDPATH= cd "$2" && pwd)"; shift 2 ;;
        --image) IMAGE=$2; shift 2 ;;
        *) echo "unknown argument: $1" >&2; exit 2 ;;
    esac
done
test -n "$OUTPUT" || { echo "usage: $0 --output DIR [--image IMG]" >&2; exit 2; }
test -d "$OUTPUT/fe/lib" || { echo "$OUTPUT has no fe/lib; run ./build.sh --fe first" >&2; exit 1; }

NAME=fepg-${FEPG_INSTANCE:-ws1}-startfe-test
docker rm -f "$NAME" >/dev/null

# The test body runs inside the container; the mounted output stays read-only.
docker run --rm --name "$NAME" -v "$OUTPUT/fe:/opt/output/fe:ro" --entrypoint bash "$IMAGE" -c '
set -euo pipefail
RUN=/opt/fe-run
SRC=/opt/output/fe
mkdir -p $RUN/meta $RUN/log $RUN/temp
for d in lib webroot spark-dpp hive-udf arthas datadog; do
    if [ -e "$SRC/$d" ]; then ln -sfn "$SRC/$d" "$RUN/$d"; fi
done
cp -a "$SRC/bin" "$RUN/bin"
cp -a "$SRC/conf" "$RUN/conf"
IP=$(hostname -i | awk "{print \$1}")
cat >> $RUN/conf/fe.conf <<CONF
priority_networks = $IP/32
JAVA_OPTS = "-Xmx1g -Djava.security.policy=\${STARROCKS_HOME}/conf/udf_security.policy"
CONF
printf "pg_port = 5432\npg_require_tls = false\n" > $RUN/conf/pg.conf
export STARROCKS_HOME=$RUN
export STARROCKS_FE_MAIN_CLASS=com.starrocks.pg.StarRocksFE
PIDFILE=$RUN/bin/fe.pid

fail() { echo "FAIL: $*" >&2; echo "--- fe.out ---" >&2; tail -40 $RUN/log/fe.out >&2 || true; exit 1; }

echo "== start with STARROCKS_FE_MAIN_CLASS=$STARROCKS_FE_MAIN_CLASS"
bash $RUN/bin/start_fe.sh --daemon
for i in $(seq 1 90); do
    if [ -s $PIDFILE ] && kill -0 "$(cat $PIDFILE)" 2>/dev/null; then break; fi
    sleep 1
done
[ -s $PIDFILE ] || fail "no pid file after 90s"
PID=$(cat $PIDFILE)
CMD=$(ps -p "$PID" -o command= | head -1)
case "$CMD" in
    *" com.starrocks.pg.StarRocksFE"*) echo "ok: process $PID runs com.starrocks.pg.StarRocksFE" ;;
    *) fail "process $PID does not run the PG main class: $CMD" ;;
esac
for i in $(seq 1 30); do
    if grep -q "fe-pg effective config" $RUN/log/fe.out; then break; fi
    sleep 1
done
grep -q "fe-pg effective config" $RUN/log/fe.out || fail "the PG main class did not log its config"
echo "ok: PG main class logged its effective config"

echo "== second start must be refused"
set +e
OUT=$(bash $RUN/bin/start_fe.sh --daemon 2>&1)
RC=$?
set -e
echo "$OUT"
[ $RC -ne 0 ] || fail "second start exited 0"
echo "$OUT" | grep -q "Frontend running as process $PID" || fail "second start gave no refusal message"
kill -0 "$PID" || fail "the first FE died after the refused start"
echo "ok: second start refused (exit $RC)"

echo "== stop_fe.sh"
bash $RUN/bin/stop_fe.sh
! kill -0 "$PID" 2>/dev/null || fail "FE process $PID is still running after stop_fe.sh"
[ ! -e $PIDFILE ] || fail "pid file left behind after stop_fe.sh"
echo "ok: stop_fe.sh stopped the PG main class FE"
echo "PASS"
'
