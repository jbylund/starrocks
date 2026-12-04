"""Rank the pg_catalog / information_schema relations, columns, functions, casts and settings
that the corpus uses, by how many clients need each one.

Usage: ranking.py CORPUS_DIR > ranking.md

Relations and columns are resolved with sqlglot (scope-aware, using the real Postgres 14 catalog
as schema); statements sqlglot cannot parse fall back to a regex pass for relations and
alias.column references. Functions and casts are matched by regex on the SQL with string
literals blanked. Settings come from SHOW/SET/current_setting/set_config. All are heuristics:
check a surprising number against the corpus before relying on it.
"""
import collections, glob, json, os, re, sys
import psycopg
import sqlglot
from sqlglot import exp
from sqlglot.optimizer.qualify import qualify
from sqlglot.optimizer.scope import traverse_scope

DSN = "host=localhost port=%s dbname=sr user=postgres password=fepg" % os.environ.get("PG_PORT", "56401")
CLIENTS = ["psql", "pgjdbc", "psycopg3", "psycopg2", "sqlalchemy"]
CATALOG_FUNC_PREFIX = ("pg_", "has_", "current_", "format_type", "obj_description", "col_description",
                       "shobj_description", "version", "set_config", "quote_ident", "to_regclass",
                       "txid_", "inet_", "session_user", "user", "array_to_string", "pg_")


def blank_strings(sql):
    sql = re.sub(r"--[^\n]*", " ", sql)
    sql = re.sub(r"E?'(?:[^']|'')*'", "''", sql)
    return sql


def load_corpus(d):
    corpus = {}
    for c in CLIENTS:
        p = os.path.join(d, c + ".jsonl")
        if os.path.exists(p):
            corpus[c] = [json.loads(l) for l in open(p, encoding="utf-8")]
    return corpus


