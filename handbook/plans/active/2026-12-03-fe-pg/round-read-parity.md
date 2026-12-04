# Round: read-query parity in the corpus replay

Status: active, started 2026-12-04.

## Goal

The corpus replay (`test/fe-pg/corpus_replay/replay.py --target fepg`) passes 389 of the 400 read statements. Make it pass at least 397 of 400, and pass all 400 if the stretch items land. Do not regress any other suite.

Write statements are out of scope. All 14 write failures come from deferred features: temporary tables, `RETURNING` and `COPY`.

## Priority

Fixes are ordered by the number of failing statements each one fixes, then by cost. A psql command recorded under both v14 and v18 counts as two statements.

| # | Cause | Statements | Owner | Cost |
|---|---|---|---|---|
| 1 | `ARRAY(SELECT f(x) FROM unnest(outer.arr) x)`: a table function in FROM that reads the outer row. `PgSubqueryRewriter.arraySubquery` refuses it, and the error surfaces as "Column 'tc.reloptions' cannot be resolved". Suggested fix: rewrite to `array_map(x -> f(x), outer.arr)`, with a NULL array treated as an empty one. | psql-017, psql-031 (`\d+`) | WS3 | medium |
| 2 | `WITH ORDINALITY` on a table function other than `unnest` or `_pg_expandarray` (`PgQueryBuilder.rangeFunction`). `pg_partition_ancestors(oid) WITH ORDINALITY AS a(relid, depth)` needs an ordinality column on the relation that `PgTableFunctions` builds. | psql-014, psql-028 (`\d`) | WS3 | small |
| 3 | Catalog columns lose their declared PG type in the result description. `pg_roles.rolvaliduntil` is declared `timestamptz` but is described as `timestamp` (1114) because the StarRocks type is DATETIME. When a select item is a plain reference to a catalog column, describe it with the column's declared PG type. This was previously listed as accepted in ws4-pg-catalog.md, and that entry must be updated. | psql-062, psql-096 (`\du`) | WS4 | medium |
| 4 | `ARRAY(subquery)` whose select item is an expression containing a nested correlated `ARRAY(... WHERE oid = ANY(polroles))` (psql `\z`). Find out which level is refused first. | psql-065, psql-098 (`\z`) | WS3 | unknown, stretch |
| 5 | `LEFT JOIN pg_catalog.pg_available_extensions() ae(name, default_version, comment) ON ...` fails analysis ("In definition of view, derived table or common table expression ..."). The column alias list and the relation's columns probably disagree (PG's function has 3 output columns; WS4 built 4). | psql-097 (`\dx`) | WS4 | small |
| 6 | `SELECT pg_sleep(30)` is described as `bool` (16), but PG describes it as `void` (2278). Describe the result as `PgTypes.VOID` and send NULL values. Keep the cancel behaviour. | pgjdbc-047 | WS4 | small |
| 7 | A standalone interval literal with more than one unit (`'1 days 0.000000 seconds'::interval`, `PgExprBuilder` line ~878). psycopg2 sends `timedelta` this way. | psycopg2-010 | WS3 | medium, stretch |

Items 1, 2, 3, 5 and 6 together fix 8 statements (397/400). Items 4 and 7 are stretch goals.

## Work split

- WS3 (branch `fe-pg-ws3-dialect`) owns items 1, 2, 4 and 7. For item 2 it may make the small `PgTableFunctions` change itself.
- WS4 (branch `fe-pg-ws4-catalog`) owns items 3, 5 and 6, including the describer hook (`PgStatementDescriberImpl`, `FallbackDescriber`) that items 3 and 6 need. Keep that hook small, because WS3 owns the rest of `com.starrocks.pg.sql`.
- Merge `fe-pg` into the workstream branch before starting. Agree any new contract in `com.starrocks.pg.api` with the coordinator first.

## Done when

- Every fix has a unit test or golden entry and a line in the workstream's Decision Log.
- On a cluster started with `up.sh --pg --local-be` from a fresh build of the branch:
  - the corpus replay shows at least 397 of 400 read statements passing, and the 14 write failures are unchanged;
  - the fe-pg unit tests, smoke M3, the MySQL differential (all three protocols), the PG differential (52/54 or better) and the diff guard all pass.
- The coordinator merges both branches into `fe-pg` and re-runs every suite on the merged build.

## Results

(filled in by the coordinator after the merge)
