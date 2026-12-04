# Round: PostgreSQL JSON functions

Status: done, 2026-12-04 (items 1 to 5, 8 and 9 done; 6 and 7 not done).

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
- **A typed record from a JSON-bearing VARCHAR column** (`dim_bag`). kdb does not read fields one path at a time: it parses once and casts the whole document to the declared schema, `CAST(parse_json(dim_bag) AS STRUCT<...>)`, then reads struct fields. Numbers often arrive as JSON strings ("69.97").
- **Nested arrays** read as `ARRAY<JSON>` and mapped per element (`array_map` building `named_struct`s), and sub-objects read as structs.
- **Keys that need quoting** in a StarRocks JSON path: spaces, quotes, dots (`"Campaign Name"`, `"Recipient's Email"`). StarRocks `json_query` accepts only `$."quoted key"`, not bracket notation, and an embedded `'` must be doubled inside the SQL literal.

The PG form that expresses the same thing directly is `jsonb_to_record(col::jsonb) AS t(a int, b text, ...)`, and `jsonb_to_recordset` for arrays. Translated to one struct cast, it parses each document once, where a list of `->>` reads may parse it once per key. So it is both the simpler query to write and the cheaper one to run, and it is item 1.

## Priority

Items are ordered by how often an analytics read uses them, then by cost.

| # | Feature | PG forms | Owner | Cost |
|---|---|---|---|---|
| 1 | JSON to typed records | `json(b)_to_record(j) AS t(a int, b text, ...)` and `json(b)_to_recordset(j) AS t(...)`, in FROM and as `CROSS JOIN LATERAL` over an outer column (`t.dim_bag::jsonb`, `t.body -> 'items'`). Translate to a single `CAST(<json> AS STRUCT<...>)`, or `ARRAY<STRUCT<...>>` plus `unnest`, not one path read per column. See "Struct cast" below for what StarRocks does and does not accept. | WS3 | medium |
| 2 | Typed path reads | `text_col::json`/`::jsonb` (on a column, not only a literal); `->` and `->>` with a key or an integer index (negative too); `#>` and `#>>` with a path array; `json(b)_extract_path(_text)`; keys with spaces, quotes, dots and non-ASCII; `(j ->> 'k')::numeric/int/bigint/bool/date/timestamp`; `->>` of a JSON string gives the unquoted text, of a JSON null gives SQL NULL | WS3 | small to medium |
| 3 | Array expansion | `json(b)_array_elements(_text)` in FROM, including `CROSS JOIN LATERAL json(b)_array_elements(t.col -> 'items') AS e` (outer column) and `WITH ORDINALITY`; in the select list; `json(b)_array_length` | WS3 | medium |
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

## Struct cast (coordinator probe on the toy stack, 2026-12-04)

Facts about `CAST(json AS STRUCT<...>)` on this branch's FE and BE, for item 1:
- **Works:** `STRUCT<a INT, b STRING>` and `ARRAY<STRUCT<id INT, name STRING>>`. A missing key gives NULL. A JSON string `"2"` cast to INT gives 2. Backquoted field names with spaces work.
- **Keys match by exact case:** `{"A":1}` as `STRUCT<a INT>` gives `a` NULL. PG's `jsonb_to_record` also matches keys exactly, so this is the right behaviour.
- **DECIMAL fields are refused** ("Not support cast JSON to STRUCT{a DECIMAL64(10, 2)}"). Read such a field as STRING (or DOUBLE) inside the struct and cast it outside, and check DATE, TIMESTAMP and BOOLEAN the same way.
- **To check:**
  - duplicate keys (PG `jsonb` keeps the last);
  - a nested `STRUCT` or `ARRAY` column type in the definition list (`t(items jsonb)` must stay JSON);
  - a JSON number cast to a `text` column;
  - a JSON `null` against a missing key;
  - a non-object input (PG raises an error for a scalar, and returns NULL for SQL NULL).