def main(d):
    corpus = load_corpus(d)
    pg = psycopg.connect(DSN, autocommit=True)
    rel_cols = collections.defaultdict(list)  # 'pg_class' -> [cols], 'information_schema.columns' -> ...
    for sch, rel, col in pg.execute(
            "SELECT n.nspname, c.relname, a.attname FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace "
            "JOIN pg_attribute a ON a.attrelid=c.oid AND a.attnum>0 AND NOT a.attisdropped "
            "WHERE n.nspname IN ('pg_catalog','information_schema') AND c.relkind IN ('r','v') ORDER BY 1,2,a.attnum"):
        rel_cols[rel if sch == "pg_catalog" else "information_schema." + rel].append(col)
    procs = {r[0] for r in pg.execute("SELECT DISTINCT proname FROM pg_proc")}
    schema = {"pg_catalog": {r: {c: "TEXT" for c in cs} for r, cs in rel_cols.items() if "." not in r},
              "information_schema": {r.split(".")[1]: {c: "TEXT" for c in cs}
                                     for r, cs in rel_cols.items() if "." in r}}

    use = {k: collections.defaultdict(lambda: {"clients": set(), "stmts": set()})
           for k in ("relation", "column", "function", "cast", "setting", "construct")}
    stmts_per_client = {}
    parse_fail = collections.Counter()

    def hit(kind, key, client, sid):
        u = use[kind][key]
        u["clients"].add(client)
        u["stmts"].add(sid)

    for client, recs in corpus.items():
        stmts_per_client[client] = {"statements": len(recs), "catalog_statements": 0}
        for r in recs:
            sql, sid = r["sql"], r["id"]
            clean = blank_strings(sql)
            is_catalog = False
            # relations and columns
            rels_found = set()
            try:
                tree = sqlglot.parse_one(sql, read="postgres")
                q = qualify(tree.copy(), schema=schema, dialect="postgres", validate_qualify_columns=False,
                            identify=False, quote_identifiers=False)
                for scope in traverse_scope(q):
                    for src in scope.sources.values():
                        if isinstance(src, exp.Table) and src.name and (src.db in ("pg_catalog", "information_schema")
                                                           or (not src.db and src.name in rel_cols)):
                            name = src.name if src.db != "information_schema" else "information_schema." + src.name
                            rels_found.add(name)
                    for col in scope.columns:
                        src = scope.sources.get(col.table)
                        if isinstance(src, exp.Table):
                            name = src.name if src.db != "information_schema" else "information_schema." + src.name
                            if name and name in rel_cols and col.name in rel_cols[name]:
                                hit("column", name + "." + col.name, client, sid)
            except Exception:  # noqa: BLE001
                parse_fail[client] += 1
                for m in re.finditer(r"\b(?:pg_catalog\.)?(pg_[a-z_0-9]+)\b(?!\s*\()", clean):
                    if m.group(1) in rel_cols:
                        rels_found.add(m.group(1))
                for m in re.finditer(r"\binformation_schema\.(\w+)", clean):
                    rels_found.add("information_schema." + m.group(1))
                aliases = {}
                for m in re.finditer(r"(?:FROM|JOIN|,)\s*(?:pg_catalog\.)?(pg_[a-z_0-9]+|information_schema\.\w+)\s+(?:AS\s+)?(\w+)", clean, re.I):
                    aliases[m.group(2)] = m.group(1)
                for m in re.finditer(r"\b(\w+)\.(\w+)\b", clean):
                    rel = aliases.get(m.group(1))
                    if rel in rel_cols and m.group(2) in rel_cols[rel]:
                        hit("column", rel + "." + m.group(2), client, sid)
            for rel in rels_found:
                hit("relation", rel, client, sid)
                is_catalog = True
            # functions
            for m in re.finditer(r"\b(?:pg_catalog\.)?([a-z_][a-z_0-9]*)\s*\(", clean, re.I):
                n = m.group(1).lower()
                if n in procs:
                    hit("function", n, client, sid)
                    if n.startswith(CATALOG_FUNC_PREFIX):
                        is_catalog = True
            # casts
            for m in re.finditer(r"::\s*(?:pg_catalog\.)?(\"?[a-z_][a-z_0-9]*\"?)(\[\])?", clean, re.I):
                hit("cast", "::" + m.group(1).lower().strip() + (m.group(2) or ""), client, sid)
            for m in re.finditer(r"\bCAST\s*\(.*?\bAS\s+(?:pg_catalog\.)?([a-z_][a-z_0-9]*)", clean, re.I | re.S):
                hit("cast", "::" + m.group(1).lower(), client, sid)
            # settings
            for m in re.finditer(r"current_setting\s*\(\s*'([^']+)'", sql, re.I):
                hit("setting", m.group(1).lower() + " (current_setting)", client, sid)
            for m in re.finditer(r"set_config\s*\(\s*'([^']+)'", sql, re.I):
                hit("setting", m.group(1).lower() + " (set_config)", client, sid)
            m = re.match(r"\s*SHOW\s+([a-z_][a-z_0-9. ]*?)\s*;?\s*$", sql, re.I)
            if m:
                hit("setting", m.group(1).lower() + " (SHOW)", client, sid)
            m = re.match(r"\s*SET\s+(?:SESSION\s+|LOCAL\s+)?(\w+)\s*(?:=|TO)", sql, re.I)
            if m:
                hit("setting", m.group(1).lower() + " (SET)", client, sid)
            if re.match(r"\s*SET\s+(SESSION\s+CHARACTERISTICS|TRANSACTION)", sql, re.I):
                hit("setting", "transaction characteristics (SET)", client, sid)
            if re.search(r"\bpg_settings\b", clean):
                hit("setting", "pg_settings relation", client, sid)
            # constructs worth knowing for the dialect translator
            for label, pat in (
                    ("OPERATOR(pg_catalog.x) syntax", r"OPERATOR\s*\(\s*pg_catalog\."),
                    ("regex match operators ~ / !~ / ~*", r"\s!?~\*?\s"),
                    ("= ANY(array) / <> ALL(array)", r"(=|<>|!=)\s*(ANY|ALL)\s*\("),
                    ("ARRAY(subquery)", r"\bARRAY\s*\(\s*SELECT"),
                    ("ARRAY[...] literal", r"\bARRAY\s*\["),
                    ("array subscript x[n]", r"\w\[\s*\d+\s*\]"),
                    ("correlated scalar subquery in select list", r"\(\s*SELECT\b"),
                    ("LATERAL / generate_series in FROM", r"\bLATERAL\b|FROM\s+generate_series|FROM\s+unnest|\bunnest\s*\("),
                    ("WITH (CTE)", r"^\s*WITH\b"),
                    ("COLLATE pg_catalog.default", r"COLLATE\s+pg_catalog"),
                    ("UNION ALL", r"\bUNION\s+ALL\b"),
                    ("E'' escape string", None),
                    ("$n parameter placeholders", r"\$\d+"),
                    ("DECLARE/FETCH/CLOSE cursor", r"^\s*(DECLARE|FETCH|CLOSE)\b"),
                    ("BEGIN/COMMIT/ROLLBACK", r"^\s*(BEGIN|COMMIT|ROLLBACK|START TRANSACTION)\b"),
                    ("COPY", r"^\s*COPY\b"),
                    ("DEALLOCATE/DISCARD", r"^\s*(DEALLOCATE|DISCARD)\b"),
                    ("LIMIT/OFFSET", r"\bLIMIT\b"),
                    ("ORDER BY 1,2 (ordinal)", r"ORDER\s+BY\s+\d")):
                if label == "E'' escape string":
                    if re.search(r"\bE'", sql):
                        hit("construct", label, client, sid)
                elif re.search(pat, sql if label.startswith("regex") or "OPERATOR" in label else clean, re.I | re.S):
                    hit("construct", label, client, sid)
            if is_catalog:
                stmts_per_client[client]["catalog_statements"] += 1

    # answers for the open questions
    relkind_m = {c: sum(1 for r in recs if re.search(r"relkind[^;]{0,120}'m'", r["sql"]) or re.search(r"relkind\s*=\s*'m'", r["sql"]))
                 for c, recs in corpus.items()}
    pg_class_unfiltered = collections.Counter()
    pg_class_total = collections.Counter()
    for c, recs in corpus.items():
        for r in recs:
            if re.search(r"\bpg_class\b", r["sql"]):
                pg_class_total[c] += 1
                if not re.search(r"(relname|oid|nspname|relnamespace)\s*(=|~|LIKE|OPERATOR|IN)\s*\(?\s*('|\$|E')|\boid\s*=\s*\d", r["sql"], re.I):
                    pg_class_unfiltered[c] += 1

    out = []
    w = out.append
    n_clients = len(corpus)

    def ranked(kind):
        rows = [(k, sorted(v["clients"], key=CLIENTS.index), len(v["stmts"])) for k, v in use[kind].items()]
        rows.sort(key=lambda r: (-len(r[1]), -r[2], r[0]))
        return rows

    w("# Client corpus ranking\n")
    w("Generated by `record/ranking.py` from the `*.jsonl` files in this directory. Do not edit by hand; re-run the recording scripts instead.\n")
    w("Clients in this corpus: " + ", ".join("%s (%d statements)" % (c, stmts_per_client[c]["statements"]) for c in corpus)
      + ". pgJDBC, DBeaver, Metabase, Grafana and pgx are not recorded yet (see `record/README.md`), so counts are out of %d clients." % n_clients)
    w("\nRank = number of clients that need the item, then number of distinct statements. `stmts` counts distinct corpus statements. Heuristic: relations and columns come from a sqlglot parse against the Postgres 14 catalog (%s statements fell back to regex), functions and casts from regex." %
      ", ".join("%s %d" % (c, n) for c, n in parse_fail.items()) if parse_fail else "")
    w("\n## Statements per client\n")
    w("| client | distinct statements | statements touching the catalog |")
    w("| --- | ---: | ---: |")
    for c in corpus:
        w("| %s | %d | %d |" % (c, stmts_per_client[c]["statements"], stmts_per_client[c]["catalog_statements"]))

    combined = []
    for kind in ("relation", "column", "function", "cast", "setting"):
        for k, cl, ns in ranked(kind):
            if kind == "function" and not k.startswith(CATALOG_FUNC_PREFIX):
                continue
            combined.append((kind, k, cl, ns))
    combined.sort(key=lambda r: (-len(r[2]), -r[3], r[0], r[1]))
    w("\n## Top 40 across all kinds\n")
    w("Catalog and session functions only; general SQL functions are in their own section.\n")
    w("| # | kind | item | clients | stmts |")
    w("| ---: | --- | --- | --- | ---: |")
    for i, (kind, k, cl, ns) in enumerate(combined[:40], 1):
        w("| %d | %s | `%s` | %d: %s | %d |" % (i, kind, k, len(cl), ", ".join(cl), ns))

    def table(title, kind, note="", skip=None):
        w("\n## %s\n" % title)
        if note:
            w(note + "\n")
        w("| item | clients | stmts |")
        w("| --- | --- | ---: |")
        for k, cl, ns in ranked(kind):
            if skip and skip(k):
                continue
            w("| `%s` | %d: %s | %d |" % (k, len(cl), ", ".join(cl), ns))

    table("Relations", "relation", "`pg_catalog` relations by bare name, `information_schema` relations with the schema prefix.")
    w("\n## Columns by relation\n")
    w("Each column appears once per relation, ranked by clients then statements. Columns the corpus never reads are omitted.\n")
    by_rel = collections.defaultdict(list)
    for k, cl, ns in ranked("column"):
        rel, col = k.rsplit(".", 1)
        by_rel[rel].append((col, cl, ns))
    rel_order = [k for k, _, _ in ranked("relation")]
    for rel in rel_order:
        if rel not in by_rel:
            continue
        w("\n### `%s`\n" % rel)
        w("| column | clients | stmts |")
        w("| --- | --- | ---: |")
        for col, cl, ns in by_rel[rel]:
            w("| `%s` | %d: %s | %d |" % (col, len(cl), ", ".join(cl), ns))
    table("Catalog and session functions", "function",
          "Functions that exist in `pg_proc` and look catalog or session related (name prefixes `pg_`, `has_`, `current_`, plus `format_type`, `obj_description`, `col_description`, `version`, `set_config`, `quote_ident`, ...).",
          skip=lambda k: not k.startswith(CATALOG_FUNC_PREFIX))
    table("General SQL functions", "function",
          "Other functions found in `pg_proc`. WS3 maps most of these to StarRocks functions or rewrites them.",
          skip=lambda k: k.startswith(CATALOG_FUNC_PREFIX))
    table("Casts", "cast", "`::type` and `CAST(x AS type)`, with `pg_catalog.` stripped. The `reg*` casts and `::oid`, `::\"char\"`, `::name` need catalog support in WS3/WS4.")
    table("Settings", "setting", "Names read or written through `SHOW`, `SET`, `current_setting()` and `set_config()`. Startup parameters sent in the startup packet (for example pgJDBC's `extra_float_digits`) are not in the statement log.")
    table("SQL constructs worth knowing", "construct", "For the WS3 translator; not catalog objects.")

    w("\n## Evidence for the open questions\n")
    w("- Statements that test `relkind` against `'m'` (materialized views), per client: " +
      ", ".join("%s %d" % (c, n) for c, n in relkind_m.items()) + ".")
    w("- `pg_class` statements with no `relname`/`oid`/`nspname`/`relnamespace` predicate (a full listing; cannot be hinted), out of all `pg_class` statements, per client: " +
      ", ".join("%s %d of %d" % (c, pg_class_unfiltered[c], pg_class_total[c]) for c in corpus) + ".")
    print("\n".join(out))


if __name__ == "__main__":
    main(sys.argv[1])
