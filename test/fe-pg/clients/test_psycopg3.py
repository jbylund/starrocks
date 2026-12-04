"""psycopg 3: connect, query, parameterized query (server-side binding), cancel."""
import threading
import time

import psycopg
import pytest


def dsn(t):
    return f"host={t['host']} port={t['port']} user={t['user']} password={t['password']} dbname={t['dbname']} sslmode=disable connect_timeout=15"


@pytest.fixture()
def conn(target):
    c = psycopg.connect(dsn(target), autocommit=True)
    yield c
    c.close()


@pytest.mark.m1
def test_connect(target):
    with psycopg.connect(dsn(target), autocommit=True) as c:
        assert c.info.server_version > 0


@pytest.mark.m2
def test_query(conn):
    assert conn.execute("SELECT 1").fetchone() == (1,)
    assert conn.execute("SELECT id, name FROM fepg_smoke.t ORDER BY id").fetchall()[0] == (1, "alpha")


@pytest.mark.m2
def test_parameterized(conn):
    row = conn.execute("SELECT id, name FROM fepg_smoke.t WHERE id = %s AND name = %s", (1, "alpha")).fetchone()
    assert row == (1, "alpha")


@pytest.mark.m2
def test_parameterized_binary(conn):
    cur = conn.cursor(binary=True)
    assert cur.execute("SELECT id FROM fepg_smoke.t WHERE id = %s", (2,)).fetchone() == (2,)


@pytest.mark.m2
def test_cancel(conn):
    timer = threading.Timer(2, conn.cancel)
    timer.start()
    start = time.time()
    with pytest.raises(psycopg.errors.QueryCanceled):
        conn.execute("SELECT pg_sleep(30)")
    assert time.time() - start < 15


@pytest.mark.m2
def test_json_array_elements_parse(conn):
    """array_agg of JSON values arrives as PG array text with unquoted JSON elements (wire regression)."""
    row = conn.execute(
        "SELECT array_agg(json_object('t', n)) FROM (SELECT 'open' AS n UNION ALL SELECT 'it''s') s").fetchone()
    assert sorted(x["t"] for x in row[0]) == ["it's", "open"]
    assert conn.execute("SELECT json_object('k', 1)").fetchone()[0] == {"k": 1}
