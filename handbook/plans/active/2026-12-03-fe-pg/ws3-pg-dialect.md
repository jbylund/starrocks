# fe-pg WS3: PG dialect to StarRocks AST

- Status: active
- Owner: unassigned
- Last Updated: 2026-12-04
- Parent: [fe-pg overview](README.md)
- Depends on: [WS1](ws1-module-bootstrap-compat.md); `PgTypes` and `PgSession` from [WS2](ws2-wire-protocol-sessions.md)

WS3 turns PostgreSQL SQL text into StarRocks AST nodes that the stock analyzer and optimizer accept unchanged. It provides two things from the parent design's contracts: `PgDialectParser`, which `SqlParser` calls for `sql_dialect = postgres` on any FE, and `PgStatementSplitter`, which WS2 calls to split and classify each query before it reaches `ConnectProcessor`.

## Goal

Make `sql_dialect = postgres` parse PostgreSQL SQL into StarRocks AST that the stock analyzer accepts, on any FE, and give WS2 a splitter that classifies each statement. Start with the parser comparison; it needs no fe-pg code.

**Done when** each of these passes on the `fe-pg` branch, checked by a test, not by hand:

- [x] A written parser decision is in this doc's Decision Log, backed by the spike results on a query corpus: coverage, parse speed and packaging cost for each option. See [the spike](ws3-parser-spike.md).
- [x] Golden-file tests pass for each area in [Testing](#testing): PG input, expected StarRocks SQL, or the expected SQLSTATE for rejected input.
- [x] The splitter has unit tests for multi-statement text, quoted semicolons, dollar quoting, comments, and the command tag and `Kind` of each statement.
- [x] The view round-trip test and the leader-parse test pass for every view-defining and forwarded statement in the golden files.
- [ ] Over the MySQL port (44 of 54 differential statements pass; the 8 environment failures and 2 documented differences are in [Documented differences](#documented-differences)), after `SET sql_dialect = 'postgres'`, the read queries of the psycopg and SQLAlchemy workloads in the WS5 matrix run and return the same results as Postgres over the same data.
- [x] From a non-leader FE with `sql_dialect = 'postgres'`, `CREATE TABLE`, `INSERT`, `UPDATE`, `DELETE` and `CREATE VIEW` in PG syntax are forwarded and give the same result as on the leader.

## Scope

- **In:** choosing the parser, the splitter and statement classification, PG parse tree to StarRocks AST, name resolution, type-name and literal mapping, function and operator mapping, semantic rewrites, `$n` parameters for Describe, and parsing forwarded statements on the leader.
- **Out:** `pg_catalog` contents ([WS4](ws4-pg-catalog.md), reached through `PgCatalogProvider`), protocol and execution ([WS2](ws2-wire-protocol-sessions.md)), PG features with no StarRocks equivalent (rejected with `0A000`).

## Precedent

The Trino dialect in `fe/fe-core/src/main/java/com/starrocks/connector/parser/trino/` does the same job: a separate grammar, an `AstBuilder` that outputs StarRocks AST, and `Trino2SRFunctionCallTransformer` for function mapping. WS3 copies its structure, but lives in fe-pg and reaches `SqlParser` through the WS1 dialect registry instead of a hard-coded branch. Like the Trino branch, which calls `setRelationAliasCaseInSensitive(true)`, `PgDialectParser` sets any context flags PG semantics need.

## Parser choice

The first WS3 deliverable is a spike that compares three candidates on the same corpus: the WS5 client startup queries plus a sample of real BI queries.

| | libpg_query (JNI) | ANTLR PG grammar | Calcite Babel parser |
| --- | --- | --- | --- |
| Grammar fidelity | Exact: PG's own parser | High, community-maintained | Partial; PG conformance mode |
| Output | PG parse tree as protobuf or JSON | ANTLR parse tree | Calcite `SqlNode` |
| Pure Java | No; native library per platform | Yes | Yes |
| Parse speed | Fast, native C | Known to be slow on this grammar | Fast |
| Error positions | PG-identical | Good | Good |
| Main cost | JNI packaging, crash isolation | Grammar size and maintenance | Gaps in PG syntax; a second AST to map |

**Decided (2026-12-03): libpg_query through JNI.** The spike parsed 533 client and BI statements with libpg_query and with the ANTLR grammar alike, but the ANTLR grammar rejected 8 of 63 valid expression forms, needs an ANTLR runtime newer than the FE's 4.9.3, and gives non-PG error text. Results, packaging and risks are in [ws3-parser-spike.md](ws3-parser-spike.md). ANTLR was not adopted as a fallback; if a native crash class appears, the fallback is a worker process.

## Translation pipeline

1. **Split** (WS2 calls `split()`). Parse the query string into PG statements. Return each statement's source slice, its kind (`EXECUTE` or `LOCAL`, below), its command tag and its `$n` count. Cache each parse tree on the current thread, keyed by its slice.
2. **Parse** (`SqlParser` calls `PgDialectParser.parse(sql, sessionVariable)` from inside `ConnectProcessor`). Reuse the cached tree when the text matches, so a statement is parsed once on the PG FE; otherwise parse.
3. **Build the AST.** Walk the PG tree and build `com.starrocks.sql.ast` nodes. Resolve relation names (next section), map types, functions and operators, and apply the semantic rewrites.

`ConnectProcessor` sets each statement's `OriginStatement` to the `COM_QUERY` text, which is the PG statement. That text goes to the audit log and, for DDL and DML on a non-leader FE, to the leader together with `sql_dialect = postgres`.

**Parsing on the leader.** The leader runs `PgDialectParser` on forwarded text with no fe-pg session state and no cached tree. It must build the same AST from the plain `ConnectContext` alone: the forwarded current catalog and database, plus forwarded session variables. `PgSession.of(ctx)` gives that read-only view. Anything that needs other PG session state must not affect statements that can be forwarded.

## Name resolution

The mapping is fixed by decision D6: PG database is the StarRocks catalog, and PG schema is the StarRocks database.

| PG name | Resolves to |
| --- | --- |
| `t` | `pg_catalog` first, as in PG, then the current StarRocks database. v1 ignores further `search_path` entries, so the leader resolves forwarded statements the same way |
| `s.t` | database `s` in the session catalog, or `PgCatalogProvider` when `s` is `pg_catalog` |
| `d.s.t` | catalog `d`, database `s`, table `t` |

**Identifier case.** PG folds unquoted identifiers to lowercase and keeps quoted ones as written. StarRocks table names are case-sensitive and column names are not. So a mixed-case StarRocks table can only be reached from PG with a quoted name, unless a session flag turns folding off. See the open questions.

## Types and literals

- Type names: `int2`/`smallint` to `SMALLINT`, `int4`/`integer` to `INT`, `int8`/`bigint` to `BIGINT`, `float4`/`real` to `FLOAT`, `float8`/`double precision` to `DOUBLE`, `numeric(p,s)` to `DECIMAL(p,s)`, `text` to `STRING`, `varchar(n)` to `VARCHAR(n)`, `bool` to `BOOLEAN`, `timestamp` to `DATETIME`, `json`/`jsonb` to `JSON`.
- `numeric` with no precision maps to `DECIMAL(38, 9)`. This is a documented difference.
- `timestamptz` maps to `DATETIME` after conversion to the session `TimeZone`. Values lose their offset; this is documented.
- Casts: `x::t` and `CAST(x AS t)` become `CastExpr`. Typed literals such as `DATE '...'` and `TIMESTAMP '...'` are supported.
- Strings: `E'...'` escape strings and `$$...$$` dollar quoting become plain string literals.
- `INTERVAL '1 day'` becomes StarRocks `INTERVAL 1 DAY` when it has a single unit. Compound intervals are rejected in v1.

## Functions and operators

The function map lives in one table-driven class, like the Trino transformer. Entries that StarRocks already provides under the same name (`ilike`, `string_agg`, `array_agg`, `date_trunc`, `coalesce`, `nullif`) pass through unchanged. v1 needs at least these:

| PG | StarRocks AST | Note |
| --- | --- | --- |
| `a \|\| b` | `concat(a, b)` | StarRocks `\|\|` is logical OR unless `PIPES_AS_CONCAT` is set |
| `a ILIKE b` | `ilike(a, b)` | |
| `a ~ b`, `a ~* b` | `regexp(a, b)`, `regexp(lower(a), lower(b))` | regex dialect differences documented |
| `a IS DISTINCT FROM b` | `NOT (a <=> b)` | |
| `extract(epoch FROM t)` | `unix_timestamp(t)` | other fields map to StarRocks `extract` |
| `position(a IN b)` | `locate(a, b)` | |
| `substring(x FROM a FOR b)` | `substr(x, a, b)` | |
| `agg(x) FILTER (WHERE p)` | `agg(if(p, x, NULL))` | |
| `to_char(t, fmt)` | `date_format(t, fmt')` | the format string is translated |
| `now()`, `current_timestamp` | `now()` | |
| `generate_series(a, b)` | StarRocks table function of that name | check the version |
| `x = ANY(arr)` | `array_contains(arr, x)` | needed by catalog queries (WS4) |
| `version()`, `current_setting()`, `current_schema()` | from `PgCatalogProvider.resolveFunction` | WS4 |

## Semantic rewrites

| Difference | PG behavior | Rewrite |
| --- | --- | --- |
| Integer division | `int / int` truncates to an integer | `a DIV b` when both sides are integer types, which needs types at build time |
| NULL ordering | `ASC` puts NULLs last, `DESC` puts them first | add explicit `NULLS LAST` / `NULLS FIRST` to every `ORDER BY` item that has none |
| `OFFSET` without `LIMIT` | allowed | add `LIMIT` with the maximum value |
| `LIMIT ALL` | no limit | drop the limit |
| Division by zero | error `22012` | not fixable without BE changes; documented |

The integer-division rewrite needs operand types. **Decided: a post-analysis rewrite through `CompatAnalyzer`.** For a statement that contains `/`, the builder emits `DIVIDE`, the stock analyzer types it, and the locations of `DIVIDE` nodes with two integer operands are rebuilt as `DIV`, repeated until stable (at most four rounds). A type pass in fe-pg would have to duplicate name resolution and function return types. See [the spike](ws3-parser-spike.md#integer-division).

## Parameters

Executed statements never contain `$n`: at Execute, WS2 renders the bound values into the text as typed literals before the statement reaches `ConnectProcessor`. `$n` reaches `PgDialectParser` only for Describe. There it becomes a StarRocks `Parameter` expression (`fe/fe-parser/src/main/java/com/starrocks/sql/ast/expression/Parameter.java`), and WS3 infers each parameter's type from where it is used: a comparison with a column, an explicit cast, or an `INSERT` target column. It falls back to `unknown` (OID 705).

## Local statements

Some statements never reach `ConnectProcessor`. `split()` marks them `LOCAL`, and WS2 runs them against `PgSession`.

| Statement | Handling |
| --- | --- |
| `SET x = v`, `SET x TO v`, `RESET x`, `SHOW x` for PG settings | `PgSession` settings, registry owned by WS4. Settings with a StarRocks session variable (`TimeZone`, `statement_timeout`) are passed through. |
| `BEGIN`, `START TRANSACTION`, `COMMIT`, `ROLLBACK` | v1: accepted as no-ops with a `NOTICE`, pending the open question in the parent doc |
| `DISCARD ALL`, `DEALLOCATE` | reset session state or drop prepared statements |
| `SAVEPOINT`, `LISTEN`, `NOTIFY`, `COPY` | `0A000` |

## DDL and DML

- `CREATE TABLE` with PG column types becomes StarRocks `CreateTableStmt`. A PG `PRIMARY KEY` creates a StarRocks primary-key table. Otherwise StarRocks defaults apply for key type and distribution.
- `INSERT ... VALUES`, `INSERT ... SELECT`, and `UPDATE`/`DELETE` on primary-key tables map directly.
- `INSERT ... ON CONFLICT DO UPDATE` on a primary-key table maps to a plain `INSERT`, because StarRocks primary-key tables already upsert. `ON CONFLICT DO NOTHING` is rejected.
- `RETURNING` is rejected with `0A000`.

## Testing

- **View round trip:** for every view or materialized-view definition, regenerate the SQL with `AstToSQLBuilder`, parse it as StarRocks SQL, and check that it analyzes to the same plan. Stored view definitions are StarRocks SQL, so this guards decision D4.
- **Leader parse:** parse each forwarded-kind statement once with full PG session state and once with only `PgSession.of(ctx)`, and check that the ASTs match.
- **Golden files:** PG input, expected StarRocks SQL, and the expected SQLSTATE for rejected input. Organized by feature.
- **Differential:** [WS5](ws5-testing-upstream-ci.md) runs the same query on Postgres and on fe-pg, and compares the results for the rewrites above.

## Tasks

- [x] Parser spike and a written decision ([ws3-parser-spike.md](ws3-parser-spike.md))
- [x] AST builder for `SELECT`: joins, subqueries, CTEs, window functions, `GROUP BY`, `ORDER BY`, `LIMIT`/`OFFSET`
- [x] Splitter, classification, command tags and the per-thread parse cache
- [x] Name resolution with `PgCatalogProvider` hooks, including catalog pushdown hints
- [x] Type-name and literal mapping
- [x] Function and operator map
- [x] Semantic rewrites, including the type pass for integer division
- [x] `$n` as `Parameter` for Describe, with type inference
- [x] DDL and DML mapping
- [x] Leader-side parsing without session state, and the view round-trip and leader-parse tests
- [x] Golden-file suite

## Documented differences

Statements of the WS5 differential (`test/fe-pg/diff_pg`, `--sr-via mysql-dialect`) where the result differs from PG on purpose or because of StarRocks:

- `avg(numeric)` has scale 8 in StarRocks and up to 16 in PG (`agg_filter_group`). Cast to a wider `numeric` to see more digits.
- `SELECT 1 / 0` returns NULL in StarRocks and raises `22012` in PG (`err_division_by_zero`). The builder does not add a check, because it would slow every division.
- A `numeric` or float cast to an integer rounds (PG) through `round()`, which the type pass inserts; a `text` cast to an integer does not.
- `serial`, `bigserial` and `smallserial` are `BIGINT AUTO_INCREMENT`; the column is wider than in PG.
- `UNIQUE`, `CHECK` and `FOREIGN KEY` constraints are accepted and not enforced. `PRIMARY KEY` becomes a StarRocks primary key table hashed on the key.
- `ON CONFLICT ... DO UPDATE` is a plain `INSERT`, which upserts on a primary key table. `ON CONFLICT DO NOTHING` and `RETURNING` are `0A000`.
- Environment, not WS3: `concat_pipes`, `concat_null`, `position_in`, `substring_from_for`, `substring_commas`, `overlay_trim`, `coalesce_bool` and `quoted_ident_fold` fail with `invalid field name: _source_id_` (or `_tablet_id_`) from the BE. The same queries fail the same way in the default dialect: the cluster's BE image (`starrocks/be-ubuntu:4.1.8`, aarch64) is older than this FE for `ORDER BY ... LIMIT`. The same image also crashes (SIGSEGV in `BinaryColumnBase::append_selective`) on `INSERT` of a string into a primary key table, in any dialect, so the forwarding demo uses integer columns.
- `ARRAY(SELECT ...)` is `(SELECT array_agg(... ORDER BY ...) ...)`: an empty result is NULL, in PG an empty array. Only a plain single-column select is rewritten; other inner queries are `0A000`.
- A correlated scalar subquery whose correlation is not a plain inner = outer equality (psql `\d`: `AND a.atthasdef`, `a.attcollation <> t.typcollation`) is rewritten to a LEFT JOIN on a derived table with the correlated inner columns exposed; a value that also reads outer columns is computed outside and guarded by a marker column. A scalar subquery that returns more than one row per outer row is not detected (PG raises `21000`).
- Set-returning functions in a select list (`generate_series`, `unnest`, `generate_subscripts`, `information_schema._pg_expandarray`) become lateral table functions in FROM. `WITH ORDINALITY` works for `unnest` only; other functions give `0A000`. `LEFT JOIN LATERAL` stays `0A000` (the StarRocks analyzer supports lateral only with inner and cross joins), as do `RETURNING`, temporary tables and `COPY`.
- `LIKE ... ESCAPE c` rewrites the pattern to the `\` escape; a compound interval (`'1 year 2 mons'`) is a sum of single-unit intervals only when added to or subtracted from a value; `HH:MM:SS` forms and a standalone compound interval are `0A000`.
- `CREATE SCHEMA [IF NOT EXISTS] name` is `CREATE DATABASE` and `DROP SCHEMA [IF EXISTS] name [CASCADE|RESTRICT]` is `DROP DATABASE`. StarRocks drops a database with its tables, so `RESTRICT` (the PG default) does not fail with `2BP01` on a non-empty schema: the check needs the catalog, which the parser does not read. `AUTHORIZATION` and schema elements are `0A000`.
- An all-NULL column of a set operation is cast to text (PG), not left boolean (StarRocks); a CASE without alias is named after its ELSE result when that has a name.

## Acceptance Criteria

- **M2 gate:** the psycopg and SQLAlchemy read workloads in the WS5 matrix translate and run, and the round-trip suite passes.
- **M4 gate:** DDL and DML in the matrix run on a non-leader FE through forwarding, with the same results as on the leader, including after a leader failover.

## Open questions

- [ ] Should a session flag turn off identifier lowercasing for existing mixed-case tables?
- [ ] Which `numeric` default precision causes the fewest surprises for BI tools?
- [ ] Should `search_path` with several user schemas be supported after v1, and how would the leader learn it?

## Decision Log

- 2026-12-03: The parser is registered as `sql_dialect = postgres` and called by the stock `ConnectProcessor`; a separate splitter classifies statements for WS2, and `LOCAL` statements bypass `ConnectProcessor`.
- 2026-12-03: Forwarded statements are parsed again on the leader from PG text, so v1 name resolution uses only the current database and `pg_catalog`.
- 2026-12-03: The parser is libpg_query `18.1.0` through a small JNI wrapper, not the ANTLR PG grammar and not Calcite Babel. On 533 statements (psql, pgJDBC, SQLAlchemy and psycopg traffic, TPC-H, PG-specific constructs) libpg_query and ANTLR both parsed everything, but ANTLR rejected 8 of 63 valid expression forms, needs ANTLR 4.10+ while the FE ships 4.9.3, and its errors differ from PG's. Warm parse time is 34 us median and 307 us p99 for libpg_query with decoding, and 21 us and 829 us for two-stage ANTLR, so speed does not decide it. No new Maven dependency; three native libraries of about 2 MB each, built in a glibc 2.17 image, ship in the fe-pg jar. Details and risks in [ws3-parser-spike.md](ws3-parser-spike.md).
- 2026-12-03: Integer division is rewritten after analysis, not typed at build time. The builder emits `DIVIDE`, `CompatAnalyzer` analyzes a copy, and every `DIVIDE` with two integer operands is rebuilt as `DIV` at its source location, repeated until stable. This avoids a second name-resolution and function-typing implementation in fe-pg and keeps stored view definitions correct. See [ws3-parser-spike.md](ws3-parser-spike.md#integer-division).
- 2026-12-04: The AST builders live in `com.starrocks.pg.sql.ast`, not `build`, because the repository `.gitignore` ignores every `build/` directory.
- 2026-12-04: The protobuf messages are generated from libpg_query's `pg_query.proto` with the lite runtime (`protobuf-maven-plugin` 0.6.1, protoc `${protobuf-java.version}`), with the enum constants `VALUES` and `JSON_VALUE` renamed to `VALUES_TOK` and `JSON_VALUE_TOK` because they clash in Java. The decoder recursion limit is 1000 and a `StackOverflowError` maps to `54001`. Statements over `pg_max_statement_bytes` give `54000`. `fe-pg/pom.xml` changed for this; `build.gradle.kts` did not.
- 2026-12-04: The native library is `libpgquery_jni` for `linux-aarch64`, `linux-x86_64` and `macos-aarch64`, built by `fe/fe-pg/native/build.sh` (manylinux2014 containers for Linux, the host compiler for macOS) and packed in the jar under `native/<platform>/`. It is extracted to a temporary file and loaded on first use, with a `select 1` self-test. A failure to load is logged once and the dialect answers `58000`; the FE keeps running.
- 2026-12-04: A per-thread cache of 8 parsed statements lets the dialect parser reuse the tree the splitter built for the same text. The dialect parser also takes `SET`, `BEGIN`, `COMMIT` and `ROLLBACK` to the StarRocks parser, so a MySQL-port client can `SET sql_dialect = 'mysql'` again, and turns `SHOW name` into `SELECT current_setting('name')` for the catalog provider.
- 2026-12-04: The type pass is generalised: besides `DIVIDE` it decides which casts to an integer type need `round()`. Divisions of integer constants are `DIV` without analysis. `CREATE VIEW`, CTAS, `UPDATE` and `DELETE` get the pass too (the view and CTAS through their query), so a view stores `DIV` and not `/`.
- 2026-12-04: Function conventions for the catalog provider: `resolveFunction(name, args, session)` gets the lower-case function name without `pg_catalog.`, and the already built argument expressions. A cast to `regclass`, `regtype`, `regproc` or `regnamespace` calls it with that type name and the one operand; `x::regclass::text` and `x::regtype::text` call `regclass_name` and `regtype_name` (and likewise for the other reg types). Names that WS3 maps itself (for example `length`, `substring`, `to_char`, `pg_sleep` as `sleep`) are not sent. Everything else that is not an aggregate or a window function goes to the provider first, and stays as written when the provider is absent or returns empty. `version`, `current_database`, `current_schema`, `current_user` and `session_user` go to the provider before any StarRocks built-in.
- 2026-12-04: Round 2. Correlated subqueries that StarRocks rejects are rewritten at the AST level (LEFT JOIN on a derived table) rather than in the analyzer, so fe-core stays untouched. Fully qualified `schema.rel.col` against a substituted catalog relation uses the relation's alias recorded at build time. SAVEPOINT, RELEASE, ROLLBACK TO and the cursor statements are LOCAL in the splitter; WS2 runs them. The corpus coverage test analyzes every built statement and reports buckets in `target/pg-corpus-coverage.txt`; analysis against the real tables is done by the cluster harness.
- 2026-12-04: Read-parity round. `ARRAY(SELECT f(x) FROM unnest(arr) x [WHERE p])` is `array_map(x -> f(x), array_filter(arr, array_map(x -> p, arr)))`, because StarRocks cannot resolve a table function that reads the outer row inside a subquery; `array || array` (a side that is syntactically an array) is `array_concat` with a NULL side counting as empty. `WITH ORDINALITY` on `pg_partition_ancestors` asks the catalog provider for `pg_partition_ancestors$ordinality`, a relation with the function's columns plus a bigint position (an empty one, like the function). Not done: psql `\z` (psql-065, psql-098), where `ARRAY(... ARRAY(... = ANY(outer array)))` rewrites to nested uncorrelated scalar subqueries that StarRocks refuses inside a correlated subquery ("Non-EQ correlated predicate"); the fix would hoist those subqueries into the outer FROM. psycopg2-010 stays `0A000`: StarRocks has no interval value to return.
- 2026-12-04: A correlated scalar subquery with `ORDER BY k LIMIT 1` is rewritten to `IF(count(k) > 0, min_by(v, k), any_value(v))` (`max_by` for DESC NULLS LAST) only when the key sorts NULLs last, because `min_by`/`max_by` skip NULL keys; with NULLs first (DESC, or ASC NULLS FIRST) it is left as written and fails as before. An uncorrelated subquery keeps its ORDER BY and LIMIT.

- 2026-12-04: JSON round. `json(b)_to_record(set)` is one `CAST(<json> AS STRUCT<...>)` (`PgJson`): a record whose argument has no column reference is a derived table over `unnest([cast])`; one that has is a lateral `unnest` whose columns are struct field reads, recorded in `PgBuildState.records` and substituted in `columnRef`. DECIMAL, DATE and DATETIME fields are read as STRING inside the struct and cast outside, because the BE refuses them. Probed on the BE: BOOLEAN, numbers and nested STRUCT/ARRAY/JSON fields work; keys match by exact case; a missing key and a JSON null are NULL; a string that does not fit the field type is NULL (PG errors); a duplicate key keeps the FIRST value (PG the last); a non-object input is NULL (PG errors).
- 2026-12-04: Paths are built as `$."key"` (quoted, so spaces, dots and non-ASCII work); a key with a double quote is refused by the BE ("Invalid json path") and is not supported. The BE has no negative index, so `-> -n` and `{..,-n,..}` compute the position from `json_length` (one negative index per path). `->` of a JSON null returns SQL NULL (json_query), not a JSON null; `->>` is right. `json_query` of an index on a scalar returns the scalar (PG NULL). Documented in docs/en and docs/zh.
- 2026-12-04: Parse-once EXPLAIN check (10 fields). The record form is one `cast(body AS struct<...>)` evaluated inside the unnest, and the ten fields are subfield reads of that value. Ten `get_json_string(body, '$.aN')` reads of a JSON column parse nothing (the column is already JSON) but walk the document ten times; ten reads of `body_text::jsonb` show one shared `cast(body_text AS JSON)` as a common expression (the optimizer hoists it), so `->>` does NOT parse ten times. The record form is still preferable (one walk), and the user docs recommend it.
- 2026-12-04: `@>`/`<@` stay `array_contains_all` until the type pass (`PgBuildState.containments`) finds a JSON operand, or an operand is a json cast or path read; then they are `json_contains`, which matches top-level keys and arrays but needs a nested object inside an object to be equal, not a subset. `json(b)_agg`/`_object_agg` build the JSON text (`array_join(array_agg(...))` inside `parse_json`) because the BE cannot cast ARRAY or MAP to JSON; a JSON-typed scalar element becomes a string (BE quirk). `json_typeof` reads the unquoted text, so a string whose text is `null`, `true` or a number reads as that type. `date - date` is `CAST(datediff(a,b) AS INT)` when the type pass finds both operands DATE (`PgBuildState.subtractions`).
- 2026-12-04: Not done: item 6 (`JSON_VALUE`/`JSON_QUERY`/`JSON_EXISTS`: `JsonFuncExpr` is not translated, still 0A000) and item 7 (`jsonb_set`, `jsonb_insert`, `jsonb_strip_nulls`, `||`, `-`, `#-`), `row_to_json`, `json(b)_each` in a select list, `SELECT *` next to a lateral record, non-constant `#>` paths and `->` keys.
- 2026-12-04: PG 18 round, items 5 to 7. SQL/JSON (`PgSqlJson`, `SqlJsonPath`): `JSON_OBJECT`/`JSON_ARRAY` with ABSENT ON NULL build the JSON text (json_object cannot drop a pair), otherwise call `json_object`/`json_array`; the SQL/JSON aggregates reuse `PgJson.aggregate`. `IS JSON` works on the text: a `{` or `[` start needs `parse_json` to return non-NULL (the BE returns NULL for bad object or array text but a string for bare text), scalars are checked by grammar. SQL/JSON paths translate `$`, `.key`, `."key"`, `[n]` and `[*]` only; lax and strict translate alike (lax does not unwrap arrays, a difference), and filters, `last`, ranges, methods, variables, `ERROR ON ...`, `PASSING`, `WITH UNIQUE KEYS`, `JSON_QUERY` CONDITIONAL WRAPPER, UNCONDITIONAL WRAPPER without `[*]`, and RETURNING text without OMIT QUOTES are 0A000. `JSON_EXISTS` of a `[*]` path counts items (json_exists is true for an empty array). `JSON_VALUE` returns NULL for objects and arrays, and a JSON boolean as `t`/`f`, as PG 18 does. A string value shaped like a JSON object is embedded as JSON by the BE `json_object`. `JSON_TABLE` is not done. Item 7: `any_value` already worked; `random(min,max)`, `to_bin`, `to_oct`, `array_reverse`, `array_sort` (NULLs last) and `casefold` (lower) are mapped; `uuidv7` and `uuid_extract_timestamp` are not (no uuid type).
- 2026-12-04: psql 18 `\d` publication query (psql-013, -028, -043, -056). Two fixes. A table function first in a FROM list is moved behind the first relation (StarRocks refuses it on the left of a join; it cannot read its siblings). `FROM generate_series(0, array_upper(a, 1)) s, rel WHERE rel.col = a[s]` in a subquery, whose table function reads an outer column, drops the position and tests `array_contains(a, rel.col)`; `(SELECT string_agg(v, sep) FROM R WHERE array_contains(outer, k) AND eq-correlations)` becomes `nullif(array_join(array_map(x -> x.v, array_filter(x -> array_contains(outer, x.k), (SELECT array_agg(named_struct('k', k, 'v', v)) ...))), sep), '')`: one aggregate, so each key stays with its value. The list order is R's order, not the array's. Both rewrites fire only when every relation in the FROM clause is a catalog relation (`PgBuildState.catalogRelations`), and the position rewrite only when the range is the whole array (`0`, `1` or `array_lower(a, 1)` to `array_upper(a, 1)`) and reads an outer column. The catalog arrays it reads (`prattrs`, `indkey`) have distinct elements, so dropping the position does not drop rows. Coordinator review (c3df0c48893): on user tables the first version changed results (a partial range matched the whole array, and repeated elements collapsed), and it paired keys and values from two scans whose order StarRocks does not promise. psql-071 (`\dp`, `oid = ANY(polroles)` nested in ARRAY subqueries of a correlated select list) stays a "Non-EQ correlated predicate" error: it is a different shape (a correlated ARRAY(subquery) inside another ARRAY(subquery)) and not the string_agg case.
