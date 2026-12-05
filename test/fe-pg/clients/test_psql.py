"""psql: connect, SELECT 1, select from a table, meta-commands, cancel."""
import os
import shutil
import signal
import subprocess
import time

import pytest

pytestmark = pytest.mark.skipif(shutil.which("psql") is None, reason="psql not installed")


def run_psql(target, *args, timeout=60):
    env = dict(os.environ, PGPASSWORD=target["password"], PGCONNECT_TIMEOUT="15", PGSSLMODE="disable")
    cmd = ["psql", "-X", "-h", target["host"], "-p", str(target["port"]), "-U", target["user"], "-d", target["dbname"], *args]
    return subprocess.run(cmd, env=env, capture_output=True, text=True, timeout=timeout)


def ok(p):
    assert p.returncode == 0, f"rc={p.returncode} stderr={p.stderr.strip()} stdout={p.stdout.strip()}"
    return p.stdout


@pytest.mark.m1
def test_connect(target):
    ok(run_psql(target, "-c", "\\conninfo"))


@pytest.mark.m1
def test_select_1(target):
    assert ok(run_psql(target, "-At", "-c", "SELECT 1")).strip() == "1"


@pytest.mark.m1
def test_select_from_table(target):
    out = ok(run_psql(target, "-At", "-c", "SELECT id, name FROM fepg_smoke.t WHERE id = 1"))
    assert out.strip() == "1|alpha"


@pytest.mark.m3
def test_dt(target):
    assert "t" in ok(run_psql(target, "-At", "-c", "\\dt fepg_smoke.*"))


@pytest.mark.m3
def test_d_table(target):
    out = ok(run_psql(target, "-c", "\\d fepg_smoke.t"))
    assert "name" in out and "id" in out


@pytest.mark.m3
def test_dn(target):
    assert "fepg_smoke" in ok(run_psql(target, "-At", "-c", "\\dn"))


@pytest.mark.m3
def test_l(target):
    assert target["expect_db"] in ok(run_psql(target, "-At", "-c", "\\l"))


@pytest.mark.m2
def test_cancel(target):
    env = dict(os.environ, PGPASSWORD=target["password"], PGSSLMODE="disable")
    p = subprocess.Popen(["psql", "-X", "-h", target["host"], "-p", str(target["port"]), "-U", target["user"],
                          "-d", target["dbname"], "-c", "SELECT pg_sleep(30)"],
                         env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    time.sleep(2)
    start = time.time()
    p.send_signal(signal.SIGINT)
    try:
        _, err = p.communicate(timeout=15)
    except subprocess.TimeoutExpired:
        p.kill()
        pytest.fail("query was not cancelled within 15s of SIGINT")
    assert time.time() - start < 15
    assert "cancel" in err.lower(), err
