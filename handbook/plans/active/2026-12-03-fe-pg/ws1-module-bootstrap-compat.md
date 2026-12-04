# fe-pg WS1: Module, bootstrap and compat

- Status: active
- Owner: unassigned
- Last Updated: 2026-12-03
- Parent: [fe-pg overview](README.md)

WS1 makes every FE build carry fe-pg, lets a PG node start with the PG listener, and provides the compat facade every other workstream builds on. It owns all four [core changes](README.md#core-changes). It is the only workstream that blocks the others, so it lands first.

## Goal

Make every FE build carry fe-pg, let a PG node start and join as an observer, and give the other workstreams compiling contract types and a compat facade to build on. Merge the contract types first, as their own change, so the other workstreams can start merging code.

**Done when** each of these passes on the `fe-pg` branch, checked by a test or a CI step, not by hand:

- [x] The contract types from the [overview](README.md#workstreams) compile in `com.starrocks.pg.api`, and `SqlDialectParser` compiles in fe-core. This is the first change merged.
- [x] `./build.sh --fe` puts the fe-pg jar in `output/fe/lib/`.
- [x] A unit test registers a dummy dialect through `ServiceLoader` and shows that `SqlParser.parse` calls it when `sql_dialect` names it. Existing `SqlParser` tests for the `starrocks` and `trino` dialects still pass.
- [x] A script test starts an FE with `STARROCKS_FE_MAIN_CLASS=com.starrocks.pg.StarRocksFE`, sees a second start refused, and stops it with `stop_fe.sh`.
- [x] An ArchUnit test fails when a class outside `com.starrocks.pg.compat` imports from the fe-core runtime packages listed under [Compat package](#compat-package).
- [ ] On a local cluster, a node started with the PG main class joins as an observer, answers MySQL queries on `query_port`, and accepts TCP and TLS on `pg_port`, where a stub replies `ErrorResponse` with SQLSTATE `0A000`. Verified for TCP and MySQL (phase B); the TLS part is deferred to WS2, whose listener owns the TLS handshake.
- [x] The overview's [diff guard](README.md#core-changes) runs in CI and passes.
- [ ] `pg_connections_current`, `pg_connections_total` and `pg_startup_failures_total` appear on `/metrics`, and the new fe-pg docs page lists them and the `pg.conf` keys. The docs page lists them and the keys (`docs/en/deployment/fe_pg_postgres_protocol.md`, and zh); WS2 registers the metrics, so the `/metrics` check waits for WS2.

## Scope

- **In:** the module and its registration, shipping the jar on every FE, the start-script override, the `SqlParser` dialect registry, the PG main class `com.starrocks.pg.StarRocksFE`, configuration, observer deployment, the `compat` package and its import rule, metric registration, and the build-only nightly upstream merge job.
- **Out:** the wire protocol ([WS2](ws2-wire-protocol-sessions.md)), the PG parser itself ([WS3](ws3-pg-dialect.md)), the catalog ([WS4](ws4-pg-catalog.md)) and test suites ([WS5](ws5-testing-upstream-ci.md)).

## Design

### Build and ship

| File | Change |
| --- | --- |
| `fe/pom.xml` | add `<module>fe-pg</module>` after `fe-core` and before `fe-server` |
| `fe/settings.gradle.kts` | add `"fe-pg"` to `include(...)` |
| `fe/fe-pg/pom.xml`, `fe/fe-pg/build.gradle.kts` | new; depend on `fe-core` |
| `fe/fe-server/pom.xml` | add a `fe-pg` dependency next to the existing `fe-core` one |
| `fe/fe-server/build.gradle.kts` | add `implementation(project(":fe-pg"))` next to `:fe-core` |

`build.sh` already copies `fe/fe-server/target/lib/*` into `output/fe/lib/`, so the fe-pg jar and its dependencies ship on every FE with no `build.sh` change. If WS3 picks libpg_query, its native library ships the same way, as a dependency of fe-pg. Every FE needs the jar, not only PG nodes, because the leader parses forwarded PG statements (overview D4).

### Start script

`bin/start_fe.sh` hard-codes `com.starrocks.StarRocksFE` on its `nohup` and `exec` lines. Both lines change to `${STARROCKS_FE_MAIN_CLASS:-com.starrocks.StarRocksFE}`. A PG node starts with:

```bash
STARROCKS_FE_MAIN_CLASS=com.starrocks.pg.StarRocksFE bin/start_fe.sh --daemon
```

The PG main class is deliberately named `com.starrocks.pg.StarRocksFE`. Both scripts identify an FE process by that name: `start_fe.sh` refuses to start when the old PID's command line matches `grep -w StarRocksFE`, and `stop_fe.sh` refuses to stop a process whose command line lacks `StarRocksFE`. Dots are word boundaries, so `com.starrocks.pg.StarRocksFE` passes both checks with no further script edits. A name such as `PgFE` would fail both. A script test covers start, a second start (refused) and stop for the PG main class.

### Dialect registry

`SqlParser.parse(sql, sessionVariable)` currently picks Trino or StarRocks by name. The change:

1. Add `com.starrocks.sql.parser.SqlDialectParser` (new file): `String dialect()` and `List<StatementBase> parse(String sql, SessionVariable sv)`.
2. In `SqlParser`, load implementations once with `ServiceLoader` into a case-insensitive map.
3. At the top of `parse`, if the map has `sessionVariable.getSqlDialect()`, return that parser's result. Otherwise fall through to the existing Trino and StarRocks branches, unchanged.

The registry has no fallback to the StarRocks parser for registered dialects; errors from `PgDialectParser` reach the client as PG errors. A unit test with a dummy dialect covers the dispatch. The change is generic, so propose it upstream once it has been in the fork for a while.

### Main class

`com.starrocks.pg.StarRocksFE extends com.starrocks.StarRocksFE`, so it can reuse the `protected static parseArgs` and accept exactly the same flags. `main` runs four steps:

1. Parse the arguments and load `conf/pg.conf`.
2. Start a `PgServer` thread that polls `GlobalStateMgr.getCurrentState().isReady()` and binds the PG port only after that returns true.
3. Register a shutdown hook that closes the PG listener and its connections.
4. Call `StarRocksFEServer.start(options)` on the main thread. This call never returns, and it ends the process with `System.exit`.

### Configuration

PG settings live in a new `conf/pg.conf` that fe-pg reads itself, so `Config.java` stays untouched. Document every key in a new fe-pg docs page; existing `docs/en` and `docs/zh` pages stay unchanged.

| Key | Default | Meaning |
| --- | --- | --- |
| `pg_port` | `5432` | PG listener port; `-1` disables it |
| `pg_require_tls` | `true` | Refuse cleartext passwords on non-TLS connections |
| `pg_ssl_cert`, `pg_ssl_key` | unset | PEM files; when unset, reuse the FE's existing SSL keystore |
| `pg_io_threads` | `4` | XNIO worker threads for the listener |

Connection limits stay in core. `ConnectScheduler.registerConnection` enforces the FE-wide maximum for MySQL and PG sessions together.

### Compat package

`com.starrocks.pg.compat` is the only fe-pg package allowed to import fe-core runtime classes: `qe`, `server`, `catalog`, `authentication`, `mysql`, `metric`. AST and type classes from `fe-parser` and `fe-type` may be imported directly, because WS3 builds AST nodes everywhere and routing that through a facade adds no safety. An ArchUnit test in fe-pg enforces the rule.

| Facade | Wraps | Used by |
| --- | --- | --- |
| `CompatProcessor` | `new ConnectProcessor(ctx)` and `processOnce()` | WS2 |
| `CompatSessions` | `ConnectScheduler.registerConnection`, `unregisterConnection`, `getContext`; `ctx.modifySystemVariable` for `sql_dialect` and pass-through settings | WS2, WS4 |
| `CompatAuth` | `AuthenticationHandler.authenticate` | WS2 |
| `CompatAnalyzer` | `Analyzer.analyze`, for Describe before execution | WS2, WS3 |
| `CompatSql` | `AstToSQLBuilder.toSQL`, `SqlParser.parse` (the M1 stub dialect) | WS3 |
| `CompatMetadata` | `MetadataMgr` list and get calls, `Authorizer` visibility checks | WS4 |
| `CompatMetrics` | `MetricRepo.addMetric` | all |

### Deployment

Add the node with `ALTER SYSTEM ADD OBSERVER "host:edit_log_port"`, then start it with the PG main class `com.starrocks.pg.StarRocksFE` and `--helper <leader>:<edit_log_port>`. Observers are recommended, so PG load never affects leader election. Followers also work. The node keeps serving MySQL on `query_port`. Every other FE runs the same build with the default main class.

### Observability

PG queries run through `ConnectProcessor`, so they get the stock audit log entries, `COUNTER_REQUEST_ALL`, `COUNTER_QUERY_ALL`, `COUNTER_QUERY_ERR`, `HISTO_QUERY_LATENCY` and query details. The audit client address comes from `getMysqlChannel().getRemoteHostPortString()`, which `PgChannel` inherits. WS1 adds a `pg_` metric namespace through `CompatMetrics`, starting with `pg_connections_current`, `pg_connections_total` and `pg_startup_failures_total`, documented on the new fe-pg docs page. Other workstreams add their own counters there.

## Tasks

- [x] Module registration in `fe/pom.xml` and `fe/settings.gradle.kts`
- [x] `fe/fe-pg/pom.xml` and `build.gradle.kts`
- [x] `fe-server` dependency on `fe-pg` in both builds; confirm the jar lands in `output/fe/lib/`
- [x] `STARROCKS_FE_MAIN_CLASS` override in `bin/start_fe.sh`, with a test of running-process detection
- [x] `SqlDialectParser` interface, `ServiceLoader` registry in `SqlParser`, unit test with a dummy dialect
- [x] PG main class startup order and shutdown hook
- [x] `pg.conf` loader, defaults and docs page (en and zh; ja deferred to the translate workflow)
- [x] `compat` facades listed above (phase A: facades, no ArchUnit rule yet)
- [x] ArchUnit import rule for the `compat` package (phase B)
- [ ] `pg_` metrics through `CompatMetrics`: the facade exists; the three metrics are registered by WS2 (see Decision Log)
- [x] Observer deployment runbook
- [x] Nightly job that merges upstream `main` and builds: done by WS5 in `.github/workflows/fe-pg-nightly.yml`

## Acceptance Criteria (M0 gate)

- Every FE build carries the fe-pg jar, and `sql_dialect=postgres` reaches the registered parser on any FE.
- A PG FE added as an observer replays the journal and answers MySQL queries the same as a stock observer.
- The PG port accepts TCP and TLS. Until WS2 lands, a stub replies with `ErrorResponse` SQLSTATE `0A000` (feature not supported).
- The diff against upstream outside `fe/fe-pg` touches only the files under [core changes](README.md#core-changes).

## Open questions

- [ ] Default port: `5432` can clash with a local Postgres on developer machines.
- [ ] Should the dialect registry be proposed upstream before M4, so the fork carries one fewer change?

## Decision Log

- 2026-12-03: Register fe-pg as a normal module and ship it through an `fe-server` dependency instead of a standalone build; the one-line edits are acceptable.
- 2026-12-03: Override the main class in `start_fe.sh` with an environment variable instead of copying the script.
- 2026-12-03: Add a `ServiceLoader` dialect registry to `SqlParser` so the stock `ConnectProcessor` can parse PG SQL.
- 2026-12-03: `com.starrocks.pg.api` may import fe-core runtime classes (`ConnectContext`, used by `PgSession`), an allowed exception to the compat rule. `Type`, `Relation`, `Expr` and the other AST types are allowed anyway.
- 2026-12-03: Added `fe-pg` to `fe-server/pom.xml` with an explicit `${project.version}` instead of a `dependencyManagement` entry in `fe/pom.xml`, so the core diff stays at one line per file.
- 2026-12-03: The `postgres` stub dialect (`PgDialectParser`) parses on a clone of the `SessionVariable` with `sql_dialect` reset to `StarRocks` (`CompatSql.parseStarRocks`), which avoids recursion without touching the caller's session state.
- 2026-12-03: `SqlParser.parse(String, SessionVariable)` is the only parse entry that reads the dialect, and `ConnectProcessor` uses it for `COM_QUERY` and for forwarded statements. `parse(String, long sqlMode)` builds a fresh `SessionVariable`, so it always parses StarRocks SQL; this is what the leader needs for `modified_variables_sql`. Internal callers of `parse(sql, sessionVariable)` (`ConnectContext.executeSql`, `StmtExecutor` SHOW EXPORT) also reach the registered dialect when a session has it set.
- 2026-12-03: `AuthChannel` (fe-spi) has no PG constant, so `CompatAuth.passwordCredentials` labels PG logins `MYSQL`. A `PG` constant would be a new core change; deferred.
- 2026-12-03: Phase A verified: fe-pg and fe-core checkstyle, 78 fe-core and 11 fe-pg tests pass, and `./build.sh --fe` puts `fe-pg-main.jar` in `output/fe/lib/`.
- 2026-12-03: The PG main class `com.starrocks.pg.StarRocksFE` lives in the `fe-server` module (`fe/fe-server/src/main/java/com/starrocks/pg/StarRocksFE.java`, a new file), not in fe-pg. `com.starrocks.StarRocksFE` is in `fe-server`, which depends on fe-pg, so a subclass in fe-pg would make a dependency cycle. The class name and package are as specified, so `start_fe.sh` and `stop_fe.sh` need no more edits. `StubPgServer` stays in fe-pg.
- 2026-12-03: Metrics are owned by WS2. WS2's `PgServer` registers `pg_connections_current`, `pg_connections_total` and `pg_startup_failures_total` through `CompatMetrics` when it starts, because it is the only code that knows about connections. WS1 provides the facade and the docs page.
- 2026-12-03: The nightly job is done by WS5 in `.github/workflows/fe-pg-nightly.yml`; WS1 adds nothing there.
- 2026-12-03: The TLS part of the M0 gate is deferred to WS2. The M0 stub is plain TCP and answers `SSLRequest` with `N`.
- 2026-12-03: The main class reads `pg.conf` from `$STARROCKS_HOME/conf`. A missing or unreadable file gives the defaults. The effective config is printed to stdout at once and logged again when the listener starts, because the FE logger is not configured before `StarRocksFEServer.start`. A listener that fails to start is logged at ERROR and does not stop the FE. Readiness is read through the new facade `CompatLifecycle.isReady()`.
- 2026-12-03: The ArchUnit rule (`CompatImportRuleTest`, archunit-junit5 1.4.1 in the fe-pg pom and build file only) scans `com.starrocks.pg..` main classes outside `api`, `compat` and `wire.adapter`, and bans `qe`, `server`, `authentication`, `authorization`, `mysql` and `metric`, except `ConnectContext` and `SessionVariable`. The current code passes. The test also checks the rule against a test fixture that violates it.
- 2026-12-03: Phase B verified: 17 fe-pg tests pass, `start_fe_main_class_test.sh` passes, and the M0 check on the `ws5` cluster shows the observer joined, answering MySQL, and the stub answering `0A000` on the PG port.
