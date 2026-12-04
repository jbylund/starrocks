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
- [ ] Unit tests for `PgCatalogProvider` cover each relation built: column names and types match Postgres 14, hints limit the rows built, and rows are filtered by privilege for a non-admin user.
- [ ] OIDs for the same object are the same on every FE in the test cluster, and survive an FE restart.
- [ ] `SET`, `SHOW`, `current_setting()` and `pg_settings` agree, and `ParameterStatus` values come from the same registry.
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
- [ ] Relation framework: typed `ValuesRelation` builder, hints, session cache, row cap
- [ ] `pg_namespace`, `pg_class`, `pg_attribute`, `pg_type`, `pg_database`
- [ ] Remaining relations from the table, in corpus order
- [ ] PG `information_schema` relations
- [ ] OID scheme and stability tests across FEs
- [ ] Catalog functions and `reg*` casts
- [ ] Settings registry, wired to WS2 `ParameterStatus` and to StarRocks session variables
- [ ] Privilege filtering tests with a non-admin user
- [ ] `pg_catalog_*` metrics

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
