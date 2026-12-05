---
sidebar_position: 90
displayed_sidebar: docs
description: "How to deploy and configure fe-pg, the PostgreSQL wire-protocol frontend that runs as an FE observer node."
keywords: ['postgresql', 'pg', 'fe-pg', 'observer', 'psql']
---

# fe-pg: PostgreSQL protocol frontend

fe-pg lets PostgreSQL clients such as `psql`, pgJDBC, psycopg and SQLAlchemy connect to StarRocks. It is a module of the FE (`fe-pg`) that adds a PostgreSQL wire-protocol listener, a PostgreSQL SQL dialect and a `pg_catalog` layer. PostgreSQL statements are compiled to the StarRocks AST and run through the normal analyzer, optimizer and scheduler, so PostgreSQL sessions share the audit log, query metrics and connection limits with MySQL sessions.

The fe-pg jar ships with every FE, but only a node started with the PG main class opens the PostgreSQL port. That node keeps serving the MySQL protocol on `query_port`.

## Deploy a PostgreSQL node

Run the PG node as an observer, so PostgreSQL load never affects leader election. A follower also works.

1. On any MySQL session to the leader, add the node. `edit_log_port` is the FE's edit log port.

   ```sql
   ALTER SYSTEM ADD OBSERVER "<observer_host>:<edit_log_port>";
   ```

