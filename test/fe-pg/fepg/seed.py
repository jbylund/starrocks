"""Deterministic seed data, loadable into StarRocks (through the MySQL port) and into Postgres.

Tables live in database/schema `fepg_seed` so every query can use qualified names and needs no session state:
  customers(id, name, city, segment, credit, active, joined, note)
  orders(id, customer_id, amount, qty, ratio, status, ts, flag)
  items(order_id, line_no, sku, price, qty)
  nums(id, v, s)                       NULL-heavy, for NULL ordering and window functions
  docs(id, body_text, body)            JSON documents as text and as JSON, for the JSON functions
and `fepg_smoke.t(id, name, v)` for the client smoke tests.
"""
import datetime as dt
import random

SEED_DB = "fepg_seed"
SMOKE_DB = "fepg_smoke"

CITIES = ["Boston", "Austin", "Berlin", "Tokyo", "Lima", None]
SEGMENTS = ["retail", "wholesale", "online"]
STATUSES = ["new", "paid", "shipped", "returned"]


DOC_BODIES = [
    '{"name":"alpha","n":1,"price":"12.50","ok":true,"when":"2024-01-02","ts":"2024-01-02 03:04:05",'
    '"tags":["a","b"],"nested":{"l1":{"l2":{"l3":"deep"}}},"items":[{"id":1,"name":"x"},{"id":2,"name":"y"}]}',
    '{"name":"beta","n":2,"price":"7","ok":false,"tags":[],"items":[],"obj":{}}',
    '{"name":null,"n":null,"items":null}',
    None,
    '{"a b":1,"it\'s":2,"d.e":4,"\u00e9":5,"UPPER":6,"Mixed":7}',
    '[1,2,3,"x",null,{"k":"v"}]',
    '{"Dim A":"1","dim_b":"2.5","Nested":[{"Key":"A","Val":"10"},{"Key":"B","Val":"20.5"}]}',
    '5',
]


def _docs():
    return [(i + 1, b, b) for i, b in enumerate(DOC_BODIES)]


def _rows():
    rnd = random.Random(20261203)
    customers = []
    for i in range(1, 41):
        customers.append((
            i, f"cust_{i:02d}", CITIES[i % len(CITIES)], SEGMENTS[i % 3],
            round(rnd.uniform(0, 5000), 2), i % 4 != 0, dt.date(2020, 1, 1) + dt.timedelta(days=i * 37),
            None if i % 5 == 0 else f"note {i} café",
        ))
    orders = []
    for i in range(1, 301):
        orders.append((
            i, rnd.randint(1, 45),  # customer 41..45 do not exist: dangling ids for outer joins
            round(rnd.uniform(1, 999), 2), rnd.randint(1, 20),
            round(rnd.uniform(0, 1), 4), STATUSES[rnd.randint(0, 3)],
            dt.datetime(2024, 1, 1) + dt.timedelta(minutes=rnd.randint(0, 60 * 24 * 90)),
            None if i % 7 == 0 else (i % 2 == 0),
        ))
    items = []
    for o in range(1, 301):
        for ln in range(1, rnd.randint(1, 4) + 1):
            items.append((o, ln, f"sku-{rnd.randint(1, 30):03d}", round(rnd.uniform(0.5, 120), 2), rnd.randint(1, 5)))
    nums = [(i, None if i % 4 == 0 else (i * 7) % 11, None if i % 6 == 0 else chr(ord("a") + i % 5) * (1 + i % 3))
            for i in range(1, 25)]
    return {"customers": customers, "orders": orders, "items": items, "nums": nums, "docs": _docs()}


ROWS = _rows()
SMOKE_ROWS = [(1, "alpha", 1.50), (2, "beta", 2.25), (3, None, None)]

