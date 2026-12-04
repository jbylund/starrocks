# Recording the fe-pg client corpus

These scripts record what real clients send to a stock PostgreSQL 18, so WS4 can size the catalog work and WS5 can replay the statements against fe-pg. Output goes one directory up: `<client>.jsonl`, `ranking.md` and `seed.sql`.

## Corpus format

One JSON object per line, per client file:

```json
{"client": "psql", "id": "psql-031", "sql": "...", "params": null, "columns": [{"name": "oid", "type_oid": 26, "type_name": "oid"}], "protocol": "simple", "purpose": "psql \\d users"}
```

- `sql` is exactly what the client sent, with `$n` placeholders for extended-protocol statements. It is not normalized, except that statements are de-duplicated by text within a client. Oid literals such as `pr.prrelid = '16387'` are the oids of the seed objects on the recording server; they match no object on another server, so a replay compares column names and types, not rows.
- `params` is `null` when the statement has no parameters. Otherwise it is one example parameter set as text-format strings (`null` for SQL NULL), taken from the first execution.
- `columns` are the result columns Postgres 18 returns, taken from `PQftype`: `type_oid` is the pg_type oid and `type_name` is `pg_type.typname` (`int4`, `varchar`, `_int4`, not `integer`). Statements with no result set have `[]`.
- `protocol` is `simple` for a `statement:` log line and `extended` for an `execute` log line (Parse/Bind/Execute).
- `purpose` is the client action that caused the statement, for example `psql \d users`. A trailing `[v18 only]` means only that client variant sent it (host psql or the container psql, SQLAlchemy `psycopg` or `psycopg2`, pgJDBC `default` or `simple`).

## Clients and versions

| client | version recorded | notes |
| --- | --- | --- |
| psql | host psql 18.6 and the psql of the postgres:18 container | meta-commands from `psql_session.sql`, tab completion through a pty (`psql_tab.py`) |
| pgJDBC | 42.7.15 (latest), default and `preferQueryMode=simple` | `pgjdbc/Record.java`: `DatabaseMetaData` calls, prepared statements with parameters, `setFetchSize`, `Statement.cancel()`, transactions, batch. `getSuperTables` and `getAttributes` are not implemented by the driver. The statement `''` (pgjdbc-048) is `Connection.isValid`'s empty query; replay leaves its columns empty. Run with `PGJDBC_JAR=<jar under the scratch tree>` (the sr-dev container mounts only the scratch tree). |
| psycopg 3 | 3.3.9 (binary) | `psycopg3_run.py` |
| psycopg2 | 2.9.13 | `psycopg2_run.py` |
| SQLAlchemy | 2.0.58, with the `psycopg` and `psycopg2` drivers | `sqlalchemy_run.py`; `inspect()` calls, `MetaData.reflect`, Core and ORM selects |
| DBeaver, Metabase, Grafana | deferred | agreed with the project owner; they need the GUI tools or their APIs |
| pgx (Go) | deferred | in the WS5 matrix but outside the v1 scope for this phase |

Settings sent in the startup packet (pgJDBC's `extra_float_digits`, `client_encoding`, `DateStyle`, `application_name`) never appear as statements, so they are not in the log. pgJDBC's startup parameters are not captured either.

## Re-recording

Needs docker, host `psql`, and a Python venv at `<worktree>/.venv-fepg` with `psycopg[binary]`, `psycopg2-binary`, `sqlalchemy` and `sqlglot` (git-ignored through the main repo's `.git/info/exclude`).

```bash
python3 -m venv .venv-fepg && .venv-fepg/bin/pip install 'psycopg[binary]' psycopg2-binary 'sqlalchemy>=2' sqlglot
fe/fe-pg/src/test/resources/pg-corpus/record/run_all.sh        # SKIP_PGJDBC=1 to leave pgJDBC out
```

Ports and names: `PG_NAME` (default `fepg-ws4-pg`), `PG_PORT` (default `56401`), `PG_NET` (default `fepg-ws4-net`). Remove the container and network afterwards with `docker rm -f fepg-ws4-pg; docker network rm fepg-ws4-net`.

## How it works

1. `pg_up.sh` starts `postgres:18` with `log_statement=all`, `log_parameter_max_length=-1` and a `%m [%p]` log prefix, then loads `../seed.sql`. `log_statement=all` writes `statement: ...` for simple queries and `execute <name>: ...` plus a `DETAIL: parameters: $1 = '...'` line for extended ones. `log_min_duration_statement` is left off because it duplicates every line.
2. `lib.sh` `run_logged` runs one client and saves only the log lines it caused to `.venv-fepg/raw/<client>__<variant>.log`. Runs are separate so each statement has one client.
3. Each client script sends `SELECT 'fepg-mark:<what>'` before each action. `build_corpus.py` uses the marker as the `purpose` of the statements that follow and drops it.
4. `build_corpus.py` parses the log, de-duplicates by SQL text per client, and replays every backend's statements in order on one connection per original backend pid (so cursors, temp tables and prepared statements exist), recording `PQfname`/`PQftype` of each result. `pg_sleep(n)` is replayed as `pg_sleep(0)`.
5. `ranking.py` writes `../ranking.md` from the jsonl files, with sqlglot against the Postgres 18 catalog for relations and columns.