**Efficiency check:** for a query that reads 10 fields of one VARCHAR JSON column through item 1, EXPLAIN must show `parse_json` once. Compare it with the same query written as ten `->>` reads, and record both plans in the Decision Log. If the `->>` form parses ten times, say so in the user docs and recommend the record form.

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
- **Seed rows for item 1.** Shaped like kdb's `dim_bag`: a VARCHAR of JSON with mixed-case keys, numbers as strings and a nested array of objects.
- **Queries.** One or more per form in items 1 to 5 and 9, each with ORDER BY. The comparison parses JSON values on both sides.
- **Item 6.** Add golden entries.
- **Item 8.** Add a psycopg 3 regression to the client smoke tests.

## Work split

- **WS3** (branch `fe-pg-ws3-dialect`): items 1 to 7 and 9, plus the test data and differential cases. Ship items 1 to 3 first, as a commit of their own, with item 1 first.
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

Merged into `fe-pg` as e4756325439 (WS2) and c66234ba04a (WS3). The checks below ran on the merged build.

| Item | Result |
|---|---|
| 1 | Done. `json(b)_to_record(set)` becomes one `CAST(... AS STRUCT<...>)`, or `ARRAY<STRUCT>` plus unnest: a derived table for a literal argument, a lateral unnest for one that reads outer columns. DECIMAL, DATE and TIMESTAMP fields are read as STRING inside the struct and cast outside. |
| 2 | Done: `->`, `->>`, `#>`, `#>>`, `json(b)_extract_path(_text)`, `col::jsonb`, and keys with spaces, dots, `'` and non-ASCII. Not supported: a key containing `"` (the BE refuses it), and a non-constant path. |
| 3 | Done: `json(b)_array_elements(_text)` (FROM, lateral, WITH ORDINALITY, select list) and `json(b)_array_length`. |
| 4 | Done: `json(b)_each(_text)`, `json(b)_object_keys`, `json(b)_typeof`, `?`, `?\|`, `?&`, `@>`, `<@`. `@>` on nested objects is not PG's recursive containment. |
| 5 | Done: `to_json(b)` of a scalar, `json(b)_agg`, `json(b)_object_agg`. `row_to_json` is not done. |
| 6, 7 | Not done (stretch). The SQL/JSON items move to the PG 18 round. Correction: `JSON_VALUE`, `JSON_QUERY` and `JSON_EXISTS` are PG 17, not 16. |
| 8 | Done (WS2). `json[]` text arrays are proper PG array text. JSON results are described as `json` (114) for both `::json` and `::jsonb`. |
| 9 | Done. `date - date` is an integer. |

**Parse once.** Ten `->>` reads of a VARCHAR column share one `cast(... AS JSON)` (the optimizer hoists it) and do ten lookups; the record form does one cast and no lookups. Neither form parses more than once in a single SELECT. The difference between them has not been measured.

**Differences from PG, documented in the user docs.** Each returns a value or NULL where PG returns something else or raises an error:
- a duplicate key keeps the first value (PG keeps the last);
- a non-object input, or a value that does not fit the column type, is NULL in a record (PG raises an error);
- a non-array input gives no rows (PG raises an error);
- `->` of a JSON null is SQL NULL;
- an index read of a scalar document returns the scalar.

| Check | Before | After |
|---|---|---|
| PG differential | 52/54 | 113/115: all 61 new JSON cases pass against Postgres 14; the same 2 old failures remain |
| fe-pg unit tests | 239 | 241, 0 failures |
| Smoke M3 | 30/30 | 31/31 (adds the psycopg 3 `json[]` regression) |
| MySQL differential (simple, extended, binary) | 59/59 each | 59/59 each |
| Corpus replay | 397/414 | 397/414 |
| Diff guard | ok | ok |
| Function probe on the toy stack (`~/scratch/fe-pg-toy`) | 30 of 70 forms work, 4 of 24 JSON | 49 of 70, 20 of 24 JSON (left: `jsonb_set`, `jsonb_strip_nulls`, `jsonb_populate_recordset`, `row_to_json`) |