# column definitions: (name, starrocks type, postgres type)
SCHEMA = {
    "customers": [("id", "INT", "integer"), ("name", "VARCHAR(32)", "varchar(32)"), ("city", "VARCHAR(32)", "varchar(32)"),
                  ("segment", "VARCHAR(16)", "varchar(16)"), ("credit", "DECIMAL(10,2)", "numeric(10,2)"),
                  ("active", "BOOLEAN", "boolean"), ("joined", "DATE", "date"), ("note", "VARCHAR(64)", "varchar(64)")],
    "orders": [("id", "INT", "integer"), ("customer_id", "INT", "integer"), ("amount", "DECIMAL(12,2)", "numeric(12,2)"),
               ("qty", "INT", "integer"), ("ratio", "DOUBLE", "double precision"), ("status", "VARCHAR(16)", "varchar(16)"),
               ("ts", "DATETIME", "timestamp"), ("flag", "BOOLEAN", "boolean")],
    "items": [("order_id", "INT", "integer"), ("line_no", "INT", "integer"), ("sku", "VARCHAR(16)", "varchar(16)"),
              ("price", "DECIMAL(10,2)", "numeric(10,2)"), ("qty", "INT", "integer")],
    "nums": [("id", "INT", "integer"), ("v", "INT", "integer"), ("s", "VARCHAR(8)", "varchar(8)")],
    "docs": [("id", "INT", "integer"), ("body_text", "VARCHAR(2048)", "text"), ("body", "JSON", "jsonb")],
}
SMOKE_SCHEMA = {"t": [("id", "INT", "integer"), ("name", "VARCHAR(32)", "varchar(32)"), ("v", "DECIMAL(10,2)", "numeric(10,2)")]}


def literal(v):
    if v is None:
        return "NULL"
    if isinstance(v, bool):
        return "true" if v else "false"
    if isinstance(v, (int, float)):
        return repr(v)
    if isinstance(v, dt.datetime):
        return "'" + v.strftime("%Y-%m-%d %H:%M:%S") + "'"
    if isinstance(v, dt.date):
        return "'" + v.isoformat() + "'"
    return "'" + str(v).replace("'", "''") + "'"


def _insert_statements(db, table, rows, chunk=100):
    for i in range(0, len(rows), chunk):
        values = ",".join("(" + ",".join(literal(v) for v in r) + ")" for r in rows[i:i + chunk])
        yield f"INSERT INTO {db}.{table} VALUES {values}"


def statements(target, db, schema, rows):
    """DDL and inserts for one target: 'starrocks' or 'postgres'."""
    out = []
    if target == "starrocks":
        out += [f"DROP DATABASE IF EXISTS {db} FORCE", f"CREATE DATABASE {db}"]
    else:
        out += [f"DROP SCHEMA IF EXISTS {db} CASCADE", f"CREATE SCHEMA {db}"]
    for table, cols in schema.items():
        idx = 1 if target == "starrocks" else 2
        coldefs = ", ".join(f"{c[0]} {c[idx]}" for c in cols)
        if target == "starrocks":
            out.append(f"CREATE TABLE {db}.{table} ({coldefs}) DUPLICATE KEY({cols[0][0]}) "
                       f"DISTRIBUTED BY HASH({cols[0][0]}) BUCKETS 1 PROPERTIES('replication_num'='1')")
        else:
            out.append(f"CREATE TABLE {db}.{table} ({coldefs})")
        out += list(_insert_statements(db, table, rows[table]))
    return out


def all_statements(target):
    return (statements(target, SEED_DB, SCHEMA, ROWS) + statements(target, SMOKE_DB, SMOKE_SCHEMA, {"t": SMOKE_ROWS}))


def load_starrocks(conn):
    with conn.cursor() as cur:
        for s in all_statements("starrocks"):
            cur.execute(s)


def load_postgres(conn):
    with conn.cursor() as cur:
        for s in all_statements("postgres"):
            cur.execute(s)


if __name__ == "__main__":
    import argparse
    from . import config
    ap = argparse.ArgumentParser(description="Load the fe-pg seed data")
    ap.add_argument("target", choices=["starrocks", "postgres", "both"], default="both", nargs="?")
    config.apply_instance_arg()
    a = ap.parse_args()
    if a.target in ("starrocks", "both"):
        load_starrocks(config.connect_mysql(config.mysql_loader()))
        print("loaded StarRocks via the MySQL port")
    if a.target in ("postgres", "both"):
        load_postgres(config.connect_pg(config.reference_pg()))
        print("loaded Postgres")
