# fe-pg compatibility test suites (WS5)

Everything here is new and self-contained: no existing test file is edited. The design is in
`handbook/plans/active/2026-12-03-fe-pg/ws5-testing-upstream-ci.md`.

## Layout

| Path | What |
| --- | --- |
| `cluster/` | Compose cluster `fepg-<instance>` (default `ws5`): leader FE, follower FE, PG-serving observer FE, one BE, `postgres:14`. `up.sh`, `down.sh`. |
| `clients/` | Per-client smoke tests: psql, pgJDBC, psycopg 3, psycopg2, SQLAlchemy. `run_smoke.sh`. |
| `diff_mysql/` | MySQL-port differential runner and its query list (`queries.sql`, 59 statements). |
| `diff_pg/` | Postgres differential runner and its query list (`queries_pg.sql`, 54 statements). |
| `corpus_replay/` | Replay of the WS4 corpus `fe/fe-pg/src/test/resources/pg-corpus/*.jsonl`. |
| `sqltester/` | Runs `test/sql` cases through the PG port with `test/lib/pg_lib.py` (`PgLib`). |
| `bench/` | The four benchmark scenarios on both ports. Not a gate. |
| `ci/` | `diff_guard.sh`, `watch_entrypoints.sh`, `route_failure.sh` for the nightly and PR workflows. |
| `fepg/` | Shared Python helpers: endpoints, seed data, result normalization, query-file parser. |
| `tests/` | Self-tests of the comparison rules (no cluster needed). |

Workflows: `.github/workflows/fe-pg-nightly.yml` and `.github/workflows/fe-pg-pr.yml`. Both are guarded with
`if: github.repository == 'jbylund/starrocks'`.

## Setup

```bash
python3 -m venv .venv-fepg && .venv-fepg/bin/pip install -r test/fe-pg/requirements.txt
# Only for the SQL tester (its pinned dependencies break pytest, so it gets its own venv):
python3 -m venv .venv-fepg/sqlt && .venv-fepg/sqlt/bin/pip install -r test/requirements.txt -r test/fe-pg/requirements.txt
```

Host tools: docker (with compose v2) and `psql`. Java never runs on the host: the pgJDBC checks run in a container
(`FEPG_JAVA_IMAGE`, default `starrocks/fe-ubuntu:4.1.7`, JDK 17) and download the driver jar from Maven Central once
into `~/.cache/fepg`.

## The cluster

```bash
# Every FE runs the SAME build output; only the observer is started with the PG main class.
test/fe-pg/cluster/up.sh --output /path/to/output            # observer on the stock main class
test/fe-pg/cluster/up.sh --output /path/to/output --pg       # observer on com.starrocks.pg.StarRocksFE (needs WS1)
test/fe-pg/cluster/up.sh --instance ws3 --output /path/to/output   # a second, independent cluster
test/fe-pg/cluster/down.sh [--instance NAME]                 # removes containers, network, volumes
```

`--output` defaults to `$STARROCKS_OUTPUT`, then `<repo>/output`. It must contain `fe/` (a `./build.sh --fe` result).
The FE containers mount `<output>/fe` read-only and build a private `STARROCKS_HOME` from it (symlinks for `lib/`,
copies of `bin/` and `conf/`). If `bin/start_fe.sh` does not yet honour `STARROCKS_FE_MAIN_CLASS` (WS1 adds it),
the container patches its private copy, never the mounted output. The observer's `conf/pg.conf` sets
`pg_port = 5432` and `pg_require_tls = false` (key names from the WS1 doc).

`up.sh` starts the leader, registers the follower, observer and BE with `ALTER SYSTEM ADD FOLLOWER|OBSERVER|BACKEND`,
starts them, and waits until `SHOW FRONTENDS` has three alive nodes and `SHOW BACKENDS` one.

### Instances

Several independent clusters can run at once, one per agent. `FEPG_INSTANCE` (or `--instance NAME` on `up.sh`,
`down.sh`, `run_smoke.sh` and every runner) selects the compose project `fepg-<instance>`, the container and network
names, a distinct subnet and a host port base. All harnesses read the same variable, so after
`export FEPG_INSTANCE=ws3` every command below targets the ws3 cluster.

| Instance | Port base | Subnet |
| --- | --- | --- |
| ws5 (default) | 56500 | 172.31.56.0/24 |
| ws2 | 56200 | 172.31.52.0/24 |
| ws3 | 56300 | 172.31.53.0/24 |
| ws4 | 56400 | 172.31.54.0/24 |
| coord | 56600 | 172.31.60.0/24 |

Offsets from the base:

