#!/usr/bin/env bash
# Re-record the whole corpus: fresh Postgres 14, every client, then build the jsonl files and ranking.md.
# Skip pgJDBC with SKIP_PGJDBC=1 (needs a pgJDBC jar: see README.md).
set -euo pipefail
unset CDPATH
HERE="$(cd "$(dirname "$0")" && pwd)"
source "$HERE/lib.sh"
rm -f "$RAW_DIR"/*.log
"$HERE/pg_up.sh"
"$HERE/psql_run.sh"
if [ "${SKIP_PGJDBC:-0}" != 1 ]; then "$HERE/pgjdbc_run.sh"; fi
"$HERE/python_run.sh"
OUT="$HERE/.."
"$PY" "$HERE/build_corpus.py" "$RAW_DIR" "$OUT"
"$PY" "$HERE/ranking.py" "$OUT" > "$OUT/ranking.md"
