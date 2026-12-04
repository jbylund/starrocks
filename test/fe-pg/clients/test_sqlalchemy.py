"""SQLAlchemy (postgresql+psycopg): connect, query, parameterized query, inspect() reflection, cancel."""
import threading
import time

import pytest
import sqlalchemy as sa


@pytest.fixture(scope="module")
def engine(target):
    url = sa.engine.URL.create("postgresql+psycopg", username=target["user"], password=target["password"] or None,
                               host=target["host"], port=target["port"], database=target["dbname"],
                               query={"sslmode": "disable"})
    e = sa.create_engine(url, connect_args={"connect_timeout": 15}, isolation_level="AUTOCOMMIT")
    yield e
    e.dispose()


@pytest.mark.m2
def test_connect(engine):
    with engine.connect() as c:
        assert c.exec_driver_sql("SELECT 1").scalar() == 1


@pytest.mark.m2
def test_query(engine):
    with engine.connect() as c:
        rows = c.execute(sa.text("SELECT id, name FROM fepg_smoke.t ORDER BY id")).all()
    assert rows[0] == (1, "alpha") and len(rows) == 3


@pytest.mark.m2
def test_parameterized(engine):
    with engine.connect() as c:
        row = c.execute(sa.text("SELECT id, name FROM fepg_smoke.t WHERE id = :i"), {"i": 2}).one()
    assert row == (2, "beta")


@pytest.mark.m3
def test_inspect_reflection(engine):
    insp = sa.inspect(engine)
    assert "fepg_smoke" in insp.get_schema_names()
    assert "t" in insp.get_table_names(schema="fepg_smoke")
    cols = {c["name"] for c in insp.get_columns("t", schema="fepg_smoke")}
    assert {"id", "name", "v"} <= cols


@pytest.mark.m3
def test_reflect_table(engine):
    meta = sa.MetaData()
    t = sa.Table("t", meta, schema="fepg_smoke", autoload_with=engine)
    with engine.connect() as c:
        assert c.execute(sa.select(sa.func.count()).select_from(t)).scalar() == 3


@pytest.mark.m2
def test_cancel(engine):
    with engine.connect() as c:
        raw = c.connection.driver_connection
        timer = threading.Timer(2, raw.cancel)
        timer.start()
        start = time.time()
        with pytest.raises(sa.exc.DBAPIError):
            c.exec_driver_sql("SELECT pg_sleep(30)")
        assert time.time() - start < 15
