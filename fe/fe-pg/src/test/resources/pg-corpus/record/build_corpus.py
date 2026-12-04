"""Turn raw Postgres log slices into <client>.jsonl corpus files.

Usage: build_corpus.py RAW_DIR OUT_DIR
Raw files are named <client>__<variant>.log (see lib.sh run_logged).

Steps: parse the log, attribute statements to the purpose set by the last
'SELECT ''fepg-mark:...''' marker, de-duplicate per client by SQL text, then replay each
backend's statements in order against the reference Postgres (one connection per original
backend pid, so cursors, temp tables and prepared statements still exist) to record the
result columns. SQL is kept exactly as the client sent it.
"""
import collections, glob, json, os, re, sys
import psycopg
from psycopg import pq

PG_PORT = os.environ.get("PG_PORT", "56401")
DSN = "host=localhost port=%s dbname=sr user=postgres password=fepg" % PG_PORT
ENTRY = re.compile(r"^\d{4}-\d\d-\d\d \d\d:\d\d:\d\d\.\d+ UTC \[(\d+)\] (\w+):  (.*)$")
MARK = re.compile(r"^SELECT 'fepg-mark:(.*)';?$")
PARAM = re.compile(r"\$(\d+) = (NULL|'(?:[^']|'')*')")
CLIENT_ORDER = ["psql", "pgjdbc", "psycopg3", "psycopg2", "sqlalchemy"]


def parse_log(path):
    """Yield dicts {pid, protocol, sql, params} in log order."""
    entries = []
    for line in open(path, encoding="utf-8"):
        line = line.rstrip("\n")
        m = ENTRY.match(line)
        if m:
            entries.append([m.group(1), m.group(2), m.group(3)])
        elif entries:
            entries[-1][2] += "\n" + (line[1:] if line.startswith("\t") else line)
    out = []
    for pid, level, msg in entries:
        if level == "LOG":
            m = re.match(r"statement: (.*)$", msg, re.S)
            if m:
                out.append({"pid": pid, "protocol": "simple", "sql": m.group(1), "params": None})
                continue
            m = re.match(r"execute ([^:]*): (.*)$", msg, re.S)
            if m:
                out.append({"pid": pid, "protocol": "extended", "sql": m.group(2), "params": None})
        elif level == "DETAIL" and out and msg.lower().startswith("parameters: ") and out[-1]["pid"] == pid:
            ps = {}
            for n, v in PARAM.findall(msg):
                ps[int(n)] = None if v == "NULL" else v[1:-1].replace("''", "'")
            out[-1]["params"] = [ps[i] for i in sorted(ps)]
    return out


def main(raw_dir, out_dir):
    files = collections.defaultdict(list)
    for p in sorted(glob.glob(os.path.join(raw_dir, "*.log"))):
        client, variant = os.path.basename(p)[:-4].split("__", 1)
        files[client].append((variant.replace("tab_", ""), p))
    for lst in files.values():  # tab-completion runs go last so the main runs name the purposes
        lst.sort(key=lambda vp: ("tab_" in vp[1], vp[0]))

    admin = psycopg.connect(DSN, autocommit=True)
    typnames = dict(admin.execute("SELECT oid::int, typname FROM pg_type").fetchall())
    unknown_types = set()
    summary = {}
    failures = []

    for client in CLIENT_ORDER:
        variants = sorted({v for v, _ in files[client]})
        corpus = collections.OrderedDict()  # sql -> record
        for variant, path in files[client]:
            purpose = "%s connection startup" % client
            conns = {}
            seen_pids = set()
            for st in parse_log(path):
                if st["pid"] not in seen_pids:  # a new backend: its first statements are startup
                    seen_pids.add(st["pid"])
                    purpose = "%s connection startup" % client
                m = MARK.match(st["sql"].strip())
                if m:
                    purpose = m.group(1)
                    continue
                sql = st["sql"]
                rec = corpus.get(sql)
                if rec is None:
                    rec = corpus[sql] = {"sql": sql, "params": st["params"], "protocol": st["protocol"],
                                         "purpose": purpose, "variants": set(), "columns": None}
                rec["variants"].add(variant)
                # replay, in order, on a connection per original backend
                conn = conns.get(st["pid"])
                if conn is None:
                    conn = conns[st["pid"]] = psycopg.connect(DSN, autocommit=True)
                    conn.execute("SET statement_timeout = 5000")
                    conn.execute("SET application_name = 'fepg-replay'")
                cols = describe(conn, sql, st["params"])
                if cols is None:
                    failures.append((client, variant, sql[:120]))
                elif rec["columns"] is None:
                    rec["columns"] = cols
            for c in conns.values():
                c.close()
        os.makedirs(out_dir, exist_ok=True)
        with open(os.path.join(out_dir, client + ".jsonl"), "w", encoding="utf-8") as f:
            for i, rec in enumerate(corpus.values(), 1):
                purpose = rec["purpose"]
                if set(rec["variants"]) != set(variants):
                    purpose += " [%s only]" % ",".join(sorted(rec["variants"]))
                cols = [{"name": n, "type_oid": o, "type_name": typnames.get(o, "unknown")}
                        for n, o in (rec["columns"] or [])]
                f.write(json.dumps({"client": client, "id": "%s-%03d" % (client, i), "sql": rec["sql"],
                                    "params": rec["params"], "columns": cols,
                                    "protocol": rec["protocol"], "purpose": purpose},
                                   ensure_ascii=False) + "\n")
        summary[client] = len(corpus)
    print("statements per client:", summary)
    print("replay failures (columns left empty): %d" % len(failures))
    for c, v, s in failures:
        print("  ", c, v, s.replace("\n", " "))


def describe(conn, sql, params):
    """Return [(name, type_oid)] for the statement, [] for no result set, None if it failed."""
    pg = conn.pgconn
    sql = re.sub(r"pg_sleep\(\s*\d+\s*\)", "pg_sleep(0)", sql)
    try:
        if params is not None:
            res = pg.exec_params(sql.encode(), [None if p is None else p.encode() for p in params])
        else:
            res = pg.exec_params(sql.encode(), [])
        if res.status == pq.ExecStatus.FATAL_ERROR and b"cannot insert multiple commands" in (res.error_message or b""):
            res = pg.exec_(sql.encode())
            last = res
            while True:
                nxt = pg.get_result()
                if nxt is None:
                    break
                last = nxt
            res = last
        if res.status == pq.ExecStatus.COPY_OUT:
            while True:
                n, _ = pg.get_copy_data(False)
                if n < 0:
                    break
            res = pg.get_result()
        if res.status == pq.ExecStatus.TUPLES_OK:
            return [(res.fname(i).decode(), res.ftype(i)) for i in range(res.nfields)]
        if res.status in (pq.ExecStatus.COMMAND_OK, pq.ExecStatus.COPY_IN):
            return []
        # error: leave any open transaction
        if conn.pgconn.transaction_status != pq.TransactionStatus.IDLE:
            pg.exec_(b"ROLLBACK")
        return None
    except Exception as e:  # noqa: BLE001 - report and continue
        print("describe error:", e, sql[:80])
        return None


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
