"""pgJDBC: connect, query, prepared statements, DatabaseMetaData, Statement.cancel().

Java runs in a container (the host has no JDK). The driver jar is fetched from Maven Central once and cached.
Env: FEPG_JAVA_IMAGE (default starrocks/fe-ubuntu:4.1.7, JDK 17), FEPG_PGJDBC_VERSION (default 42.7.15),
FEPG_CACHE (default ~/.cache/fepg).
"""
import os
import pathlib
import subprocess
import urllib.request

import pytest

HERE = pathlib.Path(__file__).resolve().parent
VERSION = os.environ.get("FEPG_PGJDBC_VERSION", "42.7.15")
IMAGE = os.environ.get("FEPG_JAVA_IMAGE", "starrocks/fe-ubuntu:4.1.7")


def _container_host(host):
    return "host.docker.internal" if host in ("127.0.0.1", "localhost") else host


@pytest.fixture(scope="module")
def results(target):
    cache = pathlib.Path(os.environ.get("FEPG_CACHE", pathlib.Path.home() / ".cache" / "fepg"))
    cache.mkdir(parents=True, exist_ok=True)
    jar = cache / f"postgresql-{VERSION}.jar"
    if not jar.exists():
        urllib.request.urlretrieve(
            f"https://repo1.maven.org/maven2/org/postgresql/postgresql/{VERSION}/postgresql-{VERSION}.jar", jar)
    cmd = ["docker", "run", "--rm", "--add-host", "host.docker.internal:host-gateway", "--entrypoint", "java",
           "-v", f"{HERE}:/smoke:ro", "-v", f"{cache}:/jars:ro", "-w", "/tmp", IMAGE,
           "-cp", f"/jars/{jar.name}", "/smoke/Smoke.java",
           _container_host(target["host"]), str(target["port"]), target["user"], target["password"], target["dbname"]]
    p = subprocess.run(cmd, capture_output=True, text=True, timeout=240)
    out = {}
    for line in p.stdout.splitlines():
        if line.startswith("CHECK "):
            _, name, status, *msg = line.split(" ", 3)
            out[name] = (status, msg[0] if msg else "")
    if not out:
        pytest.fail(f"java produced no CHECK lines. rc={p.returncode} stderr={p.stderr[-800:]}")
    return out


def _assert(results, name):
    status, msg = results.get(name, ("MISSING", "check did not run (an earlier step failed)"))
    assert status == "PASS", msg


@pytest.mark.m1
def test_connect(results):
    _assert(results, "connect")


@pytest.mark.m1
def test_query(results):
    _assert(results, "query")


@pytest.mark.m2
def test_prepared_statement(results):
    _assert(results, "prepared_statement")


@pytest.mark.m2
def test_prepared_statement_reuse(results):
    _assert(results, "prepared_statement_reuse")


@pytest.mark.m3
def test_metadata_get_tables(results):
    _assert(results, "metadata_get_tables")


@pytest.mark.m3
def test_metadata_get_columns(results):
    _assert(results, "metadata_get_columns")


@pytest.mark.m2
def test_cancel(results):
    _assert(results, "cancel")