| Offset | Service |
| --- | --- |
| +1 | Postgres 14 (user `postgres`, password `fepg`) |
| +10 / +11 | leader FE MySQL / HTTP |
| +12 / +13 | follower FE MySQL / HTTP |
| +14 / +15 | observer FE MySQL / HTTP |
| +20 | BE HTTP |
| +32 | observer PG port (container 5432) |

Example for ws5: Postgres 56501, leader 56510, observer MySQL 56514, observer PG 56532.

Containers are named `fepg-<instance>-*` on network `fepg-<instance>-net` (override the subnet with `FEPG_SUBNET`).
Images: FE `FEPG_FE_IMAGE` (default `starrocks/fe-ubuntu:4.1.7`, used only as a JDK 17 runtime for the mounted build),
BE `FEPG_BE_IMAGE` (default `starrocks/be-ubuntu:4.1.8`; see "BE image" below).

### BE image

No BE is built locally (macOS host), so the BE comes from Docker Hub. Checked on 2026-12-03: the newest tags of
`starrocks/be-ubuntu` and `starrocks/cn-ubuntu` are `4.1.8` / `latest` / `4.1-latest` (2026-11-18). There is no `4.2.x`
tag and the only `main-*` tag is from 2024. The default is therefore `be-ubuntu:4.1.8`. A BE (not CN) is needed because
tables with local storage live on a BE; a CN only does compute. Backend and frontend of different minor versions
work as long as the Thrift/protobuf interface of the exercised paths has not diverged. If a build of `main` breaks
against it (heartbeat or fragment errors), the first thing to try is `--be-image` with the nearest older tag, and
the real fix is a locally built BE.

## Milestone gates

