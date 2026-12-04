#!/usr/bin/env bash
# Build the single routed issue for a red nightly run.
#   route_failure.sh RESULTS_DIR OUT_DIR
# Reads step outcomes from the environment (success|failure|skipped|cancelled), written by the workflow:
#   OUT_MERGE OUT_GUARD OUT_BUILD OUT_UNIT OUT_CLUSTER OUT_SMOKE OUT_DIFF_MYSQL OUT_DIFF_PG OUT_CORPUS OUT_SQLTEST
# plus UPSTREAM_OLD, UPSTREAM_NEW (the upstream commit range merged), RUN_URL.
# Writes OUT_DIR/title, OUT_DIR/body.md and OUT_DIR/label (the owning workstream, ws1..ws5). Exits 1 when
# nothing failed (nothing to report).
#
# Routing (WS5 doc, "Nightly upstream merge"): merge, diff guard and compile errors go to WS1; the MySQL-port
# differential, smoke (M1/M2) and SQL tester go to WS2; Postgres differential to WS3; corpus replay and smoke
# meta-command checks to WS4; cluster and harness problems stay with WS5.
set -euo pipefail
RESULTS=${1:?results dir}
OUT=${2:?out dir}
mkdir -p "$OUT"

declare -a ORDER=(MERGE GUARD BUILD UNIT CLUSTER SMOKE DIFF_MYSQL DIFF_PG CORPUS SQLTEST)
declare -A OWNER=([MERGE]=ws1 [GUARD]=ws1 [BUILD]=ws1 [UNIT]=ws1 [CLUSTER]=ws5 [SMOKE]=ws2 [DIFF_MYSQL]=ws2 [DIFF_PG]=ws3 [CORPUS]=ws4 [SQLTEST]=ws2)
declare -A LOGFILE=([MERGE]=merge.log [GUARD]=guard.log [BUILD]=build.log [UNIT]=unit.log [CLUSTER]=cluster.log [SMOKE]=smoke.log [DIFF_MYSQL]=diff_mysql.log [DIFF_PG]=diff_pg.log [CORPUS]=corpus.log [SQLTEST]=sqltest.log)

failed=()
for s in "${ORDER[@]}"; do
    v=OUT_$s
    if [ "${!v:-skipped}" = failure ]; then failed+=("$s"); fi
done
if [ ${#failed[@]} -eq 0 ]; then echo "no failed step" >&2; exit 1; fi

first=${failed[0]}
label=${OWNER[$first]}
# A smoke failure in a catalog meta-command check belongs to WS4.
if [ "$first" = SMOKE ] && grep -qE "test_(dt|d_table|dn|l|metadata_get_|inspect_reflection|reflect_table).*(FAILED|failed)" "$RESULTS/smoke.log" 2>/dev/null; then
    label=ws4
fi
firstline=$(grep -m1 -E "^(FAIL|FAILED|ERROR|E  )|error:|diff guard:|CONFLICT" "$RESULTS/${LOGFILE[$first]}" 2>/dev/null || true)
[ -n "$firstline" ] || firstline="(see the log; no FAIL/ERROR line found)"

{
    echo "fe-pg nightly is red: ${first,,} failed (owner: $label)."
    echo
    echo "- Run: ${RUN_URL:-unknown}"
    echo "- Upstream commit range merged: \`${UPSTREAM_OLD:-?}..${UPSTREAM_NEW:-?}\`"
    echo "- Failing suite: \`${first}\`"
    echo "- First failing test or error: \`${firstline}\`"
    echo "- All failed steps: ${failed[*]}"
    echo
    echo "Step outcomes:"
    for s in "${ORDER[@]}"; do v=OUT_$s; echo "- $s: ${!v:-skipped}"; done
} > "$OUT/body.md"
echo "[fe-pg nightly] ${first,,} failed on upstream ${UPSTREAM_NEW:-?}" > "$OUT/title"
echo "$label" > "$OUT/label"
