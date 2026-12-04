#!/usr/bin/env python3
"""Adapter-overhead benchmark: the same FE, MySQL port against PG port. Informational, not a gate.

Scenarios (see handbook/plans/active/2026-12-03-fe-pg/ws5-testing-upstream-ci.md#benchmark):
  large_scan         SELECT of --rows rows; metric rows/s at the client
  point_queries      --points single-row lookups by key; metric p50 and p99 latency (ms)
  extended_prepared  one statement prepared once and executed --executions times with different parameters;
                     metric statements/s. The PG side uses a server-side prepared statement. pymysql has no
                     server-side prepare, so the MySQL side binds parameters client-side (stated in the output).
  catalog_burst      a browser-style burst of catalog queries, --burst rounds; metric wall time.
                     MySQL side: information_schema queries; PG side: pg_catalog/information_schema queries.
                     The PG side needs M3 and reports "unsupported" until then.

  run_bench.py [--load] [--rows N] [--points N] [--executions N] [--burst N] [--scenario NAME ...] [--out FILE]

The result JSON holds one entry per scenario and per port plus the run parameters. Table fepg_bench.big is loaded
through the leader's MySQL port with --load.
"""
import argparse
import datetime
import json
import pathlib
import statistics
import sys
import time

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

import psycopg  # noqa: E402
import pymysql  # noqa: E402

from fepg import config  # noqa: E402

DB = "fepg_bench"

MYSQL_CATALOG = [
    "SELECT schema_name FROM information_schema.schemata",
    "SELECT table_schema, table_name, table_type FROM information_schema.tables WHERE table_schema = 'fepg_bench'",
    "SELECT column_name, data_type, is_nullable, ordinal_position FROM information_schema.columns WHERE table_schema = 'fepg_bench' AND table_name = 'big' ORDER BY ordinal_position",
]
PG_CATALOG = [
    "SELECT nspname FROM pg_catalog.pg_namespace ORDER BY nspname",
    "SELECT n.nspname, c.relname, c.relkind FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = 'fepg_bench'",
    "SELECT a.attname, a.atttypid, a.attnotnull, a.attnum FROM pg_catalog.pg_attribute a JOIN pg_catalog.pg_class c ON c.oid = a.attrelid JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = 'fepg_bench' AND c.relname = 'big' AND a.attnum > 0 ORDER BY a.attnum",
]


def load(rows):
    conn = config.connect_mysql(config.mysql_loader())
    with conn.cursor() as cur:
        cur.execute(f"DROP DATABASE IF EXISTS {DB} FORCE")
        cur.execute(f"CREATE DATABASE {DB}")
        cur.execute(f"CREATE TABLE {DB}.big (id BIGINT, k INT, v DOUBLE, s VARCHAR(32), ts DATETIME) "
                    "DUPLICATE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 4 PROPERTIES('replication_num'='1')")
        cur.execute(f"INSERT INTO {DB}.big SELECT generate_series, generate_series % 1000, generate_series / 7.0, "
                    f"concat('row-', cast(generate_series AS VARCHAR)), '2024-01-01 00:00:00' "
                    f"FROM TABLE(generate_series(1, {rows}))")
    conn.close()


class Port:
    def __init__(self, name, ep, kind):
        self.name, self.kind = name, kind
        self.conn = config.connect_mysql(ep) if kind == "mysql" else config.connect_pg(ep)

    def cursor(self):
        return self.conn.cursor()


def timed(fn):
    t = time.perf_counter()
    r = fn()
    return time.perf_counter() - t, r


def scan(p, rows):
    cur = p.cursor()
    dt, n = timed(lambda: (cur.execute(f"SELECT id, k, v, s, ts FROM {DB}.big"), len(cur.fetchall()))[1])
    return {"rows": n, "seconds": dt, "rows_per_s": n / dt}


def points(p, n, rows):
    cur = p.cursor()
    lat = []
    for i in range(n):
        key = (i * 7919) % rows + 1
        dt, _ = timed(lambda: (cur.execute(f"SELECT id, s FROM {DB}.big WHERE id = {key}"), cur.fetchall()))
        lat.append(dt * 1000)
    lat.sort()
    return {"queries": n, "p50_ms": statistics.median(lat), "p99_ms": lat[min(n - 1, int(n * 0.99))], "mean_ms": statistics.fmean(lat)}


def prepared(p, n, rows):
    cur = p.cursor()
    if p.kind == "pg":
        sql = f"SELECT id, s FROM {DB}.big WHERE id = %s"
        t0 = time.perf_counter()
        for i in range(n):
            cur.execute(sql, ((i * 7919) % rows + 1,), prepare=True)
            cur.fetchall()
        mode = "server-side prepared (extended protocol)"
    else:
        sql = f"SELECT id, s FROM {DB}.big WHERE id = %s"
        t0 = time.perf_counter()
        for i in range(n):
            cur.execute(sql, ((i * 7919) % rows + 1,))
            cur.fetchall()
        mode = "client-side parameter binding (COM_QUERY)"
    dt = time.perf_counter() - t0
    return {"executions": n, "seconds": dt, "statements_per_s": n / dt, "mode": mode}


def burst(p, rounds):
    stmts = MYSQL_CATALOG if p.kind == "mysql" else PG_CATALOG
    cur = p.cursor()
    t0 = time.perf_counter()
    for _ in range(rounds):
        for s in stmts:
            cur.execute(s)
            cur.fetchall()
    dt = time.perf_counter() - t0
    return {"rounds": rounds, "statements": rounds * len(stmts), "seconds": dt}


def main():
    config.apply_instance_arg()
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--load", action="store_true")
    ap.add_argument("--rows", type=int, default=1_000_000)
    ap.add_argument("--points", type=int, default=500)
    ap.add_argument("--executions", type=int, default=500)
    ap.add_argument("--burst", type=int, default=20)
    ap.add_argument("--scenario", action="append", choices=["large_scan", "point_queries", "extended_prepared", "catalog_burst"])
    ap.add_argument("--out")
    a = ap.parse_args()
    if a.load:
        load(a.rows)
    scenarios = a.scenario or ["large_scan", "point_queries", "extended_prepared", "catalog_burst"]
    ports = [Port("mysql", config.mysql_query(), "mysql"), Port("pg", config.fepg(), "pg")]
    out = {"started": datetime.datetime.now(datetime.timezone.utc).isoformat(),
           "params": {"rows": a.rows, "points": a.points, "executions": a.executions, "burst": a.burst}, "results": {}}
    fns = {"large_scan": lambda p: scan(p, a.rows), "point_queries": lambda p: points(p, a.points, a.rows),
           "extended_prepared": lambda p: prepared(p, a.executions, a.rows), "catalog_burst": lambda p: burst(p, a.burst)}
    for sc in scenarios:
        out["results"][sc] = {}
        for p in ports:
            try:
                out["results"][sc][p.name] = fns[sc](p)
            except (psycopg.Error, pymysql.MySQLError) as e:
                out["results"][sc][p.name] = {"error": f"unsupported or failed: {str(e)[:200]}"}
                if p.kind == "pg" and p.conn.info.transaction_status != psycopg.pq.TransactionStatus.IDLE:
                    p.conn.rollback()
        print(sc, json.dumps(out["results"][sc]))
    path = pathlib.Path(a.out) if a.out else pathlib.Path(__file__).with_name("results") / f"bench-{datetime.datetime.now():%Y%m%d-%H%M%S}.json"
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(out, indent=2))
    print("wrote", path)


if __name__ == "__main__":
    main()
