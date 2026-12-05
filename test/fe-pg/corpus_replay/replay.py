#!/usr/bin/env python3
"""Catalog corpus replay.

Reads the WS4 corpus files (fe/fe-pg/src/test/resources/pg-corpus/*.jsonl), one JSON object per line:
  {"client","id","sql","params"|null,"columns":[{"name","type_oid","type_name"}],"protocol":"simple"|"extended","purpose"}
and replays each statement against the PG port with libpq (psycopg's low-level connection, so the simple
protocol is really simple and the extended one really is Parse/Bind/Execute with $n parameters). A statement
passes when it runs without error and its result column names and type OIDs equal the recorded ones.
Prints a pass rate per client. Exit code 1 when any statement fails (or the pass rate is below --min-pass-rate).

  replay.py [--corpus-dir DIR] [--target fepg|postgres] [--client NAME] [--min-pass-rate 1.0] [--json-out FILE] [-v]

--target postgres replays against the reference postgres:18 container (use it to validate the harness and to
re-record expectations; the corpus was recorded from stock Postgres).
"""
import argparse
import collections
import json
import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

import psycopg  # noqa: E402
from psycopg import pq  # noqa: E402

from fepg import config  # noqa: E402

REPO = pathlib.Path(__file__).resolve().parents[3]
DEFAULT_DIR = REPO / "fe" / "fe-pg" / "src" / "test" / "resources" / "pg-corpus"


def encode_param(p):
    if isinstance(p, dict) and "value" in p:
        p = p["value"]
    if p is None:
        return None
    if isinstance(p, bool):
        return b"t" if p else b"f"
    if isinstance(p, (list, dict)):
        return json.dumps(p).encode()
    return str(p).encode()


def run_statement(conn, rec):
    """Return (ok, detail, got_columns)."""
    pgconn = conn.pgconn
    sql = rec["sql"].encode()
    head = rec["sql"].lstrip()[:8].upper()
    if head.startswith("DECLARE") and pgconn.transaction_status == pq.TransactionStatus.IDLE:
        pgconn.exec_(b"BEGIN")  # recorded inside the client's implicit transaction
    try:
        if rec.get("protocol") == "extended" or rec.get("params") is not None:
            params = [encode_param(p) for p in (rec.get("params") or [])]
            res = pgconn.exec_params(sql, params)
        else:
            res = pgconn.exec_(sql)
    except psycopg.Error as e:
        return False, f"client error: {e}", None
    if res.status == pq.ExecStatus.COPY_OUT:  # the statement ran; drain the copy stream
        while True:
            n, _ = pgconn.get_copy_data(0)
            if n == -1:
                break
        while pgconn.get_result():
            pass
        return True, "", []
    if res.status not in (pq.ExecStatus.TUPLES_OK, pq.ExecStatus.COMMAND_OK, pq.ExecStatus.EMPTY_QUERY):
        return False, f"{pq.ExecStatus(res.status).name}: {(res.error_message or b'').decode(errors='replace').strip()[:200]}", None
    if head.startswith("CLOSE") and pgconn.transaction_status != pq.TransactionStatus.IDLE:
        pgconn.exec_(b"COMMIT")
    got = [{"name": res.fname(i).decode(), "type_oid": res.ftype(i)} for i in range(res.nfields)]
    return True, "", got


# v1 documented difference: StarRocks types carry no PG tag, so PG's name/char/oid/reg* catalog columns arrive as
# text and integers. Drivers read them the same way. Compare by these classes unless --strict-types.
# aclitem (1033) is sent in its text form, so aclitem and aclitem[] (1034) count as text and text[].
TYPE_CLASS = {19: "text", 18: "text", 25: "text", 1042: "text", 1043: "text", 1033: "text",
              26: "int", 24: "int", 2205: "int", 2206: "int", 4089: "int", 28: "int", 23: "int", 20: "int", 21: "int",
              1003: "text[]", 1002: "text[]", 1009: "text[]", 1014: "text[]", 1015: "text[]", 1034: "text[]",
              1028: "int[]", 30: "int[]", 22: "int[]", 1005: "int[]", 1007: "int[]", 1016: "int[]"}
STRICT_TYPES = False


def _type_key(oid):
    return oid if STRICT_TYPES else TYPE_CLASS.get(oid, oid)


