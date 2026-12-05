#!/usr/bin/env bash
# fe-pg diff guard: the only upstream files the fork may modify, move or delete are the Core-changes files
# (handbook/plans/active/2026-12-03-fe-pg/README.md#core-changes). New files are free.
#
#   diff_guard.sh [--upstream REF] [--head REF]
#   defaults: upstream/main and fe-pg
# Prints each offending path and exits 1; prints "diff guard: ok" and exits 0 otherwise.
set -euo pipefail

UPSTREAM=upstream/main
HEAD_REF=fe-pg
while [ $# -gt 0 ]; do
    case "$1" in
        --upstream) UPSTREAM=$2; shift 2 ;;
        --head) HEAD_REF=$2; shift 2 ;;
        *) echo "unknown argument: $1" >&2; exit 2 ;;
    esac
done

ALLOWED=(
    fe/pom.xml
    fe/settings.gradle.kts
    fe/fe-server/pom.xml
    fe/fe-server/build.gradle.kts
    bin/start_fe.sh
    fe/fe-core/src/main/java/com/starrocks/sql/parser/SqlParser.java
    handbook/plans/index.md
)

BASE=$(git merge-base "$UPSTREAM" "$HEAD_REF")
bad=0
while IFS= read -r path; do
    [ -z "$path" ] && continue
    allowed=0
    for a in "${ALLOWED[@]}"; do
        if [ "$path" = "$a" ]; then allowed=1; break; fi
    done
    if [ $allowed -eq 0 ]; then
        echo "diff guard: $path is an upstream file changed outside the Core-changes allowlist" >&2
        bad=1
    fi
done < <(git diff --name-only --diff-filter=MDR "$BASE" "$HEAD_REF")

if [ $bad -ne 0 ]; then
    echo "diff guard: FAILED (base $BASE)" >&2
    exit 1
fi
echo "diff guard: ok (base $BASE, head $HEAD_REF)"