2. Optionally create `conf/pg.conf` on the new node. See [Configuration](#configuration). Without the file, every key has its default.

3. Start the node with the PG main class and point it at the leader:

   ```bash
   STARROCKS_FE_MAIN_CLASS=com.starrocks.pg.StarRocksFE bin/start_fe.sh --helper "<leader_host>:<edit_log_port>" --daemon
   ```

   The PG main class accepts the same options as the default main class. `bin/stop_fe.sh` stops the node as usual.

4. Check that the node joined, and connect:

   ```sql
   SHOW FRONTENDS;
   ```

   ```bash
   psql -h <observer_host> -p 5432 -U <starrocks_user>
   ```

Every other FE runs the same build with the default main class, because the leader parses statements that PG sessions forward to it. The PG listener starts only after the FE is ready, that is, after it has replayed the journal. If the listener cannot start, for example because the port is in use, the FE logs an error and keeps serving MySQL.

## Configuration

fe-pg reads `conf/pg.conf` in `$STARROCKS_HOME`. The format is `key = value` per line, like `fe.conf`. A missing file means all defaults. `fe.conf` is not used for these keys. The effective configuration is written to `fe.out` and to the FE log at startup.

| Key | Default | Description |
| --- | --- | --- |
| `pg_port` | `5432` | Port of the PostgreSQL listener. `-1` disables the listener. |
| `pg_require_tls` | `true` | Refuse cleartext password authentication on connections that are not encrypted with TLS. |
| `pg_ssl_cert` | unset | PEM certificate file for TLS. When `pg_ssl_cert` and `pg_ssl_key` are unset, fe-pg reuses the FE SSL keystore. |
| `pg_ssl_key` | unset | PEM private key file for TLS. |
| `pg_io_threads` | `4` | Number of I/O worker threads of the listener. |
| `pg_server_version` | `18.4` | Version string reported to clients as `server_version`. |
| `pg_portal_buffer_bytes` | `67108864` (64 MiB) | Maximum size of the result buffer of one portal when a client fetches in chunks. |
| `pg_max_statement_bytes` | `16777216` (16 MiB) | Maximum size of one statement. |
| `pg_catalog_cache_ttl_ms` | `5000` | How long a session caches `pg_catalog` listings, in milliseconds. |
| `pg_catalog_max_rows` | `100000` | Maximum rows returned for one `pg_catalog` relation. |

Authentication uses a cleartext password check against StarRocks users, so use TLS. Connection limits are the FE-wide limits and count MySQL and PostgreSQL sessions together.

## Metrics

The node exposes these metrics on the FE `/metrics` endpoint, next to the stock FE metrics:

| Metric | Type | Description |
| --- | --- | --- |
| `pg_connections_current` | gauge | PostgreSQL connections that are open now. |
| `pg_connections_total` | counter | PostgreSQL connections accepted since start. |
| `pg_startup_failures_total` | counter | Connections that failed before the session started, for example a failed TLS handshake or login. |
| `pg_auth_failures_total` | counter | PostgreSQL logins that were refused. |
| `pg_protocol_errors_total` | counter | Messages that broke the PostgreSQL protocol, so the connection was closed. |
| `pg_cancel_requests_total` | counter | PostgreSQL cancel requests received. |
| `pg_adapter_rows_total` | counter | Result rows re-encoded from the internal MySQL text format to PostgreSQL messages. |
| `pg_catalog_truncations_total` | counter | `pg_catalog` relations cut off at `pg_catalog_max_rows` rows. A rising value means clients see incomplete catalog listings. |

PostgreSQL queries also count in the stock query metrics and the audit log.

## JSON functions

fe-pg translates the PostgreSQL JSON operators and functions to the StarRocks `JSON` type. `json` and `jsonb` both map to `JSON`.

- Supported: `->` and `->>` with a constant key or integer index (negative indexes count from the end), `#>` and `#>>` with a constant path, `json(b)_extract_path(_text)`, `?`, `?|`, `?&`, `@>`, `<@`, `json(b)_array_elements(_text)` (with `WITH ORDINALITY`), `json(b)_array_length`, `json(b)_each(_text)`, `json(b)_object_keys`, `json(b)_typeof`, `json(b)_to_record` and `json(b)_to_recordset` with a column definition list, `to_json(b)` of a scalar, `json(b)_build_array`, `json(b)_agg` and `json(b)_object_agg`. Also, `date - date` returns an integer number of days.
- `json(b)_to_record` and `json(b)_to_recordset` become one `CAST(<json> AS STRUCT<...>)`, so the document is parsed once however many fields you read. Prefer them to many `->>` reads of the same document. `DECIMAL`, `DATE` and `TIMESTAMP` fields are read as text and cast after the struct.
- Differences from PostgreSQL:
  - A key that contains a double quote is not supported in a path.
  - A JSON `null` read with `->` is a SQL `NULL`, and `json(b)_typeof` of it is `NULL`. `->>` is the same as in PostgreSQL.
  - A scalar document read with an index (`'5'::jsonb -> 0`) returns the scalar, where PostgreSQL returns `NULL`.
  - Records, `json(b)_array_elements` and `json(b)_each` of the wrong kind of document (a scalar for a record, a non-array for elements) return `NULL` or no rows, where PostgreSQL raises an error. A field that cannot be converted to the column type is `NULL`.
  - Keys match by exact case. When a key appears twice in a document, the first value wins, where PostgreSQL keeps the last.
  - `json(b)_typeof` reads a JSON string whose text is `null`, `true` or a number as that type.
  - `@>` and `<@` on JSON match top-level keys and arrays; an object nested inside an object must be equal, not a subset.
  - A path and a key list for `#>`, `?|` and `?&` must be constants. `jsonb_set`, `jsonb_insert`, `jsonb_strip_nulls`, `jsonb || jsonb`, `jsonb - key`, `#-`, `JSON_VALUE`, `JSON_QUERY` and `JSON_EXISTS` are not supported.
  - SQL/JSON (PostgreSQL 16 and 17): `JSON_OBJECT`, `JSON_ARRAY`, `JSON_OBJECTAGG`, `JSON_ARRAYAGG` (`NULL` or `ABSENT ON NULL`, `RETURNING json`, `jsonb`, `text`), `IS [NOT] JSON [VALUE | OBJECT | ARRAY | SCALAR]`, `JSON_EXISTS`, `JSON_VALUE` and `JSON_QUERY`. Paths support `$`, member names, non-negative subscripts and `[*]`; filters, `last`, ranges, methods, `PASSING` variables, `WITH UNIQUE KEYS`, `ERROR ON EMPTY` and `ERROR ON ERROR`, `JSON_TABLE`, and `JSON_QUERY` with `CONDITIONAL WRAPPER` are refused. `lax` and `strict` paths translate the same, so `lax` does not unwrap arrays. A string value that looks like a JSON object or array is embedded as JSON by `JSON_OBJECT`. `IS JSON` of a text that starts with a brace or bracket needs the text to parse; `IS JSON` of a `json` column reads its text.
  - Also mapped from PostgreSQL 16 to 18: `any_value`, `random(min, max)`, `to_bin` and `to_oct` (non-negative values), `array_reverse`, `array_sort` (without direction options), `casefold` (as `lower`). `uuidv7` and `uuid_extract_timestamp` are not supported.
  - `SELECT *` next to a lateral record, and `json(b)_each` in a select list, are not supported.

## Limitations in this version

- Transactions: `BEGIN`, `START TRANSACTION`, `COMMIT` and `ROLLBACK` are accepted as no-ops and return a notice. StarRocks transaction behavior applies.
- `numeric` without a precision maps to `DECIMAL(38, 9)`.
- `timestamptz` maps to `DATETIME` after conversion to the session `TimeZone`. Values lose their offset.
- Division by zero does not raise the PostgreSQL error `22012`, because that needs a change in the BE.
- Authentication is cleartext password, over TLS. MD5 and SCRAM-SHA-256 are not supported, because StarRocks does not store compatible password hashes.
- Arrays of scalar types are returned as PostgreSQL arrays in text format. Arrays in binary format are not supported, and arrays of `MAP` or `STRUCT` are returned as text.
- Cursors move forward only. `SCROLL` and backward `FETCH` or `MOVE` are not supported.
- Not supported: `uuid`, `bytea`, ranges and user-defined types; `INSERT ... RETURNING`, temporary tables, `LEFT JOIN LATERAL`, `COPY`, `LISTEN` and `NOTIFY`, logical replication, stored procedures and triggers.
- Unqualified names resolve against the current database and `pg_catalog` only. A `search_path` with more than one user schema is not supported.