def compare_columns(expected, got):
    exp = [(c["name"], _type_key(int(c["type_oid"]))) for c in expected or []]
    have = [(c["name"], _type_key(c["type_oid"])) for c in got]
    if exp == have:
        return ""
    if len(exp) != len(have):
        return f"column count {len(have)} != expected {len(exp)}: got {[n for n, _ in have]}"
    diffs = [f"col {i}: got {h} expected {e}" for i, (e, h) in enumerate(zip(exp, have)) if e != h]
    return "; ".join(diffs[:5])


def main():
    config.apply_instance_arg()
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--corpus-dir", default=str(DEFAULT_DIR))
    ap.add_argument("--target", choices=["fepg", "postgres"], default="fepg")
    ap.add_argument("--client")
    ap.add_argument("--load-seed", metavar="FILE", help="run this SQL file first; default <corpus-dir>/seed.sql for "
                    "postgres and <corpus-dir>/seed_starrocks.sql (PG syntax our dialect accepts) for fepg")
    ap.add_argument("--no-seed", action="store_true", help="do not load any seed file")
    ap.add_argument("--strict-types", action="store_true",
                    help="compare type OIDs exactly (default treats name/char/oid/reg* as their text/int equivalents)")
    ap.add_argument("--min-pass-rate", type=float, default=1.0)
    ap.add_argument("--json-out")
    ap.add_argument("-v", "--verbose", action="store_true")
    a = ap.parse_args()
    global STRICT_TYPES
    STRICT_TYPES = a.strict_types

    files = sorted(pathlib.Path(a.corpus_dir).glob("*.jsonl"))
    if not files:
        print(f"no *.jsonl files in {a.corpus_dir}", file=sys.stderr)
        return 2
    ep = config.reference_pg() if a.target == "postgres" else config.fepg()
    default_seed = "seed.sql" if a.target == "postgres" else "seed_starrocks.sql"
    seed_file = a.load_seed or str(pathlib.Path(a.corpus_dir) / default_seed)
    a.load_seed = None if a.no_seed or not pathlib.Path(seed_file).exists() else seed_file
    if a.load_seed:
        print(f"loading seed {a.load_seed}")
        sconn = config.connect_pg(ep)
        sconn.execute(pathlib.Path(a.load_seed).read_text())
        sconn.close()
    stats = collections.defaultdict(lambda: {"total": 0, "pass": 0})
    failures = []
    conns = {}
    for f in files:
        for n, line in enumerate(f.read_text(encoding="utf-8").splitlines(), 1):
            if not line.strip():
                continue
            rec = json.loads(line)
            client = rec["client"]
            if a.client and client != a.client:
                continue
            conn = conns.get(client)
            if conn is None or conn.closed:
                conn = conns[client] = config.connect_pg(ep)
            ok, detail, got = run_statement(conn, rec)
            if ok:
                detail = compare_columns(rec.get("columns"), got)
                ok = not detail
            if conn.pgconn.transaction_status == pq.TransactionStatus.INERROR:
                conn.pgconn.exec_(b"ROLLBACK")
            s = stats[client]
            s["total"] += 1
            s["pass"] += ok
            if not ok:
                failures.append({"client": client, "id": rec.get("id"), "file": f.name, "line": n,
                                 "purpose": rec.get("purpose"), "sql": rec["sql"][:300], "detail": detail})
    print("corpus replay against %s" % a.target)
    worst = 1.0
    for client, s in sorted(stats.items()):
        rate = s["pass"] / s["total"] if s["total"] else 1.0
        worst = min(worst, rate)
        print(f"  {client:14s} {s['pass']:4d}/{s['total']:<4d} {rate:7.1%}")
    total = sum(s["total"] for s in stats.values())
    passed = sum(s["pass"] for s in stats.values())
    print(f"  {'ALL':14s} {passed:4d}/{total:<4d} {(passed / total if total else 1):7.1%}")
    for fl in failures[: (None if a.verbose else 15)]:
        print(f"FAIL {fl['client']}/{fl['id']} ({fl['file']}:{fl['line']}): {fl['detail']}\n     {fl['sql'][:160]!r}")
    if len(failures) > 15 and not a.verbose:
        print(f"... {len(failures) - 15} more failures (use -v or --json-out)")
    if a.json_out:
        pathlib.Path(a.json_out).write_text(json.dumps({"target": a.target, "stats": stats, "failures": failures}, indent=2))
    return 0 if worst >= a.min_pass_rate and total else 1


if __name__ == "__main__":
    sys.exit(main())
