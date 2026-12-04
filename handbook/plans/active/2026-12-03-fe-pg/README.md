# fe-pg: PostgreSQL-compatible frontend for StarRocks

- Status: active
- Owner: Joe Bylund
- Last Updated: 2026-12-03

## Summary

fe-pg is a new FE module that adds a PostgreSQL wire-protocol listener to a StarRocks FE. PG clients such as psql, pgJDBC, psycopg and SQLAlchemy connect to it directly. A PG-serving FE is an ordinary FE, usually an observer: it replays the journal, plans with the stock optimizer, schedules fragments on the existing BEs and CNs, and forwards writes to the leader.

fe-pg drives the stock `ConnectProcessor` through an adapter channel that translates in both directions, and registers a `postgres` SQL dialect with `SqlParser`. Audit logging, query metrics, diagnostics, retries and leader forwarding therefore work unchanged. PG-specific code lives in the new module; core gets only the four small seams listed under [Core changes](#core-changes). Version 1 targets read-heavy BI and driver compatibility: wire protocol, a PG dialect that compiles to the StarRocks AST, and enough `pg_catalog` for drivers and schema browsers. Full PG transactions, PG-only types and BE behavior changes are out of scope for v1.

## Goals and non-goals

The hard constraint is that the fork stays cheap to rebase. Everything PG-specific is new code in `fe/fe-pg`. Existing files get only small changes in low-complexity spots, listed under [Core changes](#core-changes), and nothing in `be/` or `gensrc/` changes.

**Goals**

- PG clients connect, authenticate and run queries unmodified: psql, pgJDBC, psycopg 2/3, SQLAlchemy, DBeaver, Metabase and Grafana with their PG drivers.
- Both the simple and the extended query protocols, including prepared statements, portals and cancel requests.
- A PG dialect for `SELECT` and common DDL/DML that compiles to the StarRocks AST and runs through the stock analyzer, optimizer and scheduler.
- `pg_catalog` and PG-flavored `information_schema` deep enough for driver startup, `psql \d` and schema browsers.
- PG queries get the same audit log entries, query metrics and `SHOW WARNINGS` behavior as MySQL queries.
- Merging upstream `main` conflicts only in the files under [Core changes](#core-changes), and those changes are a few lines each.
- Query latency and throughput within a few percent of the MySQL path for the same query.

**Non-goals for v1**

- Changes to the BE, Thrift or protobuf. Results reuse the existing MySQL result sink.
- PG transaction semantics beyond what StarRocks provides. `BEGIN` and `COMMIT` map to StarRocks behavior or are accepted as no-ops, and this is documented.
- PG-only types: arrays as a first-class column type, `uuid`, `bytea`, ranges, user-defined types.
- `COPY`, `LISTEN`/`NOTIFY`, logical replication, stored procedures, triggers.
- MD5 and SCRAM-SHA-256 auth. StarRocks stores MySQL password hashes, which these methods cannot use. v1 uses cleartext over TLS, plus LDAP and JWT through the same flow.
- A `search_path` with more than one user schema. v1 resolves unqualified names against the current database and `pg_catalog` only (see D4).

## Core changes

These are the only edits to existing files. Each is small, additive and in a spot with little upstream churn.

| File | Change | Why |
| --- | --- | --- |
| `fe/pom.xml`, `fe/settings.gradle.kts` | Register the `fe-pg` module (one line each) | Build fe-pg in the reactor and in IDEs |
| `fe/fe-server/pom.xml`, `fe/fe-server/build.gradle.kts` | Add a dependency on `fe-pg` | The fe-pg jar lands in `fe-server/target/lib`, which `build.sh` already copies to `output/fe/lib`, so every FE carries it with no `build.sh` change |
| `bin/start_fe.sh` | Read the main class from `STARROCKS_FE_MAIN_CLASS`, default `com.starrocks.StarRocksFE` (two lines) | PG nodes start `com.starrocks.pg.StarRocksFE` |
| `fe/fe-core/.../sql/parser/SqlParser.java`, plus a new `SqlDialectParser.java` | A dialect registry filled through `ServiceLoader` and checked before the Trino branch (about 10 lines) | `ConnectProcessor` parses PG SQL with fe-pg's parser, locally and on the leader |
| `handbook/plans/index.md` | One line that links this plan | The handbook checker requires every active plan to be indexed |

The dialect registry also helps the existing Trino dialect, which makes it the best candidate to propose upstream.

**Diff guard.** New files are free; edits to upstream files are not. This command must print only paths from the table above:

```bash
git diff --name-only --diff-filter=MDR "$(git merge-base upstream/main fe-pg)" fe-pg
```

WS1 adds it as a CI check, and WS5's nightly merge runs it after each merge.

## Architecture

fe-pg adds a PG face to a stock FE; queries still run through unchanged `ConnectProcessor`, `StmtExecutor` and the BEs.

```mermaid
flowchart TB
    clients["PG clients<br/>psql, pgJDBC, psycopg, SQLAlchemy, BI tools"]
    subgraph proc["PG-serving FE (usually an observer)"]
        subgraph mod["fe-pg module: new code"]
            pgserver["PgServer and PgReadListener<br/>startup, TLS, auth, cancel;<br/>one COM_QUERY per statement"]
            pgchannel["PgChannel<br/>MySQL result sets and OK/ERR<br/>to PG messages"]
            dialect["PgDialectParser<br/>registered as sql_dialect=postgres<br/>PG SQL to StarRocks AST"]
            catalog["PgCatalogProvider<br/>pg_catalog.* as ValuesRelation"]
        end
        subgraph core["fe-core: stock, merged from upstream"]
            processor["ConnectProcessor<br/>audit, metrics, query IDs, diagnostics"]
            parser["SqlParser<br/>dialect registry"]
            exec["StmtExecutor<br/>analyzer, optimizer, coordinator"]
            leaderop["LeaderOpExecutor<br/>forwards DDL and DML"]
        end
    end
    bes["BEs and CNs<br/>MySQL result writer encodes rows as text"]
    leader["Leader FE<br/>also carries the fe-pg jar;<br/>parses PG text with the same dialect"]

    clients -->|PG wire protocol v3| pgserver
    pgserver -->|"processOnce(RequestPackage)"| processor
    processor --> parser
    parser --> dialect
    dialect <--> catalog
    processor --> exec
    exec -->|result sets| pgchannel
    processor -->|OK / ERR| pgchannel
    pgchannel -->|PG messages| clients
    exec <-->|fragments out, text rows back| bes
    exec --> leaderop
    leaderop -->|PG text + sql_dialect=postgres| leader
```

`PgServer` handles startup, TLS and auth, and gives the connection a stock `ConnectProcessor` whose channel is a `PgChannel`. Its read listener splits each PG query into statements, answers session-local ones itself, and runs each of the rest through `ConnectProcessor.processOnce(RequestPackage)` as one MySQL `COM_QUERY`. `ConnectProcessor` parses through `SqlParser`, which sends `postgres`-dialect SQL to `PgDialectParser`. Everything `ConnectProcessor` and `StmtExecutor` write back, both result sets and OK/ERR packets, is re-encoded by `PgChannel` as PG messages.

**Module layout**

```text
fe/fe-pg/
  pom.xml, build.gradle.kts       depends on fe-core
  src/main/java/com/starrocks/pg/
    StarRocksFE.java              main: start PgServer, then StarRocksFEServer.start()
    compat/                       the only package allowed to import fe-core runtime classes (WS1)
    wire/                         PgServer, PgChannel, PgConnectContext, PgSession, PgTypes (WS2)
    sql/                          PgDialectParser, splitter, AST builder, rewrites (WS3)
    catalog/                      PgCatalogProvider, pg_catalog relations, settings (WS4)
  src/main/resources/META-INF/services/
    com.starrocks.sql.parser.SqlDialectParser   registers PgDialectParser
  src/test/java/...               unit tests; client and differential suites live in WS5
```

## Key design decisions

### D1. Every FE carries fe-pg; PG nodes start the PG main class

`fe-server` depends on `fe-pg`, so every FE build ships the jar and registers the `postgres` dialect. PG-serving nodes run `STARROCKS_FE_MAIN_CLASS=com.starrocks.pg.StarRocksFE bin/start_fe.sh`. `com.starrocks.pg.StarRocksFE.main` starts the PG listener on a thread that waits for `GlobalStateMgr` to be ready, then calls `StarRocksFEServer.start()` on the main thread, because that call never returns. Other FEs keep `com.starrocks.StarRocksFE` and never open a PG port, but can still parse forwarded PG statements (D4). A PG node keeps its MySQL port, which makes side-by-side checks easy.

Rejected: a standalone process that talks to BEs directly. BEs hold no metadata, and the FE-to-BE plan interface is internal and changes every release.

### D2. fe-pg drives the stock ConnectProcessor through a two-way adapter channel

`ConnectProcessor` does the per-statement work that makes a query a first-class citizen: query and execution IDs, start time, the audit event and `auditAfterExec` (which also updates `COUNTER_QUERY_ALL`, `COUNTER_QUERY_ERR` and `HISTO_QUERY_LATENCY`), `Tracers`, the per-statement login re-check, explicit-transaction validation, `SHOW WARNINGS` diagnostics and `addFinishedQueryDetail`. Most of it is in `private` methods.

So fe-pg does not call `StmtExecutor` itself. `PgConnectContext extends ConnectContext` installs `PgChannel extends MysqlChannel` through the protected `mysqlChannel` field, and fe-pg calls the public `ConnectProcessor.processOnce(RequestPackage)`, the same entry point `MySQLReadListener` uses:

- **Inbound:** fe-pg's read listener decodes PG messages and handles protocol-level and session-local ones itself. Each executable statement becomes its own `RequestPackage` holding a `COM_QUERY` packet (`0x03` plus the statement text).
- **Outbound:** `StmtExecutor` writes result sets (column definitions, then MySQL text rows from the BE's MySQL result writer) and `ConnectProcessor.finalizeCommand` writes OK or ERR. `PgChannel` turns these into `RowDescription`, `DataRow`, `CommandComplete` and `ErrorResponse`.

Rejected: calling `StmtExecutor` directly, which would mean copying that private bookkeeping into fe-pg and silently missing upstream fixes to it. Also rejected: a `ProtocolChannel` interface across the 56 `getMysqlChannel()` call sites, and a BE `PgResultWriter`. Both are too invasive for now and stay on the list of seams to upstream later.

### D3. The PG parser is a registered SQL dialect

`SqlParser.parse(sql, sessionVariable)` checks a dialect registry, filled through `ServiceLoader`, before its existing Trino branch. fe-pg registers `PgDialectParser` under `postgres`. Each PG session sets `sql_dialect = postgres` through `ConnectContext.modifySystemVariable(...)`, not `setSqlDialect()`, so the variable is recorded as modified and forwarded (D4).

`PgDialectParser` builds `com.starrocks.sql.ast` nodes, and the stock analyzer, optimizer and scheduler run unchanged. The recommended parser underneath is libpg_query (PG's own grammar, through JNI). The alternative is an ANTLR grammar kept in the module. [WS3](ws3-pg-dialect.md) decides between them.

### D4. Forwarded statements carry PG text and the dialect

On a non-leader FE, `LeaderOpExecutor` forwards DDL and DML to the leader as the original SQL text, together with the session's modified variables as a `SET` statement. The leader applies that `SET` before it parses (`ConnectProcessor.proxyExecute`). `sql_dialect` has no `DISABLE_FORWARD_TO_LEADER` flag, so the leader parses the PG text with `PgDialectParser`, which every FE carries (D1). A leader failover keeps working for the same reason.

Two consequences:

- **Views stay StarRocks SQL.** `ViewAnalyzer` and `MaterializedViewAnalyzer` store definitions as `AstToSQLBuilder` output, so a view created from a PG session is readable from any dialect. WS3 round-trip tests guard this.
- **Name resolution must be repeatable on the leader.** The leader sees the forwarded current database, not fe-pg session state. In v1, unqualified names resolve against the current database and `pg_catalog` only.

### D5. pg_catalog relations become ValuesRelation at plan time

When `PgDialectParser` resolves `pg_catalog.pg_class`, `pg_type`, `pg_attribute` and similar relations, it substitutes a `ValuesRelation` with explicit column types, built from FE metadata for the current user. These are ordinary relations, so joins, filters and subqueries over them go through the normal planner. `ConnectorType` is a hard-coded enum, so a connector-backed catalog would need a larger core edit and is rejected. The provider must also work from a plain `ConnectContext`, for statements parsed on the leader.

### D6. PG database maps to StarRocks catalog; PG schema maps to StarRocks database

PG names objects as `database.schema.table` and StarRocks as `catalog.db.table`, so the mapping lines up one to one. The connection's `database` parameter selects the catalog (default `default_catalog`). The first schema in `search_path` is the current StarRocks database, and `pg_catalog` and `information_schema` are always visible. This mapping feeds `current_database()`, `current_schema()` and every `pg_namespace` row, so it is fixed now.

### D7. Auth is cleartext over TLS, checked by core

fe-pg sends `AuthenticationCleartextPassword` and checks the reply with `AuthenticationHandler.authenticate(ctx, creds)`, the same call `MysqlProto` and Arrow Flight SQL use. It sets the user, roles and authentication provider on the context, so `ConnectProcessor`'s per-statement login re-check passes, and native, LDAP and JWT users work as they do over MySQL. A config flag in fe-pg refuses non-TLS connections, on by default.

### D8. Cancel reuses the connection registry

`BackendKeyData` carries the StarRocks connection ID and a random secret kept in `PgConnectContext`. A `CancelRequest` looks up the context with `ConnectScheduler.getContext(connectionId)`, checks the secret, and calls `ctx.kill(false, ...)`, which cancels the running statement and keeps the connection.

## Tracking upstream

The core changes keep merge conflicts rare and small, but fe-pg also depends on internal Java APIs (`ConnectContext`, `ConnectProcessor`, `QueryState`, the AST classes, `AstToSQLBuilder`) and on the MySQL packet sequence, which upstream changes without notice. Three practices keep that breakage loud and cheap to fix.

1. **One compat package.** Only `com.starrocks.pg.compat` may import fe-core runtime classes. When upstream renames or reshapes something, the fix touches one package. An ArchUnit test enforces this.
2. **A nightly upstream merge in CI.** A bot merges upstream `main` into the fork's `fe-pg` branch each night, runs the [diff guard](#core-changes), builds, and runs the compatibility suite. Compile errors catch API changes. Differential tests catch silent drift by running the same queries over the MySQL port and the PG port and comparing the results. A red build files an issue for the owner of the affected workstream.
3. **Small generic seams, upstreamed over time.** Each accepted seam shrinks the fork. Candidates, smallest first:
    - the `SqlParser` dialect registry, already in the fork, which also covers Trino;
    - a `ServiceLoader` hook in `StarRocksFEServer.start()` for extra protocol listeners, which would remove the `start_fe.sh` override;
    - a `ProtocolChannel` interface extracted from `MysqlChannel`, which also benefits Arrow Flight SQL;
    - a pluggable `TResultSinkType` for result encoding in the BE.

The fork rebases on upstream release tags for anything it ships. The nightly merge against `main` is only an early warning.

## Workstreams

The work splits into five workstreams, each with its own design doc that opens with a **Goal** and a checkable **Done when** list. They meet only at the Java interfaces below. Sizes are relative estimates, not commitments.

| # | Workstream | Owns | Depends on | Can start now | Size |
| --- | --- | --- | --- | --- | --- |
| WS1 | [Module, bootstrap and compat](ws1-module-bootstrap-compat.md) | `fe-pg` module, the core changes, `com.starrocks.pg.StarRocksFE.main`, config, observer deployment, the `compat` facade, the contract types | none | everything; its first change unblocks the others | S |
| WS2 | [Wire protocol and sessions](ws2-wire-protocol-sessions.md) | listener, startup, TLS, auth, `PgChannel` in both directions, simple and extended query, `PgConnectContext`, cancel, `PgTypes`, SQLSTATE mapping, `PgSession` | WS1 | PG message codec, `PgTypes`, SQLSTATE map, literal formatter, as plain unit-tested classes | L |
| WS3 | [PG dialect to StarRocks AST](ws3-pg-dialect.md) | parser choice, `PgDialectParser`, the statement splitter, function and operator mapping, semantic rewrites, round-trip tests | WS1; `PgTypes` from WS2 | the parser comparison spike, on a query corpus, with no fe-pg code | L |
| WS4 | [pg_catalog and client introspection](ws4-pg-catalog.md) | `pg_catalog` relations, PG `information_schema`, OIDs, session functions, PG `SET`/`SHOW` settings, startup-query corpus | WS1; resolution hooks from WS3; `PgSession` from WS2 | recording the client corpus against a stock Postgres | M |
| WS5 | [Compatibility testing and upstream CI](ws5-testing-upstream-ci.md) | client test matrix, MySQL-vs-PG differential tests, nightly upstream merge, perf comparison | WS1; consumes everything | the compose cluster and client harnesses, against stock StarRocks and Postgres | M |

Follow-up rounds: [read-query parity in the corpus replay](round-read-parity.md) (WS3 and WS4), [PostgreSQL JSON functions](round-json-functions.md) (WS3 and WS2), [target PostgreSQL 18](round-pg18.md) (WS4 and WS3).

**Testing before WS2 lands.** `sql_dialect` accepts any value, so once WS1's registry is in, any MySQL client can run `SET sql_dialect = 'postgres'` and send PG SQL through the MySQL port. WS3 and WS4 use this to test end to end without the PG wire protocol.

### Working agreement

These rules let one agent or person own each workstream in parallel on the `fe-pg` branch.

- **Branches.** Each workstream works on `fe-pg-ws<N>-<topic>`, branched from `fe-pg`, and merges back into `fe-pg` in small changes. WS1's first change merges before any other workstream merges code.
- **File ownership.** Each workstream edits only its own package (`compat/`, `wire/`, `sql/`, `catalog/`, and WS5's test directories), plus its own doc in this directory. Only WS1 edits the files under [Core changes](#core-changes). The contract types in `com.starrocks.pg.api` and this README belong to the coordinator.
- **Contract types first.** WS1's first change adds the types in the contract block below as compiling Java files in `com.starrocks.pg.api`, with empty or trivial bodies: `SqlDialectParser`, `PgStatementSplitter`, `PgStatement`, `Kind`, `PgCommandTag`, `PgType`, `PgTypes`, `PgCatalogProvider`, `PgCatalogHints`, `PgSession`, `PgSqlException`. Other workstreams implement or call them, but don't redefine them.
- **Changing a contract.** Propose the change to the coordinator with the reason and the callers it affects. The coordinator updates the contract block and the Decision Log here, and the owners of both sides confirm.
- **Open questions.** Work from the provisional default in [Risks and open questions](#risks-and-open-questions). Don't stop work on a question. If a default turns out wrong, tell the coordinator and record it in your doc's Decision Log.
- **Status.** Keep your doc's task list ticked and its Decision Log current. The coordinator reads those, not chat history.

**Interface contracts.** These types are the only cross-workstream API, in `com.starrocks.pg.api` (except `SqlDialectParser`, which lives in fe-core). Changing one follows the working agreement above.

```java
// Core seam (new file in fe-core): SqlParser.parse dispatches to a registered dialect.
public interface SqlDialectParser {
    String dialect();                                               // "postgres"
    List<StatementBase> parse(String sql, SessionVariable sessionVariable);
}

// WS3 provides, registered through META-INF/services. Runs on the PG FE and,
// for forwarded statements, on the leader.
public final class PgDialectParser implements SqlDialectParser { /* ... */ }

// WS3 provides, WS2 calls on each Query or Parse message, before anything reaches ConnectProcessor.
// PgDialectParser reuses the parse tree split() built for the same text on the same thread,
// so a statement is parsed once on the PG FE.
interface PgStatementSplitter {
    List<PgStatement> split(String pgSql, PgSession session) throws PgSqlException;
}
record PgStatement(
        String text,                // this statement's slice of the query string
        Kind kind,                  // EXECUTE (sent to ConnectProcessor) or LOCAL (SET, BEGIN, DISCARD: run by WS2)
        PgCommandTag tag,           // SELECT, INSERT, UPDATE, CREATE TABLE, SET, ...
        int paramCount) {}          // number of $n placeholders

// WS2 provides, WS3 and WS4 call: the single source of type OIDs.
final class PgTypes {
    static PgType forStarRocks(Type type);
    static PgType byOid(int oid);
}

// WS4 provides, WS3 calls while building the AST.
interface PgCatalogProvider {
    Optional<Relation> resolveRelation(QualifiedName name, PgSession session, PgCatalogHints hints);   // pg_catalog.* -> ValuesRelation
    Optional<Expr> resolveFunction(String name, List<Expr> args, PgSession session); // version(), current_setting(), ...
    default Optional<Relation> resolveTableFunction(String name, List<Expr> args, PgSession session); // FROM pg_get_keywords()
}

// WS2 provides, everyone reads: per-connection PG state.
// PgSession.of(ConnectContext) gives a read-only view for statements parsed on the leader.
interface PgSession {
    ConnectContext context();
    String currentCatalog();            // PG database
    String currentSchema();             // PG schema = current StarRocks database
    Optional<String> setting(String name);   // client_encoding, DateStyle, TimeZone, ...
    default Map<String, String> settingValues();   // mutable on live sessions; written only by PgSettingsRegistry
    static PgSession of(ConnectContext ctx);        // live session if ctx is a PgSessionCarrier, else read-only view
}
interface PgSessionCarrier { PgSession pgSession(); }   // WS2's PgConnectContext implements it

// WS4 provides, WS2 and WS4 call: SET, RESET, SHOW, current_setting(), pg_settings, ParameterStatus.
interface PgSettingsRegistry {
    Optional<String> get(PgSession s, String name);
    void set(PgSession s, String name, String value) throws PgSqlException;
    void reset(PgSession s, String name) throws PgSqlException;
    List<PgSetting> all(PgSession s);
    Map<String, String> reportable(PgSession s);    // WS2 diffs this around each SET to send ParameterStatus
}

// WS3 provides, WS2 calls on Describe.
interface PgStatementDescriber {
    PgDescription describe(String pgSql, int[] declaredTypes, PgSession s) throws PgSqlException;
}
record PgDescription(List<PgType> parameterTypes, List<PgColumn> columns /* null = NoData */) {}

// WS2 provides (PgServer), WS1's main class starts it. PgConfig (coordinator) holds every pg.conf key + default.
interface PgProtocolServer { void start(PgConfig config) throws IOException; void stop(); }

// Wiring: implementations register in META-INF/services; callers use PgServices.splitter(), describer(),
// catalog(), settings(), protocolServer(), each Optional (empty = that workstream has not landed; fall back).
```

## Milestones

Each phase ends at a gate; the M1 thin slice tests the adapter channel first.

| Phase | Workstreams | Scope | Gate |
| --- | --- | --- | --- |
| M0 · Bootstrap | WS1, WS5 | The core changes; fe-pg builds and ships on every FE; a PG node joins as an observer and its listener accepts TLS. Compat facade and its import rule in place; the nightly upstream-merge job builds. | Observer replays the journal and serves MySQL unchanged; upstream merge builds clean. |
| M1 · Thin vertical slice | WS2, WS4, WS5 | Startup, cleartext auth, simple query through `ConnectProcessor`; a stub `postgres` dialect that delegates to the StarRocks parser. Adapter returns text rows, `CommandComplete` and `ErrorResponse`; fixed answers for the psql and pgJDBC startup queries. | psql and pgJDBC connect and run `SELECT`; PG queries appear in the audit log and query metrics; re-encode cost measured against the MySQL port. |
| M2 · PG dialect and extended protocol | WS2, WS3 | PG parser for `SELECT`; extended query protocol, prepared statements, portals, cancel, type OIDs. Rewrites for casts, `ILIKE`, integer division, NULL ordering and identifier case folding. | psycopg and SQLAlchemy read workloads pass; the MySQL-vs-PG differential suite is green. |
| M3 · Catalog and BI clients | WS4, WS5 | `pg_catalog` from live metadata, PG `information_schema`, session functions, `SET` and `SHOW`. Coverage driven by the recorded introspection queries of each client in the matrix. | psql meta-commands, DBeaver, Metabase and Grafana browse schemas and run dashboards. |
| M4 · DDL, DML and hardening | WS3, WS5 | DDL and DML forwarded to the leader as PG text, including after a leader failover; view round-trip tests. TLS-only default, user docs, perf comparison in CI, the dialect registry proposed upstream. | v1 ready: the full client matrix passes on an upstream release tag. |

M1 comes before the parser and catalog work. It tests the riskiest assumption first: that driving `ConnectProcessor` through a translating channel is correct and fast enough. If the M1 gate fails, the BE `PgResultWriter` seam moves up the plan before WS3 and WS4 commit to the adapter. No dates are set yet; owners set them per workstream.

## Acceptance Criteria

- Every milestone gate above is checked by a WS5 suite in CI, not by hand.
- On the `fe-pg` branch, the [diff guard](#core-changes) passes: the only upstream files modified are the ones under Core changes.
- The full client matrix passes on an upstream release tag (M4 gate).

## Risks and open questions

| Risk | Effect | Mitigation | Owner |
| --- | --- | --- | --- |
| Upstream changes the MySQL packet sequence, `ConnectProcessor` command handling or `StmtExecutor` result writing | The adapter garbles or drops results without any compile error | Differential tests over both ports in nightly CI; upstream the `ProtocolChannel` seam | WS2, WS5 |
| `ConnectProcessor` behaves differently for MySQL-specific command details: capability flags, multi-statement "more results" flags | Wrong message order on the PG side | Feed one statement per `COM_QUERY`, pin capability flags, byte-level tests of each statement kind | WS2 |
| Re-encoding rows in the FE costs too much on large results | Lower throughput than the MySQL port | Benchmark in milestone M1; if it fails, propose a BE `PgResultWriter` as an upstream seam | WS2, WS5 |
| A forwarded PG statement resolves names differently on the leader | DDL or DML hits a different object | v1 resolves only against the current database and `pg_catalog`; forwarding tests in WS5 | WS3 |
| `AstToSQLBuilder` output does not round-trip for some ASTs | Views created from PG sessions break or change meaning | Round-trip test for every view-defining statement: parse, regenerate, parse again, compare | WS3 |
| Clients need `pg_catalog` coverage that keeps growing | Each new client brings a new failure | Record the startup and introspection queries of each target client first, and size WS4 from that list | WS4 |
| libpg_query adds a native dependency, now on every FE | Packaging and platform work, plus JNI crash risk | Decided in WS3's parser comparison; ANTLR is the pure-Java fallback | WS3 |

**Open questions.** Each has a provisional default, so no workstream waits on an answer. The coordinator can change a default; until then, build to it. A change goes in the Decision Log below.

| Question | Provisional default | Affects |
| --- | --- | --- |
| Which clients are in the v1 matrix, and in what order? | The [WS5 client matrix](ws5-testing-upstream-ci.md#client-matrix), in its row order | WS4 corpus, WS5 harnesses |
| What `server_version` does fe-pg report? | `14.0` | WS2, WS4 |
| Do `BEGIN`/`COMMIT`/`ROLLBACK` map to StarRocks transactions or do nothing? | Accept and do nothing (`LOCAL` statements), reporting `idle` transaction status | WS2, WS3 |
| Does PG-wire run on every FE, or only on dedicated observers? | Only on FEs started with the PG main class; observers recommended | WS1, WS5 |
| Is lowercasing unquoted identifiers safe for existing mixed-case tables? | Lowercase as Postgres does; no session flag in v1 | WS3 |
| What does the audit log record for a PG query? | The PG text as sent in the `COM_QUERY`, unchanged | WS2 |

## Decision Log

- 2026-12-03: Chose a `fe-pg` module running inside a stock FE over an external proxy (no planner access, lossy types) and over large in-core changes (merge conflicts with upstream).
- 2026-12-03: Accepted four small core changes: module registration, an `fe-server` dependency on `fe-pg`, a main-class override in `start_fe.sh`, and a dialect registry in `SqlParser`.
- 2026-12-03: Switched from calling `StmtExecutor` directly to driving the stock `ConnectProcessor` through a two-way `PgChannel`, because audit, query metrics, query IDs, diagnostics and the login re-check all live in `ConnectProcessor`.
- 2026-12-03: Forwarded statements carry PG text plus `sql_dialect=postgres`, so every FE carries the fe-pg jar. v1 limits `search_path` so names resolve the same on the leader.
- 2026-12-03: Added `PgCatalogHints` to `resolveRelation` (filter pushdown for catalog rows) while drafting WS4.
- 2026-12-03: The integration branch is `fe-pg`. Workstreams merge into it from their own branches, under the working agreement. Contract types live in `com.starrocks.pg.api` and land in WS1's first change.
- 2026-12-03: Set provisional defaults for every open question, so workstreams can run without waiting for answers.
- 2026-12-03: Coordinator contract update: `PgTypes` filled in from the WS2 table (plus `builtins()`, `byName`, `elementOid`, `typmod`), so WS2, WS3 and WS4 don't wait on each other for OIDs. Added `PgSessionCarrier`, `PgSession.settingValues()`, `PgSettingsRegistry`/`PgSetting`, `PgStatementDescriber`/`PgDescription`/`PgColumn`, and `PgServices`, a `ServiceLoader` locator, so workstreams call each other only through `com.starrocks.pg.api`.
- 2026-12-03: WS3 spike chose libpg_query (JNI) over ANTLR; see [ws3-parser-spike.md](ws3-parser-spike.md). The prebuilt natives for linux-x86_64, linux-aarch64 and macos-aarch64 are checked into fe-pg, built by a script in the module; the owner may revisit this in review.
- 2026-12-03: Builds run in the `starrocks/dev-env-ubuntu` image against public Maven repositories.
- 2026-12-03: Added `PgConfig` (every `pg.conf` key with its default, in one coordinator-owned class) and `PgProtocolServer`, so WS1's main class starts WS2's listener through `PgServices` with no shared file. The compat import rule exempts `com.starrocks.pg.api`, `com.starrocks.pg.compat` and `com.starrocks.pg.wire.adapter`, the WS2 package for classes that must subclass core types (`PgConnectContext`, `PgChannel`). AST, type and `com.starrocks.catalog` data classes, plus `ConnectContext` and `SessionVariable`, may be used anywhere.
- 2026-12-03: `com.starrocks.pg.StarRocksFE` lives in `fe-server` as a new file, not in `fe-pg`: it extends `com.starrocks.StarRocksFE`, which is in `fe-server`, and `fe-server` already depends on `fe-pg`. It is still a new file, so the diff guard is unaffected.
- 2026-12-04: Added `PgCatalogProvider.resolveTableFunction` (default empty), because psql and pgJDBC call set-returning catalog functions in `FROM` (`pg_get_keywords()`, `pg_partition_ancestors(oid)`), which `resolveRelation` cannot express. Found by the first integrated corpus replay.
- 2026-12-04: `PgTypes.forStarRocks` maps a StarRocks ARRAY whose innermost element is scalar to that element's PG array type (ARRAY<INT> → `_int4`, ARRAY<ARRAY<INT>> → `_int4`, as PG has one array type per element type). Arrays of MAP or STRUCT, and MAP and STRUCT themselves, stay `text`. WS2's translator then sends `array_out` text, and pg_attribute reports the array type. Found by WS4's e2e round.
