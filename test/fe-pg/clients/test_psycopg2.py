"""psycopg2: connect, query, parameterized query (client-side interpolation over the simple protocol), cancel."""
import threading
import time

import psycopg2
import pytest
from psycopg2 import errors


@pytest.fixture()
def conn(target):
    c = psycopg2.connect(host=target["host"], port=target["port"], user=target["user"], password=target["password"],
                         dbname=target["dbname"], sslmode="disable", connect_timeout=15)
    c.autocommit = True
    yield c
    c.close()


@pytest.mark.m1
def test_connect(conn):
    assert conn.server_version > 0


@pytest.mark.m1
def test_query(conn):
    cur = conn.cursor()
    cur.execute("SELECT 1")
    assert cur.fetchone() == (1,)
    cur.execute("SELECT id, name FROM fepg_smoke.t ORDER BY id")
    assert cur.fetchall()[0] == (1, "alpha")


@pytest.mark.m1
def test_parameterized(conn):
    cur = conn.cursor()
    cur.execute("SELECT id, name FROM fepg_smoke.t WHERE id = %s AND name = %s", (1, "alpha"))
    assert cur.fetchone() == (1, "alpha")


@pytest.mark.m2
def test_cancel(conn):
    timer = threading.Timer(2, conn.cancel)
    timer.start()
    start = time.time()
    with pytest.raises(errors.QueryCanceled):
        conn.cursor().execute("SELECT pg_sleep(30)")
    assert time.time() - start < 15
