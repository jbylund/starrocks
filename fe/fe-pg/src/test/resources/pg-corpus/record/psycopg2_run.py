"""Record psycopg2: connect, simple and parameterized queries, type adaptation, server-side cursors."""
import datetime, decimal, os
import psycopg2
import psycopg2.extras
from psycopg2.extras import Json

DSN = "host=localhost port=%s dbname=sr user=postgres password=fepg" % os.environ.get("PG_PORT", "56401")

def mark(cur, s):
    cur.execute("SELECT 'fepg-mark:psycopg2 %s'" % s)

conn = psycopg2.connect(DSN)
conn.autocommit = True
cur = conn.cursor()
mark(cur, "connect and simple query")
cur.execute("SELECT 1"); cur.fetchall()
cur.execute("SHOW server_version"); cur.fetchall()
cur.execute("SELECT version()"); cur.fetchall()
mark(cur, "parameterized query (client-side binding, simple protocol)")
cur.execute("SELECT id, name FROM public.users WHERE id = %s", (1,)); cur.fetchall()
cur.execute("SELECT * FROM public.users WHERE name = %(n)s AND age > %(a)s", {"n": "alice", "a": 20}); cur.fetchall()
mark(cur, "type adaptation of each column type")
for sql in ("SELECT * FROM public.users", "SELECT * FROM sales.orders", "SELECT * FROM public.events"):
    cur.execute(sql); cur.fetchall()
mark(cur, "python values as parameters")
cur.execute("SELECT %s::int, %s::bigint, %s::numeric, %s::text, %s::date, %s::timestamp, %s::boolean, %s::json",
            (1, 2**40, decimal.Decimal("3.14"), "x", datetime.date(2026, 1, 2),
             datetime.datetime(2026, 1, 2, 3, 4, 5), True, Json({"a": 1})))
cur.fetchall()
cur.execute("SELECT %s, %s, %s", (None, [1, 2, 3], datetime.timedelta(days=1))); cur.fetchall()
mark(cur, "executemany and execute_values")
cur.execute("CREATE TEMP TABLE t_many (i int, s text)")
cur.executemany("INSERT INTO t_many VALUES (%s, %s)", [(1, "a"), (2, "b")])
psycopg2.extras.execute_values(cur, "INSERT INTO t_many VALUES %s", [(3, "c"), (4, "d")])
mark(cur, "description")
cur.execute("SELECT * FROM sales.orders LIMIT 0")
[(d.name, d.type_code) for d in cur.description]
mark(cur, "dict cursor")
dcur = conn.cursor(cursor_factory=psycopg2.extras.RealDictCursor)
dcur.execute("SELECT * FROM public.users"); dcur.fetchall()
conn.close()

conn = psycopg2.connect(DSN)
cur = conn.cursor()
mark(cur, "server-side (named) cursor")
ncur = conn.cursor(name="fepg_cur")
ncur.itersize = 1
ncur.execute("SELECT generate_series(1, 5)")
for row in ncur:
    pass
ncur.close()
mark(cur, "server-side cursor with fetchmany")
ncur = conn.cursor(name="fepg_cur2")
ncur.execute("SELECT * FROM sales.orders ORDER BY order_id")
ncur.fetchmany(1); ncur.fetchall(); ncur.close()
mark(cur, "transaction rollback")
cur.execute("SELECT 1"); conn.rollback()
conn.close()
print("psycopg2 done", psycopg2.__version__)
