"""Record psycopg 3: connect, simple and parameterized queries, type adaptation, server-side cursors."""
import datetime, decimal, json, os
import psycopg
from psycopg.types.json import Json

DSN = "host=localhost port=%s dbname=sr user=postgres password=fepg" % os.environ.get("PG_PORT", "56401")

def mark(conn, s):
    conn.execute("SELECT 'fepg-mark:psycopg3 %s'" % s)

with psycopg.connect(DSN, autocommit=True) as conn:
    mark(conn, "connect and simple query")
    conn.execute("SELECT 1").fetchall()
    conn.execute("SHOW server_version").fetchall()
    conn.execute("SELECT version()").fetchall()
    mark(conn, "parameterized query (extended protocol)")
    conn.execute("SELECT id, name FROM public.users WHERE id = %s", (1,)).fetchall()
    conn.execute("SELECT id FROM public.users WHERE name = %s AND age > %s", ("alice", 20)).fetchall()
    conn.execute("SELECT * FROM public.users WHERE id = %(id)s", {"id": 2}).fetchall()
    mark(conn, "type adaptation of each column type, text format")
    for row in conn.execute("SELECT * FROM public.users"):
        pass
    for row in conn.execute("SELECT * FROM sales.orders"):
        pass
    conn.execute("SELECT * FROM public.events").fetchall()
    mark(conn, "type adaptation, binary results")
    conn.execute("SELECT * FROM sales.orders WHERE order_id > %s", (0,), binary=True).fetchall()
    conn.execute("SELECT * FROM public.users WHERE id > %s", (0,), binary=True).fetchall()
    mark(conn, "python values as parameters")
    conn.execute("SELECT %s::int, %s::bigint, %s::numeric, %s::text, %s::date, %s::timestamp, %s::boolean, %s::json",
                 (1, 2**40, decimal.Decimal("3.14"), "x", datetime.date(2026, 1, 2),
                  datetime.datetime(2026, 1, 2, 3, 4, 5), True, Json({"a": 1}))).fetchall()
    conn.execute("SELECT %s, %s, %s, %s, %s", (1, 2.5, "s", None, [1, 2, 3])).fetchall()
    conn.execute("SELECT %s, %s", (datetime.datetime(2026, 1, 2, tzinfo=datetime.timezone.utc), datetime.timedelta(days=1))).fetchall()
    mark(conn, "executemany")
    conn.execute("CREATE TEMP TABLE t_many (i int, s text)")
    with conn.cursor() as cur:
        cur.executemany("INSERT INTO t_many VALUES (%s, %s)", [(1, "a"), (2, "b")])
    mark(conn, "prepared statement threshold")
    for i in range(7):
        conn.execute("SELECT id FROM public.users WHERE id = %s", (i,), prepare=True).fetchall()
    mark(conn, "copy")
    with conn.cursor() as cur:
        with cur.copy("COPY public.users (id, name) TO STDOUT") as cp:
            for _ in cp:
                pass
    mark(conn, "describe statement columns")
    cur = conn.execute("SELECT * FROM sales.orders LIMIT 0")
    [(c.name, c.type_code) for c in cur.description]
    mark(conn, "type registry lookups (TypeInfo.fetch by name)")
    from psycopg.types import TypeInfo
    TypeInfo.fetch(conn, "json")
    TypeInfo.fetch(conn, "sales.orders")

with psycopg.connect(DSN) as conn:
    mark(conn, "server-side cursor")
    with conn.cursor(name="fepg_cur") as cur:
        cur.itersize = 1
        cur.execute("SELECT generate_series(1, 5)")
        for row in cur:
            pass
    mark(conn, "server-side cursor with scroll and fetchmany")
    with conn.cursor(name="fepg_cur2") as cur:
        cur.execute("SELECT * FROM sales.orders ORDER BY order_id")
        cur.fetchmany(1)
        cur.fetchall()
    mark(conn, "transaction rollback")
    conn.execute("SELECT 1")
    conn.rollback()
print("psycopg3 done", psycopg.__version__)
