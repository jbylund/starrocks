# fe-pg WS2: Wire protocol and sessions

- Status: active
- Owner: unassigned
- Last Updated: 2026-12-03
- Parent: [fe-pg overview](README.md)
- Depends on: [WS1](ws1-module-bootstrap-compat.md)

WS2 implements PostgreSQL wire protocol v3 in fe-pg, in front of a stock `ConnectProcessor`. It covers the listener, sessions, TLS, auth, the simple and extended query flows, cancel, the PG message reader that feeds `ConnectProcessor` one `COM_QUERY` per statement, the `PgChannel` adapter that turns everything `ConnectProcessor` and `StmtExecutor` write into PG messages, the `PgTypes` OID table and SQLSTATE mapping. It carries the project's biggest risk, the adapter, which the M1 gate tests.

## Goal

Let PostgreSQL clients connect to a PG node, authenticate, and run statements through the stock `ConnectProcessor`, with results, errors, audit entries and query metrics the same as on the MySQL port. Until WS3 lands, use the M1 stub dialect that delegates to the StarRocks parser.

**Done when** each of these passes on the `fe-pg` branch, checked by a test, not by hand:

- [ ] Byte-level unit tests cover each message in [Connection lifecycle](#connection-lifecycle) and [Command dispatch](#command-dispatch), each adapter transition in [The adapter channel](#the-adapter-channel), and each statement kind from the splitter. The fuzz target on the message reader runs in CI.
- [ ] The parameter literal formatter has a fuzz test: rendered literals parse back to the same value and type.
- [ ] With the stub dialect, `psql` and pgJDBC connect over TLS, authenticate with a StarRocks user, run `SELECT` over a StarRocks table and get the same rows as the MySQL port.
- [ ] Those queries appear in the FE audit log with the PG text, and `COUNTER_QUERY_ALL` and `COUNTER_QUERY_ERR` change as they do for MySQL.
- [ ] A failed statement returns `ErrorResponse` with the mapped SQLSTATE, and the session stays usable.
- [ ] Parse, Bind, Describe and Execute with parameters work from pgJDBC and psycopg 3.
- [ ] Cancel works from psql (Ctrl-C) and from pgJDBC `Statement.cancel()`; the cancelled query stops on the BE.
- [ ] The adapter benchmark from [WS5](ws5-testing-upstream-ci.md#benchmark) has a recorded M1 result for both ports.

## Scope

- **In:** everything between the socket and `ConnectProcessor`. It also owns `PgSession`, `PgTypes`, `PgCommandTag`, the handling of session-local statements, and the M1 stub dialect, which delegates to the StarRocks parser until WS3 lands.
- **Out:** SQL parsing, splitting and rewrites ([WS3](ws3-pg-dialect.md)), `pg_catalog` ([WS4](ws4-pg-catalog.md)), `COPY`, `LISTEN`/`NOTIFY`, replication, and MD5 or SCRAM auth.

## How a statement flows

```mermaid
sequenceDiagram
    participant C as PG client
    participant R as PgReader (fe-pg)
    participant P as ConnectProcessor (stock)
    participant X as StmtExecutor (stock)
    participant A as PgChannel (fe-pg)
    C->>R: Query "SET application_name = 'x'; SELECT ..."
    R->>R: split(); run SET locally
    R->>A: CommandComplete "SET"
    R->>P: processOnce(RequestPackage(COM_QUERY "SELECT ..."))
    P->>X: parse via sql_dialect=postgres, execute
    X->>A: column definitions, text rows
    P->>A: OK (or ERR) from finalizeCommand
    A->>C: RowDescription, DataRow*, CommandComplete "SELECT n"
    R->>C: ReadyForQuery after the last statement
```

`ConnectProcessor.processOnce(RequestPackage)` is public, and it is what `MySQLReadListener.handleRequest` calls for each decoded MySQL command. fe-pg calls it the same way, so the stock per-statement work runs: query IDs, audit, query metrics, `Tracers`, the login re-check, transaction validation and `SHOW WARNINGS` diagnostics.

## Connection lifecycle

1. **Accept.** `PgServer` accepts on `pg_port` with an XNIO acceptor, mirroring `MysqlServer` and `AcceptListener`. It creates a `PgConnectContext(StreamConnection)`, which replaces the protected `mysqlChannel` field with a `PgChannel` on the same connection.
2. **TLS.** An `SSLRequest` gets `S`, then a TLS handshake through `com.starrocks.mysql.ssl.SSLChannelImp`, whose constructor takes `(SSLEngine, MysqlChannel)`; `PgChannel` is a `MysqlChannel`. A `GSSENCRequest` gets `N`.
3. **Startup.** Read `user`, `database` (selects the StarRocks catalog, per D6), `options` (`-c search_path=...`), `application_name` and `client_encoding`. Only UTF8 is accepted.
4. **Auth.** Send `AuthenticationCleartextPassword`, read `PasswordMessage`, and check it with `CompatAuth.authenticate(ctx, creds)`. That sets the user, roles and authentication provider on the context, which `ConnectProcessor`'s per-statement login re-check needs. The remote IP is used for `user@host` matching. Cleartext on a non-TLS connection is refused while `pg_require_tls` is true.
5. **Register.** `CompatSessions.register(ctx)` enforces the FE-wide connection limit and assigns the connection ID.
6. **Session setup.** Set `sql_dialect = postgres` with `ctx.modifySystemVariable(...)`, so it is recorded as modified and forwarded to the leader with DDL and DML. Do not call `setSqlDialect()` directly. Set the current catalog and database from the startup parameters. Pin the capability flags (`setCapability`) so the MySQL packet sequence never varies.
7. **Ready.** Send `AuthenticationOk`, the `ParameterStatus` set below, `BackendKeyData(connectionId, secret)`, then `ReadyForQuery('I')`.
8. **Query loop.** The read listener decodes PG messages and dispatches them (next section) until `Terminate`, then unregisters the session.

**ParameterStatus at startup:** `server_version`, `server_encoding=UTF8`, `client_encoding=UTF8`, `DateStyle=ISO, MDY`, `TimeZone` (from the StarRocks session `time_zone`), `integer_datetimes=on`, `standard_conforming_strings=on`, `is_superuser`, `session_authorization`, `application_name`.

## Read loop

`PgReadListener` mirrors `MySQLReadListener`: on a readable event it decodes complete PG messages and processes them on the connection's executor. For each executable statement it runs what `MySQLReadListener.handleRequest` runs: `ctx.setThreadLocalInfo()`, then `processor.processOnce(new RequestPackage(0, comQuery(text)))`, then the killed and graceful-exit checks with `stopAcceptQuery()` and `cleanup()`. `handleRequest` is private, so these lines are mirrored in fe-pg, and WS5's nightly merge flags changes to it.

`comQuery(text)` is the byte `0x03` (`COM_QUERY`) followed by the statement's UTF-8 text. That is the layout `ConnectProcessor.handleQuery` reads.

## Command dispatch

| Message | Handling in v1 |
| --- | --- |
| `Q` simple query | `split()` the text (WS3). For each statement: `LOCAL` runs against `PgSession` and sends its `CommandComplete`; `EXECUTE` goes through `processOnce` as its own `COM_QUERY`. On the first error, skip the rest. One `ReadyForQuery` at the end. An empty query string gets `EmptyQueryResponse`. |
| `P` Parse | `split()` the text, which must hold one statement. Store a named or unnamed prepared statement in `PgSession`. Reply `ParseComplete`. |
| `B` Bind | Decode parameter values (text, plus binary for the types in `PgTypes`), record the result format codes, create a portal. Reply `BindComplete`. |
| `D` Describe | Statement: `ParameterDescription`, then `RowDescription` or `NoData`. Portal: `RowDescription` or `NoData`. Types come from `CompatAnalyzer` run on a fresh parse with `PgDialectParser`, never on an AST that will execute. |
| `E` Execute | Render the statement with its bound parameters as literals (below) and run it through `processOnce` as one `COM_QUERY`. `max_rows = 0` streams every row; `max_rows > 0` is covered below. |
| `S` Sync | `ReadyForQuery`. After an error, every message up to `Sync` is discarded, as the protocol requires. |
| `H` Flush, `C` Close, `X` Terminate | As specified. |
| `F` FunctionCall, `d`/`c`/`f` COPY data | `ErrorResponse` `0A000` |

**One statement per `COM_QUERY`.** Even when a `Q` message holds several statements, each goes to `ConnectProcessor` alone. That keeps `CommandComplete` tagging simple, avoids MySQL's multi-result flags, and lets local and executable statements mix in one message.

**Parameters, v1.** At Execute, the statement text is sent with each `$n` replaced by a typed literal, `'<value>'::<type>`, built by one formatter. With `standard_conforming_strings = on`, the only escape is doubling single quotes. The formatter gets a dedicated fuzz test, because it is the injection boundary. The audit log then shows the values, as it does for client-side prepared statements over MySQL. Mapping to StarRocks `PrepareStmt` and `ExecuteStmt` to reuse its plan cache is a later optimization.

**Partial fetch.** When `max_rows > 0`, the portal buffers the remaining rows and serves them in chunks with `PortalSuspended`, up to `pg_portal_buffer_bytes`. Past that limit it returns `ErrorResponse` `54000`. A streaming implementation needs a pausable result fetch in core and is deferred.

## The adapter channel

`PgChannel extends MysqlChannel` overrides `sendOnePacket`, `sendAndFlush`, `flush` and `reset`, and decodes the MySQL packet stream that `StmtExecutor` and `ConnectProcessor.finalizeCommand` write for one statement:

1. **Column count** (a length-encoded integer): start a result set.
2. **N column definitions:** buffer name, MySQL type, flags, charset, length and decimals for each column. Emit `RowDescription` after the last one, unless Describe already sent it.
3. **EOF** (when not deprecated by the pinned capabilities): skip it.
4. **Rows:** each MySQL text row is a list of length-encoded strings, with `0xFB` for NULL. Emit a `DataRow` with an int32 length per value, or -1 for NULL. Count the rows.
5. **OK packet** (from `finalizeCommand`): emit `CommandComplete` built from the statement's `PgCommandTag` and either the row count or the OK packet's affected-rows field, such as `SELECT 3`, `INSERT 0 5` or `CREATE TABLE`.
6. **ERR packet:** decode the error number, SQLSTATE and message, and emit `ErrorResponse` with the mapped SQLSTATE (below).

The same packets come from `ShowResultSet` paths (`sendMetaData`), so `SHOW` statements need no special case. fe-pg always sends `COM_QUERY`, never `COM_STMT_PREPARE`, so `StmtExecutor` always writes text rows; its binary row format applies only to `COM_STMT_PREPARE` (see `handlePrepareStmt` in `StmtExecutor.java`).

**Text value fixes.** Most values pass through as bytes. These types need rewriting on the way out:

| StarRocks type | MySQL text form | PG text form |
| --- | --- | --- |
| `BOOLEAN` | `1` / `0` | `t` / `f` |
| `VARBINARY`, `BINARY` | raw bytes | `\x` followed by hex |
| `ARRAY` | `[1,2]` | sent as `text` in v1; PG array literal `{1,2}` deferred |
| `MAP`, `STRUCT` | StarRocks literal | sent as `text` |

**Binary results.** When Bind asks for binary result columns, fe-pg encodes from the text value. v1 covers `bool`, `int2`, `int4`, `int8`, `float4`, `float8`, `date` and `timestamp`. Any other type requested in binary gets `ErrorResponse` `0A000`. pgJDBC requests binary for some types by default; the WS5 client matrix confirms which ones.

**Type source.** MySQL column definitions lose detail: `VARCHAR` and `STRING` look alike, and `JSON` and complex types come through as strings. Describe always uses analyzed types. The simple query path uses MySQL column definitions in M1, then moves to analyzed types if the cost of a second analysis measures acceptable. See the open questions.

## Session-local statements

`LOCAL` statements from `split()` never reach `ConnectProcessor`:

- `SET`, `RESET` and `SHOW` of PG settings go to the WS4 settings registry. Settings that map to a StarRocks session variable (`TimeZone` to `time_zone`, `statement_timeout` to `query_timeout`) are also applied with `ctx.modifySystemVariable(...)`, so they reach the leader too. A changed reportable setting sends a new `ParameterStatus`.
- `BEGIN`, `START TRANSACTION`, `COMMIT` and `ROLLBACK` are no-ops with a `NOTICE` in v1, pending the open question in the overview.
- `DISCARD ALL` and `DEALLOCATE` reset session state or drop prepared statements.

## PgTypes

The single source of OIDs for WS2, WS3 and WS4. The OIDs are PostgreSQL's built-in values.

| StarRocks | PG type | OID | Notes |
| --- | --- | --- | --- |
| `BOOLEAN` | `bool` | 16 | text form rewritten |
| `TINYINT`, `SMALLINT` | `int2` | 21 | PG has no 1-byte integer |
| `INT` | `int4` | 23 | |
| `BIGINT` | `int8` | 20 | |
| `LARGEINT` | `numeric` | 1700 | 128-bit integer |
| `FLOAT` | `float4` | 700 | |
| `DOUBLE` | `float8` | 701 | |
| `DECIMAL(p,s)` | `numeric` | 1700 | typmod `((p << 16) \| s) + 4` |
| `CHAR(n)` | `bpchar` | 1042 | typmod `n + 4` |
| `VARCHAR(n)` | `varchar` | 1043 | typmod `n + 4` |
| `STRING` | `text` | 25 | |
| `DATE` | `date` | 1082 | |
| `DATETIME` | `timestamp` | 1114 | no time zone, like StarRocks |
| `TIME` | `time` | 1083 | |
| `JSON` | `json` | 114 | `jsonb` (3802) is an open question |
| `VARBINARY`, `BINARY` | `bytea` | 17 | |
| `ARRAY`, `MAP`, `STRUCT`, others | `text` | 25 | v1 |
| unknown parameter | `unknown` | 705 | until a type is inferred |

## Errors

`ErrorResponse` carries severity, SQLSTATE, message, and position when the parser provides one. The MySQL ERR packet carries the StarRocks error number and a MySQL-style SQLSTATE such as `42S22` (from `fe/fe-spi/src/main/java/com/starrocks/common/ErrorCode.java`). WS2 maps by error number to PG codes and falls back to `XX000`. Parse errors raised by `PgDialectParser` already carry a PG SQLSTATE in their message metadata and pass through.

| Condition | StarRocks code | PG SQLSTATE |
| --- | --- | --- |
| Syntax error | parse errors | `42601` |
| Unknown table | `ERR_BAD_TABLE_ERROR` | `42P01` |
| Unknown column | `ERR_BAD_FIELD_ERROR` | `42703` |
| Privilege denied | access-denied codes | `42501` |
| Wrong password | auth failure | `28P01` |
| Cancelled, or timed out | cancel, `ERR_TIMEOUT` | `57014` |
| Not supported | fe-pg | `0A000` |
| Anything else | any | `XX000` |

## Cancel

A `CancelRequest` arrives on a new connection carrying a process ID and a secret key. fe-pg looks up the process ID with `CompatSessions.getContext(id)`, checks the secret against the `PgConnectContext` in constant time, and calls `ctx.kill(false, ...)`, which cancels the running statement and leaves the connection open. The cancel connection then closes with no reply, as the protocol specifies.

## Observability

PG statements run through `ConnectProcessor`, so they get the stock audit entries, query metrics, query details and profiles, with the client address from `PgChannel`. The audit statement text is the `COM_QUERY` text: the PG statement, with parameters inlined for extended-protocol executions. WS2 adds `pg_auth_failures_total`, `pg_protocol_errors_total{message}`, `pg_cancel_requests_total` and `pg_adapter_rows_total`.

## Tasks

- [ ] `PgServer` acceptor and `PgReadListener` on XNIO, mirroring `MySQLReadListener.handleRequest`
- [ ] `PgConnectContext` and `PgChannel` installation
- [ ] `SSLRequest` and the TLS handshake through `SSLChannelImp`
- [ ] Startup, cleartext auth, session setup (`sql_dialect`, catalog, database, capabilities), `ParameterStatus`, `BackendKeyData`
- [ ] Simple query flow: one `COM_QUERY` per statement, with the M1 stub dialect
- [ ] Adapter state machine: result sets, OK and ERR, text value fixes, row counting
- [ ] Session-local statements
- [ ] `PgTypes`, `PgCommandTag`, SQLSTATE mapping
- [ ] Extended protocol: Parse, Bind, Describe, Execute, Sync, Close, Flush
- [ ] Parameter literal formatter, with a fuzz test
- [ ] Portal buffering for `max_rows > 0`
- [ ] Binary result encoding for the v1 types
- [ ] Cancel requests
- [ ] `pg_` metrics
- [ ] Byte-level protocol tests, plus a fuzz target on the message reader

## Acceptance Criteria

- **M1 gate:** psql and pgJDBC connect over TLS, authenticate and run `SELECT` over StarRocks tables. Those queries appear in the audit log and in `COUNTER_QUERY_ALL`. Adapter overhead is measured against the MySQL port on large scans, with results recorded in the WS5 benchmark.
- **M2 gate:** psycopg and SQLAlchemy read workloads pass through the extended protocol, and cancel works from psql (Ctrl-C) and from pgJDBC (`Statement.cancel()`).

## Open questions

- [ ] Which `server_version` should fe-pg report? Drivers enable features based on it; `14.0` is a common choice for PG-compatible servers.
- [ ] Should the simple query path pay for a second analysis to get exact column types?
- [ ] `json` or `jsonb` for StarRocks `JSON`? Some ORMs only handle `jsonb` operators.

## Decision Log

- 2026-12-03: Drive the stock `ConnectProcessor` with `processOnce(RequestPackage)`, one `COM_QUERY` per statement, instead of calling `StmtExecutor`; the adapter also translates OK and ERR packets.
- 2026-12-03: v1 binds parameters by rendering typed literals into the statement text at Execute, rather than mapping to `PrepareStmt`/`ExecuteStmt`.
