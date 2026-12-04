#!/usr/bin/env python3
"""Postgres differential runner.

Loads the same seed data into Postgres 14 and StarRocks, runs each PG-dialect statement of queries_pg.sql on both
and compares row sets after type normalization. These statements exercise the WS3 rewrites (integer division,
NULL ordering, ||, ILIKE, ~, IS DISTINCT FROM, FILTER, casts, OFFSET without LIMIT, LIMIT ALL, extract(epoch),
position, substring FROM FOR, = ANY).

  run_diff.py [--load] [--sr-via pg|mysql-dialect] [--built M3] [--json-out FILE] [--filter SUBSTR]

--sr-via pg             StarRocks side is the PG port of the observer (default).
--sr-via mysql-dialect  StarRocks side is the observer's MySQL port after SET sql_dialect='postgres'
                        (usable as soon as the dialect registry exists, before the PG wire protocol).
--load                  load seed data into Postgres (reference container) and StarRocks (leader MySQL port).
"""
import argparse
import json
import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

import psycopg  # noqa: E402
import pymysql  # noqa: E402

from fepg import config, normalize, queryfile, seed  # noqa: E402

MILESTONES = ["M0", "M1", "M2", "M3"]


def run_pg(conn, sql):
    try:
        cur = conn.cursor()
        cur.execute(sql)
        return ("ok", [tuple(r) for r in cur.fetchall()], [d.name for d in (cur.description or [])])
    except psycopg.Error as e:
        return ("error", normalize.error_class(getattr(e, "sqlstate", None), str(e)), f"{getattr(e, 'sqlstate', '')} {e}")
    finally:
        if conn.info.transaction_status != psycopg.pq.TransactionStatus.IDLE:
            conn.rollback()


def run_mysql_dialect(conn, sql):
    try:
        with conn.cursor() as cur:
            cur.execute(sql)
            return ("ok", [tuple(r) for r in cur.fetchall()], [d[0] for d in (cur.description or [])])
    except pymysql.MySQLError as e:
        code, msg = e.args[:2] if len(e.args) >= 2 else ("", str(e))
        return ("error", normalize.error_class(code, msg), f"{code} {msg}")


def compare(q, ref, sr):
    if q.expect_error:
        if ref[0] != "error" or sr[0] != "error":
            return False, f"expected an error on both sides; postgres={ref[0]} starrocks={sr[0]}"
        if ref[1] != sr[1]:
            return False, f"error class differs: postgres={ref[1]} ({ref[2][:100]}) starrocks={sr[1]} ({sr[2][:100]})"
        return True, ""
    if ref[0] == "error" or sr[0] == "error":
        return False, f"postgres={ref[0]}:{ref[2] if ref[0] == 'error' else ''} starrocks={sr[0]}:{sr[2] if sr[0] == 'error' else ''}"
    ok, msg = normalize.rows_equal(ref[1], sr[1], q.ordered)
    if ok and [c.lower() for c in ref[2]] != [c.lower() for c in sr[2]]:
        return False, f"column names differ: {ref[2]} vs {sr[2]}"
    return ok, msg


def main():
    config.apply_instance_arg()
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--queries", default=str(pathlib.Path(__file__).with_name("queries_pg.sql")))
    ap.add_argument("--sr-via", choices=["pg", "mysql-dialect"], default="pg")
    ap.add_argument("--built", default="M3", choices=MILESTONES)
    ap.add_argument("--load", action="store_true")
    ap.add_argument("--json-out")
    ap.add_argument("--filter", default="")
    a = ap.parse_args()

    ref = config.connect_pg(config.reference_pg())
    if a.load:
        seed.load_postgres(ref)
        seed.load_starrocks(config.connect_mysql(config.mysql_loader()))
        print("seed data loaded into postgres and starrocks")
    if a.sr_via == "pg":
        sr = config.connect_pg(config.fepg())
        run_sr = run_pg
    else:
        sr = config.connect_mysql(config.mysql_query())
        with sr.cursor() as cur:
            cur.execute("SET sql_dialect = 'postgres'")
        run_sr = run_mysql_dialect

    results, failed = [], 0
    for q in [q for q in queryfile.parse(a.queries) if a.filter in q.name]:
        left, right = run_pg(ref, q.sql), run_sr(sr, q.sql)
        ok, msg = compare(q, left, right)
        expected_fail = MILESTONES.index(q.needs) > MILESTONES.index(a.built)
        status = "PASS" if ok else ("XFAIL" if expected_fail else "FAIL")
        failed += status == "FAIL"
        results.append({"name": q.name, "status": status, "needs": q.needs, "detail": msg})
        print(f"{status:5s} {q.name}" + (f"  [{q.needs}] {msg}" if not ok else ""))
    counts = {s: sum(r["status"] == s for r in results) for s in ("PASS", "FAIL", "XFAIL")}
    print(f"\npostgres-vs-starrocks ({a.sr_via}): {counts}")
    if a.json_out:
        pathlib.Path(a.json_out).write_text(json.dumps({"sr_via": a.sr_via, "counts": counts, "results": results}, indent=2))
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
