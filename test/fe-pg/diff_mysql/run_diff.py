#!/usr/bin/env python3
"""MySQL-port differential runner.

Runs each statement of queries.sql (valid in both dialects) on the MySQL port (pymysql) and the PG port
(psycopg 3) of the same FE, and compares the row sets after type normalization (fepg/normalize.py).
Statements flagged expect_error must fail on both sides with the same error class.

  run_diff.py [--protocol simple|extended|binary] [--built M3] [--load] [--json-out FILE] [--filter SUBSTR]

--load      load the seed data through the leader's MySQL port first.
--built Mx  statements that need a later milestone are reported as XFAIL and do not fail the run.
Exit code 0 when no non-expected differences exist.
"""
import argparse
import re
import json
import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

import psycopg  # noqa: E402
import pymysql  # noqa: E402

from fepg import config, normalize, queryfile, seed  # noqa: E402

MILESTONES = ["M0", "M1", "M2", "M3"]


def run_mysql(conn, sql):
    try:
        with conn.cursor() as cur:
            cur.execute(sql)
            return ("ok", [tuple(r) for r in cur.fetchall()], [d[0] for d in (cur.description or [])])
    except pymysql.MySQLError as e:
        code, msg = (e.args + ("", ""))[:2] if len(e.args) >= 2 else ("", str(e))
        return ("error", normalize.error_class(code, msg), f"{code} {msg}")


def run_pg(conn, sql, protocol):
    try:
        if protocol == "binary":
            cur = conn.cursor(binary=True)
            cur.execute(sql)
        elif protocol == "extended":
            cur = conn.cursor()
            cur.execute(sql, prepare=True)
        else:
            cur = conn.cursor()
            cur.execute(sql)
        return ("ok", [tuple(r) for r in cur.fetchall()], [d.name for d in (cur.description or [])])
    except psycopg.Error as e:
        return ("error", normalize.error_class(getattr(e, "sqlstate", None), str(e)), f"{getattr(e, 'sqlstate', '')} {e}")
    except pymysql.MySQLError as e:  # never raised; keeps flake quiet
        raise


IDENT = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*$")
KEYWORDS = {"TRUE", "FALSE", "NULL"}  # literals, not names: MySQL echoes them, PG labels them ?column?


def compare(q, left, right):
    """Return (ok, message)."""
    if q.expect_error:
        if left[0] != "error" or right[0] != "error":
            return False, f"expected an error on both sides; mysql={left[0]} pg={right[0]}"
        if left[1] != right[1]:
            return False, f"error class differs: mysql={left[1]} ({left[2][:100]}) pg={right[1]} ({right[2][:100]})"
        return True, ""
    if left[0] == "error" or right[0] == "error":
        return False, f"mysql={left[0]}:{left[2] if left[0] == 'error' else ''} pg={right[0]}:{right[2] if right[0] == 'error' else ''}"
    ok, msg = normalize.rows_equal(left[1], right[1], q.ordered)
    # Compare labels only where MySQL's label is a plain name (a column or an alias). For an unaliased expression
    # MySQL echoes its text, while PG labels it ?column? or by function name, and fe-pg follows PG.
    named = [(a.lower(), b.lower()) for a, b in zip(left[2], right[2]) if IDENT.match(a) and a.upper() not in KEYWORDS]
    if ok and (len(left[2]) != len(right[2]) or any(a != b for a, b in named)):
        return False, f"column names differ: {left[2]} vs {right[2]}"
    return ok, msg


def main():
    config.apply_instance_arg()
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--queries", default=str(pathlib.Path(__file__).with_name("queries.sql")))
    ap.add_argument("--protocol", choices=["simple", "extended", "binary"], default="simple")
    ap.add_argument("--built", default="M3", choices=MILESTONES)
    ap.add_argument("--load", action="store_true")
    ap.add_argument("--json-out")
    ap.add_argument("--filter", default="")
    a = ap.parse_args()

    if a.load:
        seed.load_starrocks(config.connect_mysql(config.mysql_loader()))
        print("seed data loaded")
    queries = [q for q in queryfile.parse(a.queries) if a.filter in q.name]
    my = config.connect_mysql(config.mysql_query())
    pg = config.connect_pg(config.fepg())
    results, failed = [], 0
    for q in queries:
        left = run_mysql(my, q.sql)
        right = run_pg(pg, q.sql, a.protocol)
        if pg.info.transaction_status != psycopg.pq.TransactionStatus.IDLE:
            pg.rollback()
        ok, msg = compare(q, left, right)
        expected_fail = MILESTONES.index(q.needs) > MILESTONES.index(a.built)
        status = "PASS" if ok else ("XFAIL" if expected_fail else "FAIL")
        failed += status == "FAIL"
        results.append({"name": q.name, "status": status, "needs": q.needs, "detail": msg})
        print(f"{status:5s} {q.name}" + (f"  [{q.needs}] {msg}" if not ok else ""))
    counts = {s: sum(r["status"] == s for r in results) for s in ("PASS", "FAIL", "XFAIL")}
    print(f"\nmysql-vs-pg ({a.protocol}): {counts}")
    if a.json_out:
        pathlib.Path(a.json_out).write_text(json.dumps({"protocol": a.protocol, "counts": counts, "results": results}, indent=2))
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
