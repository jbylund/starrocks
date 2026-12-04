"""Client smoke harness plumbing.

Target selection (env, set by run_smoke.sh):
  FEPG_SMOKE_KIND   postgres | fepg        which server is under test (default fepg)
  FEPG_SMOKE_HOST / FEPG_SMOKE_PORT / FEPG_SMOKE_USER / FEPG_SMOKE_PASSWORD / FEPG_SMOKE_DBNAME

Every check carries a milestone marker (m1, m2, m3). With --built Mx, checks that need a later milestone
are expected failures (xfail, non-strict, so an early pass shows as XPASS). Without it all checks must pass.
"""
import json
import os
import pathlib
import sys

import pytest

HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

from fepg import config as fcfg, seed  # noqa: E402

MILESTONES = ["M0", "M1", "M2", "M3"]


def pytest_addoption(parser):
    parser.addoption("--built", default="M3", choices=MILESTONES,
                     help="highest milestone implemented by the server; later checks are expected failures")
    parser.addoption("--json-out", default=None, help="write per-client, per-check results as JSON")


def pytest_configure(config):
    for m in ("m1", "m2", "m3"):
        config.addinivalue_line("markers", f"{m}: check needs milestone {m.upper()}")
    config._fepg_results = {}


def _milestone(item):
    for m in ("m3", "m2", "m1"):
        if item.get_closest_marker(m):
            return m.upper()
    return "M1"


def pytest_collection_modifyitems(config, items):
    built = MILESTONES.index(config.getoption("--built"))
    for item in items:
        need = _milestone(item)
        if MILESTONES.index(need) > built:
            item.add_marker(pytest.mark.xfail(reason=f"needs {need}, built {config.getoption('--built')}", strict=False))


@pytest.hookimpl(hookwrapper=True)
def pytest_runtest_makereport(item, call):
    outcome = yield
    rep = outcome.get_result()
    if rep.when == "call" or (rep.when == "setup" and rep.outcome != "passed"):
        client = pathlib.Path(item.fspath).stem.removeprefix("test_")
        status = rep.outcome
        if hasattr(rep, "wasxfail"):
            status = "xfail" if rep.outcome == "skipped" else "xpass"
        item.config._fepg_results.setdefault(client, {})[item.name] = {
            "status": status, "needs": _milestone(item), "detail": str(rep.longrepr)[-400:] if rep.failed else ""}


def pytest_sessionfinish(session):
    res = session.config._fepg_results
    if not res:
        return
    lines = ["", "fe-pg client smoke summary (built=%s)" % session.config.getoption("--built")]
    for client, checks in sorted(res.items()):
        bad = [c for c in checks.values() if c["status"] == "failed"]
        lines.append(f"  {client:12s} {'FAIL' if bad else 'ok  '}  "
                     + ", ".join(f"{c}={v['status']}({v['needs']})" for c, v in checks.items()))
    print("\n".join(lines))
    out = session.config.getoption("--json-out")
    if out:
        pathlib.Path(out).write_text(json.dumps(res, indent=2))


@pytest.fixture(scope="session")
def target():
    kind = os.environ.get("FEPG_SMOKE_KIND", "fepg")
    default = fcfg.reference_pg() if kind == "postgres" else fcfg.fepg()
    return {
        "kind": kind,
        "host": os.environ.get("FEPG_SMOKE_HOST", default.host),
        "port": int(os.environ.get("FEPG_SMOKE_PORT", default.port)),
        "user": os.environ.get("FEPG_SMOKE_USER", default.user),
        "password": os.environ.get("FEPG_SMOKE_PASSWORD", default.password),
        "dbname": os.environ.get("FEPG_SMOKE_DBNAME", default.dbname),
        "expect_db": os.environ.get("FEPG_EXPECT_DB", "postgres" if kind == "postgres" else "default_catalog"),
    }


@pytest.fixture(scope="session", autouse=True)
def smoke_data(target):
    """Create fepg_smoke.t. Postgres is loaded through its own port; StarRocks through the leader's MySQL port."""
    if os.environ.get("FEPG_SMOKE_SKIP_LOAD") == "1":
        return
    stmts = seed.statements("postgres" if target["kind"] == "postgres" else "starrocks",
                            seed.SMOKE_DB, seed.SMOKE_SCHEMA, {"t": seed.SMOKE_ROWS})
    if target["kind"] == "postgres":
        conn = fcfg.connect_pg(fcfg.Endpoint(target["host"], target["port"], target["user"], target["password"], target["dbname"]))
        cur = conn.cursor()
        for s in stmts:
            cur.execute(s)
        conn.close()
    else:
        conn = fcfg.connect_mysql(fcfg.mysql_loader())
        with conn.cursor() as cur:
            for s in stmts:
                cur.execute(s)
        conn.close()