Each gate of the [overview roadmap](../../handbook/plans/active/2026-12-03-fe-pg/README.md#milestones) is checked by
a named suite. `--built Mx` marks checks that need a later milestone as expected failures (`XFAIL`), so a suite can run
in CI before its stage exists. All commands run from the repo root after `up.sh`; set `PY=.venv-fepg/bin/python`.
Load the seed data once with `PYTHONPATH=test/fe-pg $PY -m fepg.seed both` (the Postgres half is only needed by the
Postgres differential).

| Gate | Suite | Command |
| --- | --- | --- |
| M0: observer replays the journal and serves MySQL unchanged; upstream merge builds clean | `cluster` + `nightly-merge` | `test/fe-pg/cluster/up.sh --output output` (must reach "cluster is up"; MySQL on 56510 and 56514), then `test/fe-pg/ci/diff_guard.sh` and `.github/workflows/fe-pg-nightly.yml` for the merge and build |
| M1: psql and pgJDBC connect and run `SELECT` | `smoke` | `test/fe-pg/clients/run_smoke.sh --kind fepg --built M1 --client psql,pgjdbc` |
| M1: PG queries in the audit log and metrics | covered by WS2 unit tests plus a manual check of `fe.audit.log` after `smoke` | n/a |
| M1: re-encode cost against the MySQL port | `bench` | `$PY test/fe-pg/bench/run_bench.py --load` (informational) |
| M2: psycopg and SQLAlchemy read workloads | `smoke` | `test/fe-pg/clients/run_smoke.sh --kind fepg --built M2 --client psycopg3,psycopg2,sqlalchemy` |
| M2: MySQL-vs-PG differential is green | `diff-mysql` | `for p in simple extended binary; do $PY test/fe-pg/diff_mysql/run_diff.py --load --protocol $p --built M2; done` |
| M2: PG rewrites match Postgres | `diff-pg` | `$PY test/fe-pg/diff_pg/run_diff.py --load --built M2` (add `--sr-via mysql-dialect` before the wire protocol exists) |
| M2: existing SQL tests over PG | `sqltester` | `.venv-fepg/sqlt/bin/python test/fe-pg/sqltester/run_pg.py` |
| M3: psql meta-commands, schema browsers | `smoke` and `corpus-replay` | `test/fe-pg/clients/run_smoke.sh --kind fepg --built M3` and `$PY test/fe-pg/corpus_replay/replay.py` |
| M3: DBeaver, Metabase, Grafana | deferred | pgJDBC `DatabaseMetaData` checks in `smoke` stand in for DBeaver; the Metabase and Grafana harnesses are deferred |
| M4 | deferred | pgx, dbt, failover, view round trip, benchmark gates |

## Suites

**Client smoke** (`clients/run_smoke.sh`). `--kind postgres` targets the reference container (defaults to port 56501) and
validates the harness itself: every check must pass there (30 of 30 checks, 2026-12-03). `--kind fepg` targets the
observer PG port 56532. Override with `--host --port --user --password --dbname`. `--client` selects
`psql,pgjdbc,psycopg3,psycopg2,sqlalchemy`. Each check has a marker `m1`, `m2` or `m3`; `--built` turns later ones into
expected failures. The summary prints per client and per check, and `--json-out FILE` stores it. The table
`fepg_smoke.t` is created before the run (Postgres through its own port, StarRocks through the leader's MySQL port;
`FEPG_SMOKE_SKIP_LOAD=1` skips it).

**MySQL-port differential** (`diff_mysql/run_diff.py`). Same statement on the observer's MySQL port (pymysql) and
PG port (psycopg), `--protocol simple|extended|binary`. Rows compare after type normalization (`fepg/normalize.py`:
decimals exact, floats with 1e-6 relative tolerance, booleans 1/0 against t/f, datetimes, NULLs). Unordered results
are sorted before the comparison. Statements marked `expect_error` must fail on both sides with the same coarse error
class.

**Postgres differential** (`diff_pg/run_diff.py`). Seed data loaded into Postgres 14 and StarRocks; each PG-dialect
statement runs on both. The statements cover the WS3 rewrites. One statement (`err_division_by_zero`) is expected to
differ until WS3 decides the semantics, because StarRocks returns NULL for `1/0`.

**Corpus replay** (`corpus_replay/replay.py`). Reads the WS4 `*.jsonl` files, replays each statement with libpq
(simple or extended with `$n` parameters), checks that it runs and that column names and type OIDs equal the recorded
ones. Prints a pass rate per client. `--target postgres` replays against the reference container; the corpus was
recorded from stock Postgres, so that is the harness self-check. The default corpus is the in-tree `fe/fe-pg/src/test/resources/pg-corpus` (exit 2 when absent). With `--target postgres` its `seed.sql` is loaded first (`--load-seed FILE` overrides).

**SQL tester over PG** (`sqltester/run_pg.py`). Replaces `lib.sr_sql_lib.MysqlLib` with `lib.pg_lib.PgLib` at start-up
and runs the unmodified `test/run.py` against the R files recorded on the MySQL port. `dual_dialect_cases.txt` is a
heuristic starting list (`scan_dual.py` filters out cases with backticks, `SHOW`, `EXPLAIN`, shell steps and similar).
It has not been validated against fe-pg yet; remove entries that need MySQL-only syntax. `PgLib` maps booleans to 1/0,
re-raises psycopg errors as pymysql errors (the tester only catches those), and sends `USE db` as
`SET search_path TO db` (`FEPG_USE_AS_SEARCH_PATH=0` disables that).

**Benchmark** (`bench/run_bench.py`). The four scenarios of the WS5 doc on both ports, JSON under `bench/results/`.
The catalog-burst PG side needs M3 and reports "unsupported" before that.

## Environment variables

`FEPG_INSTANCE` (selects every default port), `FEPG_MYSQL_HOST/PORT`, `FEPG_PG_HOST/PORT/USER/PASSWORD/DBNAME` (default dbname `default_catalog`),
`FEPG_REF_HOST/PORT/USER/PASSWORD/DBNAME` (reference Postgres), `FEPG_LOADER_HOST/PORT` (the leader, used for DDL and
loading), `FEPG_SMOKE_*`, `FEPG_JAVA_IMAGE`, `FEPG_PGJDBC_VERSION`, `FEPG_CACHE`. Defaults match the compose cluster of the selected instance. A build without `com.starrocks.pg.StarRocksFE` (check `unzip -l output/fe/lib/fe-pg-main.jar`) cannot use `up.sh --pg`: the observer exits with ClassNotFoundException.

## CI

`fe-pg-nightly.yml` (03:23 UTC, plus `workflow_dispatch`): merge upstream `main` into `fe-pg`, diff guard, watched
entry points (`MySQLReadListener.handleRequest`, `ConnectProcessor.processOnce(RequestPackage)`), `./build.sh --fe`,
fe-pg unit tests, cluster, smoke, both differentials, corpus replay, SQL tester (from M2), weekly benchmark. A red run
files one issue labelled with the owning workstream; a changed watched entry point files one for WS2 even when green.
The merge is pushed only when all gates pass. Set the repository variable `FEPG_BUILT_MILESTONE` (default `M0`) as
stages land. `fe-pg-pr.yml` runs the diff guard, the harness self-tests and the fe-pg unit tests on PRs to `fe-pg`.

## Not covered yet (deferred)

pgx, DBeaver, Metabase, Grafana and dbt harnesses; benchmark gates and thresholds; failover and forwarding tests;
view round trip; fuzzing; the release-qualification job on upstream tags.
