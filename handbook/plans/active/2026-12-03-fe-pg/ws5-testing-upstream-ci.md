# fe-pg WS5: Compatibility testing and upstream CI

- Status: active
- Owner: unassigned
- Last Updated: 2026-12-03
- Parent: [fe-pg overview](README.md)
- Depends on: [WS1](ws1-module-bootstrap-compat.md); consumes [WS2](ws2-wire-protocol-sessions.md), [WS3](ws3-pg-dialect.md), [WS4](ws4-pg-catalog.md)

WS5 produces the evidence for every milestone gate and keeps the fork honest as upstream moves. It owns the client matrix, the differential suites, the performance comparison, and the nightly job that merges upstream `main` and tells the right workstream when something breaks.

## Goal

Check every milestone gate with a suite in CI, and catch upstream drift every night before it reaches a release. Start with the compose cluster and client harnesses against stock StarRocks and Postgres; they need no fe-pg code.

**Done when** each of these exists and runs in CI on the `fe-pg` branch:

- [ ] The compose cluster in [Test cluster](#test-cluster) starts from one command, locally and in CI.
- [ ] A smoke harness for each client in the [matrix](#client-matrix) reports pass or fail per client. Harnesses for stages that are not built yet are marked as expected failures.
- [ ] The MySQL-port differential runner, the Postgres differential runner and the catalog corpus replay each run against the cluster and report row-level differences.
- [ ] The PG connection class for the existing SQL tester runs the dual-dialect list of `test/sql` cases, without editing existing test files.
- [ ] The nightly job merges upstream `main`, runs the [diff guard](README.md#core-changes), checks the watched `ConnectProcessor` entry points, builds with `./build.sh --fe`, runs the suites, and files one routed issue per red run.
- [ ] The benchmark runs each scenario on both ports and stores the results.
- [ ] Each milestone gate in the [overview](README.md#milestones) maps to a named suite.

## Scope

- **In:** the test cluster, client smoke tests, differential tests against the MySQL port and against real Postgres, replay of the WS4 catalog corpus, the benchmark, the nightly merge job, triage routing, and release qualification on upstream tags.
- **Out:** unit and byte-level tests inside each workstream, which their owners write.

## Test cluster

A compose file starts a leader FE, a follower FE, a PG-serving observer and one BE, all from the same build of the `fe-pg` branch (every FE carries fe-pg; only the observer starts the PG main class), plus a Postgres 14 container for comparison. The same setup runs locally and in CI, and each suite loads its data before it starts.

## Client matrix

| Client | Exercises | First needed |
| --- | --- | --- |
| psql (the two latest majors) | simple query, meta-commands, cancel with Ctrl-C | M1 |
| pgJDBC (latest) | extended protocol, binary transfer, `DatabaseMetaData`, `Statement.cancel()` | M1 |
| psycopg 3 and psycopg2 | extended and simple protocol, type adaptation | M2 |
| SQLAlchemy (postgresql dialect) | reflection, ORM queries | M2 |
| pgx (Go) | extended protocol with heavy binary use | M2 |
| DBeaver, through pgJDBC `DatabaseMetaData` | schema browsing | M3 |
| Metabase (API-driven sync and questions) | introspection, generated SQL | M3 |
| Grafana (PG data source, API-driven) | macros, time-series queries | M3 |
| dbt-postgres | DDL, `INSERT ... SELECT`, `CREATE TABLE AS` | M4 |

The GUI tools are tested through their APIs or the driver calls they make, never through a UI.

## Suites

| Suite | What it catches | Owner of failures | Cadence |
| --- | --- | --- | --- |
| Client smoke | a client cannot connect, start up or run its basic queries | WS2 or WS4, by stage | nightly |
| MySQL-port differential | adapter and type bugs: the same SQL, valid in both dialects, sent to both ports, results compared row by row after type normalization | WS2 | nightly |
| Existing SQL tests over PG | regressions across many statement types: the `test/sql` cases (224 suites) rerun through the PG port, limited to cases valid in both dialects | WS2, WS3 | nightly |
| Postgres differential | wrong rewrites: the same PG query on Postgres and fe-pg over the same data, results compared | WS3 | nightly |
| Catalog corpus replay | introspection gaps: every recorded WS4 query must run and match Postgres' column names and types | WS4 | nightly |
| View round trip and leader parse | stored view SQL that changes meaning, and forwarded statements that parse differently on the leader | WS3 | per commit |
| Forwarding and failover | DDL and DML from the PG observer land on the leader with the same results, before and after the leader moves to the follower | WS3, WS5 | nightly |
| Benchmark | adapter overhead, compared on both ports | WS2 | weekly, and on every release tag |

The existing SQL tester talks to StarRocks through `pymysql` (`test/lib/mysql_lib.py`). The PG variant adds a psycopg connection class in new files beside it, so no existing test file changes.

## Benchmark

Each scenario runs on the MySQL port and the PG port of the same FE, so the only difference is the protocol path.

| Scenario | Metric |
| --- | --- |
| Large scan returning many rows | rows per second at the client |
| Many small point queries | p50 and p99 latency |
| Extended protocol, prepared and executed repeatedly | statements per second |
| Schema browser burst of catalog queries | wall time for the burst |

The gate thresholds are open; see the open questions. The M1 result decides whether the BE `PgResultWriter` seam moves up the plan.

## Nightly upstream merge

1. Fetch upstream `main` and merge it into the fork's `fe-pg` branch. A merge conflict means someone edited a core file, which is a policy failure in its own right.
2. Run the overview's [diff guard](README.md#core-changes): the only upstream files modified are the core-change files.
3. Check whether upstream changed `MySQLReadListener.handleRequest`, which fe-pg's read loop mirrors, or `ConnectProcessor.processOnce(RequestPackage)`. If either changed, file an issue for WS2 even when the build is green.
4. Build with `./build.sh --fe`, then run the nightly suites.
5. Route failures: compile errors in `compat` go to WS1, adapter or protocol failures to WS2, translation to WS3, catalog to WS4. Each red run files one issue with the failing suite, the upstream commit range, and the first failing test.

Releases follow upstream release tags, not `main`. A tag gets the full matrix and the benchmark before an fe-pg build is published for it.

## Tasks

- [x] Compose cluster: leader, follower, PG observer, BE and Postgres, built from the `fe-pg` branch
- [x] Client smoke harness for each client in the matrix
- [x] MySQL-port differential runner and type normalization rules
- [x] PG connection class for the existing SQL tester, and the list of dual-dialect cases
- [x] Postgres differential runner and seed data
- [x] Catalog corpus replay, using the WS4 corpus file
- [x] Benchmark scenarios and result storage
- [x] Nightly merge job, diff guard, watch on the mirrored `ConnectProcessor` entry points, and failure routing
- [ ] Release qualification job on upstream tags (`deferred`)
- [ ] pgx, DBeaver, Metabase, Grafana and dbt harnesses (`deferred`); benchmark gates (`deferred`); failover and forwarding tests, view round trip, fuzzing (`deferred`)
- [ ] Verify the compose cluster against a real build (blocked: baseline build failed on a 403 from the Maven mirror; run `test/fe-pg/cluster/up.sh --output <output>`)

## Acceptance Criteria

WS5 is done for a milestone when that milestone's gate in the [overview roadmap](README.md#milestones) is checked by a suite in CI, not by hand.

## Open questions

- [ ] Where does CI run, and can it start a StarRocks cluster with a BE on every nightly run?
- [ ] What overhead thresholds should the benchmark gates use, compared with the MySQL port?
- [ ] Which Postgres major should be the reference: 14, or the latest?

## Decision Log

- 2026-12-03: Releases are qualified on upstream release tags; the nightly merge against `main` is an early warning only.
- 2026-12-03: WS5 files live under `test/fe-pg/`, `test/lib/pg_lib.py` and `.github/workflows/fe-pg-*.yml`; no existing file is edited. The SQL tester keeps `MysqlLib`; `test/fe-pg/sqltester/run_pg.py` swaps in `PgLib` at start-up.
- 2026-12-03: The BE comes from `starrocks/be-ubuntu:4.1.8`, the newest tag on Docker Hub (no 4.2.x, no recent main nightly). FEs run the mounted build in `starrocks/fe-ubuntu:4.1.7` (JDK 17). The observer main class is an env override until WS1 lands.
- 2026-12-03: Harness validated against `postgres:14` only (30 of 30 smoke checks, corpus replay self-test); the cluster and the fe-pg-facing runs are unverified until a build exists.
