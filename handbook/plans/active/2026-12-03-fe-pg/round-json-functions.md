# Round: PostgreSQL JSON functions

Status: active, started 2026-12-04.

## Goal

PG clients should be able to read JSON data with the usual PostgreSQL forms:
- read paths with typed casts;
- expand arrays;
- turn JSON into rows (`jsonb_to_recordset`);
- inspect, build and aggregate JSON.

Today `->`, `->>`, `::json`/`::jsonb`, `json(b)_build_object` and `json(b)_build_array` work. Almost everything else fails. Some failures are unmapped names, others missing table functions or unsupported operators (the coordinator's probe of 2026-12-04 is under "Starting point" below).

Results must match PostgreSQL. A new section of the Postgres differential (`test/fe-pg/diff_pg`) is the oracle. JSON values are compared after parsing, not as text.

## Evidence for the priorities

The workload this targets is reads. kdb's query generator (`~/klaviyo/k-repo/python/klaviyo/kdb/kdb_uql/server/query_generator/`) shows the shapes that matter; do not copy its SQL, which works around MySQL-protocol limits:
- **Path reads from a JSON-bearing column, often a VARCHAR** (`dim_bag`), cast to typed values. Numbers often arrive as JSON strings ("69.97").
- **Keys that need quoting** in a StarRocks JSON path: spaces, quotes, dots (`"Campaign Name"`, `"Recipient's Email"`). StarRocks `json_query` accepts only `$."quoted key"`, not bracket notation, and an embedded `'` must be doubled inside the SQL literal.
- **Nested arrays expanded per row** (a lateral unnest of an `ARRAY<JSON>`), then fields read from each element.

## Priority

Items are ordered by how often an analytics read uses them, then by cost.

| # | Feature | PG forms | Owner | Cost |
|---|---|---|---|---|
| 1 | Typed path reads | `text_col::json`/`::jsonb` (on a column, not only a literal); `->` and `->>` with a key or an integer index (negative too); `#>` and `#>>` with a path array; `json(b)_extract_path(_text)`; keys with spaces, quotes, dots and non-ASCII; `(j ->> 'k')::numeric/int/bigint/bool/date/timestamp`; `->>` of a JSON string gives the unquoted text, of a JSON null gives SQL NULL | WS3 | small to medium |
| 2 | Array expansion | `json(b)_array_elements(_text)` in FROM, including `CROSS JOIN LATERAL json(b)_array_elements(t.col -> 'items') AS e` (outer column) and `WITH ORDINALITY`; in the select list; `json(b)_array_length` | WS3 | medium |
| 3 | JSON to rows | `json(b)_to_recordset(j) AS t(a int, b text, ...)` and `json(b)_to_record(j) AS t(...)`, in FROM and LATERAL. The column definition list gives names and types, so this can become item 2 plus typed reads. Missing keys are NULL. | WS3 | medium |
| 4 | Objects and tests | `json(b)_each(_text)`, `json(b)_object_keys`, `json(b)_typeof`, `jsonb ? key`, `?\|`, `?&`, `jsonb @> jsonb` and `<@` (today `@>` is turned into `array_contains_all`, which is wrong for JSON) | WS3 | small to medium |
| 5 | Building and aggregating | `to_json`/`to_jsonb` of a scalar; `json_agg`/`jsonb_agg` (with ORDER BY); `json_object_agg`/`jsonb_object_agg`; stretch: `row_to_json(t)`/`to_jsonb(t)` of a whole row | WS3 | small, stretch medium |
| 6 | SQL/JSON (PG 16+) | `JSON_VALUE`, `JSON_QUERY`, `JSON_EXISTS` (libpg_query parses them as `JsonFuncExpr`; today "the expression JSON FUNC EXPR is not supported"). Map to StarRocks `get_json_*`/`json_query`/`json_exists`. Postgres 14 cannot check these, so use goldens. | WS3 | medium, stretch |
| 7 | Changing JSON | `jsonb_set`, `jsonb_insert`, `jsonb_strip_nulls`, `jsonb \|\| jsonb`, `jsonb - key`, `#-` | WS3 | stretch |
| 8 | Wire encoding | A `json[]`/`jsonb[]` result in text format wraps each element in single quotes (`{"'{\"t\": \"open\"}'"}`), so psycopg cannot parse `array_agg(json_object(...))`. Also check: the type OID a `::jsonb` result is described with (3802) against `::json` (114), and jsonb in binary format (version byte 1). | WS2 | small |
| 9 | Unrelated small fix | `date - date` returns `3.0` (double), but PG returns integer 3. | WS3 | small |

Where PG and StarRocks disagree on JSON semantics, match PG. Where that is not possible, document the difference in the Decision Log and in `docs/en|zh/deployment/fe_pg_postgres_protocol.md`. Points to check:
- object key order (jsonb sorts keys, shorter first);
- duplicate keys;
- number precision;
- `->` on a non-object, which returns NULL rather than an error;
- whether JSON text output puts a space after `:` and `,`.

## Test data and oracle

WS3 adds a JSON section to the Postgres differential:
- **Seed table.** In both `seed.sql` (Postgres) and `seed_starrocks.sql`, create `docs (id int, body_text text/varchar holding JSON, body json)`. The rows cover:
  - nested objects;
  - arrays of objects and of scalars;
  - empty arrays and objects;
  - JSON null, and SQL NULL;
  - numbers stored as strings;
  - keys with spaces, a `'`, a `"`, a `.` and non-ASCII characters;
  - a deep path (four levels).
- **Queries.** One or more per form in items 1 to 5 and 9, each with ORDER BY. The comparison parses JSON values on both sides.
- **Item 6.** Add golden entries.
- **Item 8.** Add a psycopg 3 regression to the client smoke tests.

## Work split

- **WS3** (branch `fe-pg-ws3-dialect`): items 1 to 7 and 9, plus the test data and differential cases. Ship items 1 to 3 first, as a commit of their own.
- **WS2** (branch `fe-pg-ws2-wire`): item 8.
- Merge `fe-pg` into the workstream branch before starting.

## Done when

- Items 1 to 5, 8 and 9 are done.
- Every new differential query passes, or is a documented difference.
- Every fix has a unit test or golden entry and a Decision Log line.
- These are unchanged, on a fresh build with `up.sh --pg --local-be`:
  - unit tests, smoke M3 and the MySQL differential pass in all 3 protocols;
  - the PG differential's existing cases are still 52/54;
  - the corpus replay is still 397/414;
  - the diff guard passes.
- The coordinator merges both branches into `fe-pg` and re-runs every suite, and the function probe on the toy stack (`~/scratch/fe-pg-toy`).

## Starting point (coordinator probe, 2026-12-04)

- **Works:** `::json`/`::jsonb` on literals, `->`, `->>`, `json(b)_build_object`, `json(b)_build_array`.
- **StarRocks names that pass through and work:** `json_each`, `json_length`, `json_keys`, `get_json_string`, `get_json_int`.
- **Fails:**
  - `#>`, `#>>` and `?` ("operator not supported");
  - `@>` on JSON (array_contains_all type error);
  - `jsonb_typeof`, `jsonb_array_length`, `jsonb_set`, `jsonb_strip_nulls`, `to_jsonb`, `jsonb_agg`, `jsonb_object_agg`, `json_extract_path_text`, `jsonb_object_keys` (no matching function);
  - `jsonb_array_elements(_text)`, `jsonb_each`, `jsonb_to_record(set)` (unknown table function);
  - `row_to_json(e)` ("column e cannot be resolved");
  - `JSON_QUERY`/`JSON_EXISTS` ("JSON FUNC EXPR").

## Results

(filled in by the coordinator after the merge)
