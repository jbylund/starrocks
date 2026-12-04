# Round: target PostgreSQL 18

Status: active, started 2026-12-04.

## Goal

fe-pg parses PG 18 SQL already (libpg_query 18.1), but everything else assumes PG 14:
- it reports itself as PostgreSQL 14.0;
- its results are checked against `postgres:14`;
- its client corpus was recorded against a PG 14 server.

This round moves all three to PG 18:
- the reference Postgres becomes `postgres:18`;
- the corpus is re-recorded against it;
- fe-pg reports 18.

It then adds the SQL/JSON functions that PG 16 and 17 introduced, checked against real PG 18. PG 19 is out of scope: confirm whether it has been released before deciding on a follow-up.

## Why the reported version matters

psql and the drivers choose their catalog queries by `server_version_num`. With 14.0 reported, psql 18 sends its PG 14 forms, so moving to 18 changes what clients ask for. The re-recorded corpus shows what that is, and new catalog columns or relations may be needed. Columns PG 15 to 18 added that clients are known to read include:
- `pg_database.datlocprovider`, `datlocale`, `daticurules`;
- `pg_index.indnullsnotdistinct`;
- `pg_constraint.conperiod`;
- `pg_attribute.attgenerated = 'v'` (virtual generated columns, PG 18).

Use the corpus to find which of these, and which others, clients actually read.

## Priority

| # | Item | Owner | Cost |
|---|---|---|---|
| 1 | Reference Postgres 18. Change `postgres:14` to `postgres:18` in `test/fe-pg/cluster/docker-compose.yml`, the recording scripts (`pg-corpus/record/pg_up.sh`, `psql_run.sh`) and the docstrings and READMEs that name it (`test/fe-pg/README.md`, `fepg/config.py`, `corpus_replay/replay.py`, `pg-corpus/record/README.md`). Check that `seed.sql` loads, and that `replay.py --target postgres` passes against PG 18 itself. Re-run the PG differential and explain every case that changes. | WS4 (first commit) | small |
| 2 | Reported version 18. Set the default `pg_server_version` to the PG 18 minor that `postgres:18` runs (for example `18.1`), with a matching `server_version_num`. Make every version string consistent. `PgFunctions.java` (sql/ast) still hard-codes "PostgreSQL 14.0 (StarRocks fe-pg)", which differs from the catalog's `version()`. Bring the GUC_REPORT list and `pg_settings` defaults up to PG 18 where clients read them. Update the unit tests that assert 14.0 or 140000, and the docs (en and zh). | WS4 | small |
| 3 | Re-record the corpus. Record against `postgres:18` with the current client versions: host psql 18, psql from the `postgres:18` image, pgJDBC, psycopg 3, psycopg2 and SQLAlchemy. Keep the same scripts and sessions. Then replay against fe-pg reporting 18. The new baseline replaces the 397/414 numbers; report old and new side by side. | WS4 | medium |
| 4 | Catalog gaps. Fix the catalog columns, relations and functions that the re-recorded corpus needs, ranked by statements fixed per change, as in the read-parity round. | WS4 | medium |
| 5 | SQL/JSON, PG 16: the constructors `JSON_OBJECT`, `JSON_ARRAY`, `JSON_OBJECTAGG`, `JSON_ARRAYAGG` (with `ABSENT ON NULL`, `RETURNING`, `KEY ... VALUE`), and the predicates `IS JSON [VALUE \| OBJECT \| ARRAY \| SCALAR]`. | WS3 | small to medium |
| 6 | SQL/JSON, PG 17: `JSON_EXISTS`, `JSON_VALUE` (with `RETURNING`, `DEFAULT ... ON EMPTY/ERROR`), `JSON_QUERY` (with `WRAPPER`, `QUOTES`). These parse as `JsonFuncExpr` and give 0A000 today. Map them to the StarRocks JSON functions with JSON-path translation. `JSON_TABLE` is a stretch goal: it is close to item 1 of the JSON round (a struct cast plus unnest) where its COLUMNS are plain paths. | WS3 | medium, stretch medium |
| 7 | Probe of other PG 16 to 18 functions. Run a list through fe-pg and map the cheap ones: PG 16 `any_value`; PG 17 `random(min, max)`, `to_bin`, `to_oct`; PG 18 `array_reverse`, `array_sort`, `casefold`, `uuidv7`, `uuid_extract_timestamp`. Record what is left. Writes (MERGE ... RETURNING, `RETURNING OLD/NEW`) and DDL (virtual generated columns) are out of scope. | WS3 | small |

## Work split and order

- **WS4** (branch `fe-pg-ws4-catalog`): items 1 to 4, in that order. Commit item 1 on its own, so the coordinator can merge it to `fe-pg` early.
- **WS3** (branch `fe-pg-ws3-dialect`): items 5 to 7, with results checked against PG 18. Until WS4's item 1 reaches `fe-pg`, make the same one-line image change in your own worktree. An identical change merges cleanly.
- Both: merge `fe-pg` first. Agree any change to a contract in `com.starrocks.pg.api` with the coordinator.

## Done when

- The reference Postgres is 18 everywhere, and fe-pg reports 18 everywhere.
- The corpus has been re-recorded against 18. The replay's new baseline and its read-statement pass rate are reported, with the gaps ranked.
- Items 5 and 6 (without `JSON_TABLE`) pass PG differential cases against PG 18. Every remaining difference is documented in the Decision Log and in `docs/en|zh/deployment/fe_pg_postgres_protocol.md`.
- These all pass on a fresh build with `up.sh --pg --local-be`: unit tests, smoke M3, the MySQL differential (all three protocols), the PG differential and the diff guard. Any change in their counts is explained.

## Results

(filled in by the coordinator after the merge)
