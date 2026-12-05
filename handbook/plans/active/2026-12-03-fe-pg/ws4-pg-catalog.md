# fe-pg WS4: pg_catalog and client introspection

- Status: active
- Owner: unassigned
- Last Updated: 2026-12-03
- Parent: [fe-pg overview](README.md)
- Depends on: [WS1](ws1-module-bootstrap-compat.md); resolution hooks in [WS3](ws3-pg-dialect.md); `PgSession` from [WS2](ws2-wire-protocol-sessions.md)

WS4 makes PG drivers and schema browsers believe they are talking to Postgres. It serves `pg_catalog` relations, PG-flavored `information_schema`, the session functions drivers call at startup, and the PG settings registry, all from live StarRocks metadata. It implements `PgCatalogProvider` from the parent design. The client matrix and the corpus replay suite are in [WS5](ws5-testing-upstream-ci.md).

## Goal

Make PG drivers and schema browsers find the `pg_catalog`, `information_schema`, session functions and settings they query, built from live StarRocks metadata. Start by recording the client corpus against a stock Postgres; that needs no fe-pg code.

**Done when** each of these passes on the `fe-pg` branch, checked by a test, not by hand:

- [x] The normalized corpus of startup and introspection queries for every client in the [WS5 matrix](ws5-testing-upstream-ci.md#client-matrix) is checked in, with the ranked relation, column and function list. Recorded 2026-12-03: psql (14 and 18), pgJDBC 42.7.15, psycopg 3, psycopg2 and SQLAlchemy (both drivers) in `fe/fe-pg/src/test/resources/pg-corpus/`. DBeaver, Metabase, Grafana and pgx are `deferred` for this phase, as agreed with the project owner; the item needs them when they are un-deferred.
- [x] Unit tests for `PgCatalogProvider` cover each relation built: column names and types match Postgres 14, hints limit the rows built, and rows are filtered by privilege for a non-admin user.
- [x] OIDs for the same object are the same on every FE in the test cluster, and survive an FE restart. Checked by `PgOidsTest`: the OID is a pure function of the object identity (StarRocks ID, or an FNV-1a hash of the qualified name), so it cannot differ between FEs or restarts; the multi-FE cluster check is left to the corpus replay.
- [x] `SET`, `SHOW`, `current_setting()` and `pg_settings` agree, and `ParameterStatus` values come from the same registry. Checked by `PgSettingsRegistryTest` and `PgFunctionsTest`; WS2 reads `reportable()`.
- [ ] Every corpus query runs and returns Postgres's column names and types. Until WS2 lands, this runs over the MySQL port with `SET sql_dialect = 'postgres'`.
- [ ] psql `\dt`, `\d <table>`, `\dn` and `\l` return results over the PG port.

## Scope

- **In:** catalog relations as `ValuesRelation` (decision D5), OID assignment, catalog functions such as `version()`, `format_type()` and `pg_table_is_visible()`, `regclass`/`regtype` casts, the settings registry behind `SET`, `SHOW` and `pg_settings`, and the startup-query corpus.
- **Out:** parsing (WS3), wire messages such as `ParameterStatus` (WS2, which reads values from the registry), and system views with no client demand.

## Start by recording, not guessing

Catalog coverage is open-ended, so WS4 sizes itself from evidence. Before any relation is built:

1. Run each client in the WS5 matrix against a real Postgres 14 with `log_statement = all`. That means psql meta-commands, pgJDBC startup and `DatabaseMetaData`, psycopg, the SQLAlchemy dialect, DBeaver, Metabase and Grafana.
2. Normalize the logged statements and check them in as a corpus file in fe-pg. This is WS4's backlog and WS5's test input.
3. Rank the relations, columns and functions the corpus uses by how many clients need them. Build in that order.

When a new client fails, its queries get added to the corpus first, then fixed.

## Relations

Each relation becomes a `ValuesRelation` with explicit column types when WS3 resolves `pg_catalog.<name>`. As in Postgres, rows cover only the current database, which here is the session's StarRocks catalog. The "v1 depth" column below is a starting estimate; the corpus can change it.

| Relation | Rows from | v1 depth |
| --- | --- | --- |
| `pg_namespace` | databases in the session catalog, plus `pg_catalog`, `information_schema`, `public` | full |
| `pg_class` | tables, views and materialized views, from `MetadataMgr` | full for core columns |
| `pg_attribute` | table columns, with `atttypid` and `atttypmod` from `PgTypes` | full for core columns |
| `pg_type` | `PgTypes` built-ins, plus a row type per table | full for built-ins |
| `pg_database` | catalogs the user can see | full |
| `pg_roles`, `pg_user` | the current user, plus users visible to admins | minimal |
| `pg_index`, `pg_constraint` | primary keys of primary-key tables | primary keys only |
| `pg_description` | table and column comments | full |
| `pg_settings` | the settings registry | full |
| `pg_proc` | functions the corpus asks about | minimal |
| `pg_am`, `pg_attrdef`, `pg_inherits`, `pg_enum`, `pg_range`, `pg_extension` | none | empty, with the correct columns |
| `pg_tables`, `pg_views` | derived from `pg_class` and `pg_namespace` | full |

**On the leader.** A forwarded statement that reads catalog relations, such as `INSERT ... SELECT ... FROM pg_class`, is parsed again on the leader with no fe-pg session state. The provider must then build rows from `PgSession.of(ctx)` alone, skipping the session cache.

**PG `information_schema`.** A PG session that names `information_schema.columns`, `tables`, `schemata`, `views`, `table_constraints` or `key_column_usage` gets a WS4 relation with PG values, for example `data_type = 'character varying'`. Other `information_schema` tables fall through to the StarRocks ones.

**Arrays in catalog columns.** Catalog queries rely on array-valued columns (`indkey`, `proargtypes`, `relacl`) and on `= ANY(...)`. These columns are StarRocks `ARRAY<INT>` or `ARRAY<STRING>`. WS3 maps `x = ANY(arr)` to `array_contains(arr, x)`.

## Building rows cheaply

A large catalog can hold tens of thousands of tables, and external catalogs pay a metastore call per listing. To keep catalog queries cheap:

- **Pushdown hints.** WS3 passes simple equality conjuncts on the catalog relation (`oid = ?`, `relname = ?`, `nspname = ?`, `attrelid = ?`) as `PgCatalogHints`, so WS4 builds only matching rows.
- **Session cache.** Listings are cached per session with a short TTL (`pg_catalog_cache_ttl_ms`, default 5000). A schema browser fires dozens of catalog queries in a burst.
- **Row cap.** When a single relation would exceed `pg_catalog_max_rows`, WS4 truncates it, adds a `NOTICE` and counts it in `pg_catalog_truncations_total`.
- **Privileges.** Every object is filtered through `CompatMetadata` visibility checks, which use `Authorizer`, the same rule StarRocks applies to its own `information_schema`.

## OIDs

OIDs must be unique, fit in 32 bits, and stay stable across queries and FEs, because clients join on them and cache them.

| Object | OID |
| --- | --- |
| Built-in types and catalog namespaces | PostgreSQL's own values, all below 16384 |
| Internal-catalog databases and tables | StarRocks ID + 16384, while that stays below 2^31 |
| External-catalog objects, and anything past the range above | 31-bit hash of the qualified name, at or above 16384; collisions resolved deterministically |
| Columns | `attrelid` plus `attnum` (1-based column position) |

## Functions and casts

Reached through `PgCatalogProvider.resolveFunction`. The corpus sets the order; these appear in nearly every driver's startup:

- `version()` returns `PostgreSQL <server_version> on StarRocks <version>`. Drivers parse the leading `PostgreSQL X.Y`.
- `current_database()`, `current_schema()`, `current_schemas(bool)`, `current_user`, `session_user`, `pg_backend_pid()`
- `current_setting(name)`, `set_config(name, value, is_local)`
- `format_type(oid, typmod)`, `pg_get_userbyid(oid)`, `pg_table_is_visible(oid)`, `pg_type_is_visible(oid)`
- `obj_description`, `col_description`, `shobj_description`
- `has_table_privilege`, `has_schema_privilege`, `has_database_privilege`
- `pg_get_expr`, `pg_get_indexdef`, `pg_get_constraintdef`; v1 returns NULL or primary-key text
- `pg_encoding_to_char(int)`
- Casts: `'name'::regclass`, `oid::regclass::text`, `::regtype`, `::regproc`, mapped by WS3 to WS4 lookups

## Settings registry

One registry backs `SET`, `RESET`, `SHOW`, `SHOW ALL`, `current_setting`, `pg_settings` and the `ParameterStatus` messages WS2 sends.

| Setting | Default | Behavior |
| --- | --- | --- |
| `server_version`, `server_version_num` | per the WS2 decision | read-only |
| `search_path` | `"$user", public` | the first existing entry becomes the current StarRocks database; v1 stores but ignores later entries (overview D4) |
| `TimeZone` | StarRocks `time_zone` | written through to StarRocks `time_zone` with `modifySystemVariable`, so it is forwarded to the leader |
| `statement_timeout` | `0` | written through to `query_timeout`, converting milliseconds to seconds, and forwarded the same way |
| `DateStyle` | `ISO, MDY` | only `ISO` accepted |
| `client_encoding`, `server_encoding` | `UTF8` | only `UTF8` accepted |
| `standard_conforming_strings` | `on` | read-only |
| `extra_float_digits` | `1` | stored; affects float formatting |
| `application_name` | from startup | stored; reported with `ParameterStatus` |
| `max_identifier_length` | `63` | read-only |
| `transaction_isolation` | `read committed` | read-only |
| Names containing a dot (`myapp.x`) | none | stored, as PG allows custom settings |
| Any other unknown name | none | error `42704`, as in PG |

## Tasks

- [x] Startup and introspection corpus for psql, psycopg 3, psycopg2 and SQLAlchemy (`fe/fe-pg/src/test/resources/pg-corpus/`)
- [x] Corpus for pgJDBC
- [ ] Corpus for DBeaver, Metabase, Grafana and pgx (`deferred`)
- [x] Relation framework: typed `ValuesRelation` builder, hints, session cache, row cap
- [x] `pg_namespace`, `pg_class`, `pg_attribute`, `pg_type`, `pg_database`
- [x] Remaining relations from the table, in corpus order
- [x] PG `information_schema` relations (`tables`, `columns`, `schemata`, `views`, `table_constraints`, `key_column_usage`)
- [x] OID scheme and stability tests across FEs
- [x] Catalog functions and `reg*` casts
- [x] Settings registry, wired to WS2 `ParameterStatus` and to StarRocks session variables (WS2 calls `PgSettingsRegistry.reportable`)
- [x] Privilege filtering tests with a non-admin user
- [x] `pg_catalog_*` metrics (`pg_catalog_truncations_total`)
- [ ] Corpus replay through the MySQL port or the PG port, once WS3 and WS2 have landed on `fe-pg`
- [ ] Per-relation cache for forwarded statements on a multi-FE cluster; external-catalog `pg_attribute` scope (`deferred`)

## Acceptance Criteria

- **M1:** fixed answers for the pgJDBC and psql startup queries.
- **M3 gate:** every corpus query runs and returns PG-shaped results. psql `\dt`, `\d table`, `\dn` and `\l` work. DBeaver, Metabase and Grafana browse schemas and run dashboards.

## Open questions

- [x] Should views and materialized views both appear in `pg_class`, as `relkind` `v` and `m`? Yes; see the Decision Log.
- [ ] Are external catalogs in v1 scope for `pg_attribute`, given the metastore cost? The corpus gives cost evidence only (see the Decision Log); the scope call is still open.
- [x] Should `public` map to a real StarRocks database or be an empty alias? An alias that always exists; see the Decision Log.

## Decision Log

- 2026-12-03: Added `PgCatalogHints` to `resolveRelation` so catalog rows are built only for objects a query can match.
- 2026-12-03: Recorded the corpus against stock Postgres 14.25 with `log_statement=all`. Covered: psql 14 and 18 (meta-commands and tab completion), pgJDBC 42.7.15, psycopg 3.3.9, psycopg2 2.9.13, SQLAlchemy 2.0.58 with the `psycopg` and `psycopg2` drivers. 414 distinct statements: psql 110, pgJDBC 114, SQLAlchemy 136, psycopg 3 30, psycopg2 24. `ranking.md` has the ranked backlog; the recording scripts are in `pg-corpus/record/` and re-record with `run_all.sh`.
- 2026-12-03: pgJDBC 42.7.15 recorded (default and `preferQueryMode=simple`): 114 statements, 89 touching the catalog. The first attempt was blocked because the sr-dev Maven could not download the driver; the cached jar was used instead (it must sit under the scratch tree, which is all the container mounts). `getSuperTables` and `getAttributes` are not implemented by the driver, so they are not in the corpus. pgJDBC's startup parameters (`extra_float_digits`, `DateStyle`, `application_name`, `client_encoding`) are not statements and are not in the log; WS2 and the settings registry must take them from the pgJDBC docs.
- 2026-12-03: DBeaver, Metabase, Grafana and pgx are `deferred` for the corpus, as agreed with the project owner.
- 2026-12-03: Corpus SQL is stored as the client sent it, not rewritten. Oid literals (`WHERE c.oid = '16387'`) refer to the oids on the recording server, so the replay suite compares column names and types, not rows. Result types are recorded by `pg_type.typname`.
- 2026-12-03: Answer to the `relkind` `m` question: yes, `pg_class` must be able to return `m`. psql filters on `'m'` in `\dt`-family listings and tab completion (`relkind IN ('r','S','v','m','f','p')`, 23 statements), and SQLAlchemy asks for `relkind = 'm'` in `get_materialized_view_names` and includes `'m'` in `has_table`, `get_columns` and reflection (32 statements). Emit `v` for views and `m` for materialized views; a client that filters on `m` and finds none still works.
- 2026-12-03: Answer to the `public` question: make `public` an alias that always exists in `pg_namespace`. 56 corpus statements (psql 20, SQLAlchemy 36; pgJDBC not counted) use `'public'`, `current_schema()` or `pg_table_is_visible()` to resolve unqualified names, and `search_path` starts as `"$user", public`. How the alias resolves to a StarRocks database is a WS3/WS4 design call; the corpus only shows that it must exist.
- 2026-12-03: External-catalog evidence, not a decision: 68 of 177 corpus statements on `pg_class` (psql 32 of 54, pgJDBC 19 of 33, SQLAlchemy 17 of 90) carry no `relname`, `oid`, `nspname` or `relnamespace` predicate, so `PgCatalogHints` cannot narrow them (psql listing meta-commands and tab completion, SQLAlchemy bulk reflection). Every listing on an external catalog would pay a metastore call per table, so the row cap and the session cache are needed even in v1; whether external catalogs get `pg_attribute` is left open.
- 2026-12-03: Build order from the ranking: `pg_type`, `pg_class`, `pg_namespace`, `pg_attribute`, `pg_constraint`, `pg_description`, `pg_index`, `pg_attrdef`, `pg_am` and `pg_collation` are needed by both psql and SQLAlchemy; `pg_database`, `pg_roles`, `pg_proc` (`\df`) and `pg_settings` follow. The empty relations in the table above (`pg_inherits`, `pg_enum`, `pg_extension`) are confirmed, and the corpus adds `pg_sequence`, `pg_opclass`, `pg_policy`, `pg_publication`, `pg_publication_rel`, `pg_statistic_ext`, `pg_depend`, `pg_trigger`, `pg_collation` and `pg_auth_members` to the empty-with-correct-columns list. No corpus statement reads an `information_schema` relation; psql only excludes the `information_schema` namespace by name, so `pg_namespace` must list it (and `pg_catalog`).
- 2026-12-03: Package `com.starrocks.pg.catalog`. `PgCatalogProviderImpl` and `PgSettingsRegistryImpl` are registered in `META-INF/services`. Relations are declared in `PgRelations` as PG 14 column lists (`name:type` tokens) with a row builder each; every relation is returned as a `ValuesRelation` built with the pre-typed constructor (`new ValuesRelation(rows, names, types)`), so the analyzer takes column types from the declaration and does not infer them from cells, and an empty result still has columns. Column type mapping: `oid`, `regproc` and `xid` are INT; `name`, `char`, `text` and `pg_node_tree` are STRING; `int2`/`int4`/`int8` are SMALLINT/INT/BIGINT; `bool` is BOOLEAN; `float4`/`float8` are FLOAT/DOUBLE; `int2vector`, `oidvector`, `oid[]` and `int2[]` are ARRAY<INT>; `text[]` and `aclitem[]` are ARRAY<STRING>. Known gap: PG types `oid`, `name` and `char` reach WS2 as int4 and text, because a StarRocks type carries no PG type tag. The corpus replay compares names, so it will flag the type differences for the coordinator to decide on a contract change (a per-column `PgType` hint).
- 2026-12-03: Relations built: `pg_type`, `pg_namespace`, `pg_class`, `pg_attribute`, `pg_attrdef`, `pg_description`, `pg_constraint`, `pg_index`, `pg_am`, `pg_collation`, `pg_database`, `pg_roles`, `pg_user`, `pg_proc`, `pg_settings`, `pg_tables`, `pg_views`, `pg_matviews`, `pg_indexes`, and empty `pg_inherits`, `pg_enum`, `pg_range`, `pg_extension`, `pg_trigger`, `pg_policy`, `pg_publication`, `pg_publication_rel`, `pg_sequence`, `pg_depend`, `pg_statistic_ext`, `pg_auth_members`, `pg_opclass`, `pg_tablespace`, `pg_language`. PG `information_schema`: `tables`, `columns`, `schemata`, `views`, `table_constraints`, `key_column_usage`. Name resolution: `pg_catalog.<rel>`, bare `pg_*`, and `information_schema.<one of the six>`; any other name returns empty so WS3 falls through to StarRocks. `PgCatalogAnalyzeTest` checks that every column the corpus ranking lists exists, and that each relation analyzes inside `SELECT * FROM (...)` with the declared types.
- 2026-12-03: `pg_class` carries `r` for tables, `v` for views, `m` for materialized views, and `i` for the primary-key index of a primary-key table (`<table>_pkey`), which `pg_index`, `pg_constraint` and `pg_indexes` reference. Row types: `pg_type` has one composite row (`typtype` `c`, `typrelid` the table OID) per table, view and MV. Only primary-key tables (`KeysType.PRIMARY_KEYS`) get a constraint and index. `pg_roles` and `pg_user` list the current user, plus every user for a session that holds GRANT (root). Owner columns are the superuser OID 10, which `pg_get_userbyid` prints as `root`. `pg_database` lists the catalogs the user has any privilege on (`default_catalog` has OID 5).
- 2026-12-03: `public` is an alias row in `pg_namespace` (OID 2200) unless a real database called `public` exists, in which case that database is the namespace. `public` has no relations of its own; `regclass('public.t')` and `search_path` resolve it to the session's current database. The first existing entry of `search_path` becomes the current StarRocks database when the setting is written; a `public` entry keeps the current database.
- 2026-12-03: OIDs (`PgOids`): built-ins below 16384 use PG's values (`pg_catalog` 11, `public` 2200, `information_schema` 13000, `pg_class` 1259 and the other catalog relations); catalog relations PG numbers are given 11000 and up in declaration order, which is append-only. Internal-catalog databases and tables are StarRocks ID + 16384, and an ID that would pass 2^31-1 (or a negative one) falls back to a hash. Everything else (external catalogs, indexes, constraints, row types, roles, catalogs) is a 31-bit FNV-1a hash of a prefixed qualified name (`rel:`, `db:`, `idx:`, `con:`, `typ:`, `role:`, `cat:`) in [16384, 2^31-1), so it is the same on every FE and after a restart. Collisions inside one snapshot are resolved by probing upward in sorted-name order; a hint-narrowed build that skips the colliding neighbour can therefore give a colliding object a different OID than a full listing would. At 31 bits this needs a collision in one catalog, and is accepted for v1. Column identity is `attrelid` plus `attnum`.
- 2026-12-03: Hints are applied twice. First they narrow what is loaded: `nspname`, `relnamespace`, `relname`/`tablename`/`typname`, and `oid`/`attrelid`/`conrelid`/`indrelid`/`objoid`/`adrelid` pick the databases and tables fetched (an `oid` below 16384 skips user objects entirely, and for external catalogs the OID is computed from the name so no metastore call is made for non-matching tables). Then every equality hint on a column of the relation is checked against the built rows. A `pg_class` `relname` hint also matches `<table>_pkey`.
- 2026-12-03: Session cache: per live session (`isLive()`), keyed by relation, catalog, user and hints, with the `pg_catalog_cache_ttl_ms` TTL and at most 64 entries; a read-only `PgSession.of(ctx)` session (the leader) never caches. Row cap: a relation with more than `pg_catalog_max_rows` rows, or a catalog snapshot that hits the cap, is truncated, logged at WARN with the text `NOTICE:`, and counted in `pg_catalog_truncations_total` (registered lazily through `CompatMetrics`). The provider has no channel to send an actual NOTICE message to the client; WS2 can map the log or the counter if it wants one.
- 2026-12-03: Privileges: databases through `CompatMetadata.isDatabaseVisible`, tables through `isTableVisible` (any privilege on the object), catalogs through the new `CompatWs4Auth.isCatalogVisible`. `has_table_privilege` and friends do not look at the privilege name: they answer "the user holds some privilege on the table". New facade `com.starrocks.pg.compat.CompatWs4Auth` (new file only): `isSuperuser` (GRANT on the system), `visibleUsers`, `isCatalogVisible`.
- 2026-12-03: Functions over column values are CASE or IN expressions over the OIDs known when the function is resolved, so the stock BE can run them. Constant arguments are folded to a literal on the FE. Expansions are capped at 5000 branches (`PgFunctions.MAX_EXPANSION`) and logged. `format_type` is a CASE over `PgTypes.builtins()` with `IF`/`concat` typmod handling for `varchar`, `bpchar` and `numeric`. `pg_get_expr(expr, relid)` returns its first argument cast to text (`pg_attrdef.adbin` already holds the default text). `pg_get_constraintdef` returns `PRIMARY KEY (cols)`, `pg_get_indexdef` the `CREATE UNIQUE INDEX` text (or the column name for `(oid, n, ..)` with n > 0), `pg_get_viewdef` the view or MV definition. Errors raised during resolution are `SemanticException`s whose message starts with `[pg:SSSSS]` (42P01 unknown relation, 42704 unknown type or setting, 3F000 unknown schema).
- 2026-12-03: Exact names `resolveFunction` handles (case-insensitive; a `pg_catalog.` prefix is stripped): `version`, `current_database`, `current_schema`, `current_schemas`, `current_user`, `session_user`, `user`, `pg_backend_pid`, `current_setting`, `set_config`, `pg_encoding_to_char`, `format_type`, `pg_get_userbyid`, `pg_table_is_visible`, `pg_type_is_visible`, `pg_function_is_visible`, `pg_relation_is_publishable`, `obj_description`, `col_description`, `shobj_description`, `pg_get_expr`, `pg_get_constraintdef`, `pg_get_indexdef`, `pg_get_viewdef`, `pg_get_serial_sequence`, `pg_get_triggerdef`, `pg_get_statisticsobjdef_columns`, `pg_get_function_result`, `pg_get_function_arguments`, `has_table_privilege`, `has_column_privilege`, `has_any_column_privilege`, `has_schema_privilege`, `has_database_privilege`, and the casts `regclass`, `regtype`, `regproc`, `regnamespace`, `to_regclass`, `to_regtype` (name or integer to OID) with their reverses `regclass_name`, `regtype_name`, `regproc_name`, `regnamespace_name` (OID to display name, as `oid::regclass::text` prints it). Any other name returns empty.
- 2026-12-03: `reg*` details. A constant string is parsed as PG does (optional double quotes, lower-casing of unquoted parts, `schema.name`, `pg_catalog.` prefix); a constant integer is passed through; any other expression is cast to INT, so a non-constant text argument (a column holding names) is not supported in v1. `regclass('t')` searches `pg_catalog` relations, then the current database; a primary-key index name resolves to the index OID. `regproc` accepts any function name and returns `procNameOid(name)`: the `pg_proc` row OID (10000 + position) for functions fe-pg lists, otherwise a stable value in 12000-15999 shared with `pg_type.typinput` and friends, so `typinput = 'array_in'::regproc` works. `regclass_name` prints the bare name for relations in the current database and `pg_catalog`, `db.name` otherwise, quoting identifiers that need it; an unknown OID prints as its number.
- 2026-12-03: Settings registry (`PgSettingsRegistryImpl`): state in `PgSession.settingValues()`; keys are lower-case; the only entries not shown by `all()` are `_orig.*`, which remember the StarRocks `time_zone` and `query_timeout` found before the first write so that `RESET` restores them. `TimeZone` is read from the session's `time_zone` every time (one source of truth), `statement_timeout` is written to `query_timeout` in seconds (rounded up; `0` writes the StarRocks default of 300) with `CompatSessions.modifySystemVariable`; both forward to the leader as that facade does. Read-only settings raise `55P02`, an invalid value `22023`, an unknown name `42704`, a dotted name is stored. A write on a read-only session (the leader) raises `25006`. `reportable()` returns the 13 GUC_REPORT names with PG's spelling. `pg_settings` is built from the same registry.

## Fix round 1 (first integrated run)

- Settings: `get`, `set`, `reset` and SHOW normalize names (trim, lower-case, collapse whitespace) and alias `transaction isolation level` to `transaction_isolation`, `time zone` to `TimeZone` and `session authorization` to `session_authorization`. This fixes SQLAlchemy's `show transaction isolation level`. `standard_conforming_strings` accepts only `on` on write (22023 otherwise); `default_transaction_isolation` was added. The connect-time settings of psycopg 2/3 and pgJDBC (`extra_float_digits`, `DateStyle`, `client_min_messages`, `default_transaction_read_only`, `application_name`, `client_encoding`) are covered by a test.
- Table functions: `resolveTableFunction` is implemented in `PgTableFunctions`. `pg_get_keywords()` returns (word, catcode, catdesc) with a fixed keyword list, `pg_partition_ancestors(oid)` returns an empty `relid` relation, and `pg_available_extensions()` returns an empty relation with PG's four columns. Other names return empty so WS3 falls through. `_pg_expandarray` is not implemented.
- Nullability error (pgjdbc-023, pgjdbc-031, "error nullablel column, index: 0, slot: ColumnRef"): not reproducible in process. Declared types from `ValuesRelation` carry no NOT NULL information, and the stock analyzer marks a values column nullable only when a cell is a NULL literal. The likely cause is the FE/BE version skew behind the string-INSERT segfault, or stock nullability derivation for a join on a values column. There is no FE-side fix that does not need a real NULL cell. Status: undetermined, re-check with the matching BE.
- Column types: json columns already report 114 through `PgTypes.forStarRocks`. Arrays stay `ARRAY<STRING>` (`relacl`, `reloptions`) and `ARRAY<INT>` (`proargtypes`, `indkey`), because the analyzer accepts them as typed ValuesRelation columns without a contract tag. `rolvaliduntil` was reported as timestamp here; fixed in the read-parity round.
- `seed_starrocks.sql` mirrors `seed.sql` in the syntax the dialect accepts (no COMMENT ON, CREATE INDEX, REFERENCES or MATERIALIZED VIEW).

## Documented differences (accepted for v1)

- `name`, `oid`, `char` (and `bpchar`, `varchar`) catalog columns are reported as text or int4/int8: the harness treats 19/18/1042/1043 as text and 26/24/2205/2206 as int4/int8.
- `rolvaliduntil`: described as `timestamptz` (1184) since the read-parity round, but the value text has no UTC offset (`2026-01-02 03:04:05`), because the BE sends a DATETIME. psycopg 3 reads it as session time zone (checked); pgJDBC uses the JVM default. The catalog value is NULL in practice.
- `relacl`, `reloptions` are text arrays and `proargtypes` is an int array, not `aclitem[]` and `oidvector`.

## Fix round 2 (first run on the matching BE)

Cluster: `FEPG_INSTANCE=ws4 up.sh --pg --local-be`, output built from this branch. The local BE needed a harness fix: `be_entrypoint.sh` linked `bin/` and `lib/` read-only, so `start_be.sh` could not write `be.pid` or `lib/udf-runtime`. They are now a copied `bin/` and a real `lib/` of links.

- Nullability error (pgjdbc-023, pgjdbc-031): confirmed as BE version skew. Both statements run and return the right rows on the matching BE; no FE change.
- `current_schema()`, `current_schemas()`, `pg_table_is_visible()`, `pg_type_is_visible()` and `regclass` output now use the search path when the session has no current database (the state of a fresh PG connection): the schemas of `"$user", public, ...` that exist and are visible. Before, `\dt` listed nothing. `reset search_path` re-applies the default path, so it also gives a session without a database `public` as its current database.
- New: `pg_table_size`, `pg_relation_size`, `pg_total_relation_size` (OLAP data size), `pg_indexes_size` (0), `pg_size_pretty`, `json_build_object` and `jsonb_build_object` (to `json_object`), `json_build_array` and `jsonb_build_array` (to `json_array`). `\dt+` works.
- Corpus replay with `seed_starrocks.sql` (CREATE SCHEMA and the unqualified `public` database had to be created by hand, see below): 190 of 414 statements pass.

Failures that are not WS4's, by owner:

- WS3 dialect: three-part column references `pg_catalog.pg_class.oid` (115 statements, nearly all of SQLAlchemy); `CREATE SCHEMA`; `ARRAY(subquery)` (11); correlated subqueries with a non-equality or outer-only predicate (psql `\d`: `AND a.atthasdef`, `a.attcollation <> t.typcollation`); set-returning functions in expressions (`unnest`, `generate_subscripts`, `_pg_expandarray`); `WITH ORDINALITY`; lateral join (`\dx`); `LIKE ... ESCAPE`; `RETURNING`; temporary tables; cursors (`DECLARE`, `FETCH`, `CLOSE`); `COPY`; `SAVEPOINT`; multi-unit intervals; column labels of unaliased `CASE` and casts (`reloftype`, `oid`); NULL literals typed as boolean instead of text in `UNION`; `resolveTableFunction` is not called by the analyzer yet (`pg_get_keywords`, `pg_partition_ancestors` fail with "Unknown table function"; they pass in unit tests).
- WS2 wire: arrays are sent as `text` in the StarRocks format `["a","b"]`, not as `{a,b}` with the array type OID; the simple protocol reports JSON as `text`; `SHOW transaction isolation level` labels its column with the typed name instead of `transaction_isolation` (`LocalStatements.canonicalName` compares only the exact name); a fresh session has no current database, so unqualified names fail with "No database selected" (suggestion: call `PgServices.settings().reset(session, "search_path")` once after login).
- Known and accepted: `relacl`, `reloptions`, `proargtypes` arrays arrive as text.
- Not done: `\dd` needs the system column `tableoid` on catalog relations.

## Read-parity round (items 3, 5 and 6)

- Declared types (item 3): `PgCol` builds a `timestamptz` column with a private DATETIME type object (`PgDeclaredTypes.TIMESTAMPTZ`, equal to DATETIME). `PgDeclaredTypes.describe` is called by `PgStatementDescriberImpl` and `FallbackDescriber`: a plain reference keeps the object and is described as 1184; a computed value is a normal DATETIME (1114). Only `timestamptz` is overridden. `oid`, `name` and `char` are not reported as 26, 19 and 18. For the simple protocol, `ResultTranslator.isAmbiguous` also asks the resolver for DATETIME columns, so such a statement is analyzed one more time.
- `pg_available_extensions()` (item 5) has three columns, as in PG 14 and 18 (name, default_version, comment); the view adds installed_version. The earlier four-column relation made `ae(name, default_version, comment)` fail analysis.
- `pg_sleep` (item 6): a select item that is a call of `sleep` is described as `void` (2278), and `ResultTranslator.row` sends NULL for any void column (PG sends an empty string; NULL was requested). The call is still executed, so cancel is unchanged. The simple protocol keeps `bool` for it, because the MySQL column definition is not ambiguous.

## PostgreSQL 18 round (items 1 to 4)

- Reference (item 1): the reference Postgres is `postgres:18` (18.4). The seed loads unchanged and `replay.py --target postgres` passes on the new corpus (393 of 393).
- Version (item 2): `pg_server_version` defaults to `18.4` (`server_version_num` 180004). `version()` reads the configured value, so the three version strings (ParameterStatus, `SHOW server_version`, `version()`) cannot differ. GUC_REPORT now also has `scram_iterations` (PG 16) and `search_path` (PG 18); `pg_settings` has a read-only `scram_iterations` of 4096.
- Corpus (item 3): re-recorded against postgres:18 with psql 18, pgJDBC 42.7.15, psycopg 3.3.9, psycopg2 2.9.13 and SQLAlchemy 2.0.58: 393 statements (the earlier corpus had 414; the psql 18 variants issue fewer catalog queries). PG 18 logs `Parameters:` with a capital P; `build_corpus.py` matches it without regard to case.
- Catalog columns (item 4), ranked by corpus statements fixed: `pg_index.indnullsnotdistinct` (27, SQLAlchemy), `pg_constraint.conperiod` (3, psql), `pg_database` `datlocprovider`, `datlocale`, `daticurules` (1, psql). `pg_database` has the PG 18 column order (`datlastsysoid` is gone). Also added so the relations match PG 18, although the corpus does not read them: `pg_constraint.conenforced` (true) and `confdelsetcols`, `pg_collation.colllocale` and `collicurules`, `pg_class.relallfrozen`, `pg_type.typsubscript`, `pg_attribute.attmissingval` (attcacheoff removed, `attstattarget` moved to the PG 18 position), `pg_publication.pubgencols`, `pg_publication_rel.prqual` and `prattrs`, `pg_statistic_ext.stxexprs`, `pg_auth_members.oid`, `inherit_option` and `set_option`, and the new empty relation `pg_publication_namespace` (read by psql 18 `\dRp`).
- Decision: the new columns of the empty relations are typed like PG 18. `pg_attribute.attmissingval` is `text[]` (there is no `anyarray` in `PgTypes`).
