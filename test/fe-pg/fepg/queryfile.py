"""Parser for the annotated .sql query lists used by the differential runners."""
import re
from dataclasses import dataclass, field


@dataclass
class Query:
    name: str
    sql: str
    ordered: bool = False
    expect_error: bool = False
    needs: str = "M1"
    tags: dict = field(default_factory=dict)


def parse(path):
    queries, meta, buf = [], {}, []
    for raw in open(path, encoding="utf-8"):
        line = raw.rstrip("\n")
        if not buf and line.startswith("--"):
            m = re.match(r"--\s*(\w+)\s*(?::\s*(.*))?$", line)
            if m and m.group(1) in ("name", "ordered", "expect_error", "needs", "pgonly"):
                meta[m.group(1)] = m.group(2) if m.group(2) is not None else True
            continue
        if not buf and not line.strip():
            continue
        buf.append(line)
        if line.rstrip().endswith(";"):
            sql = "\n".join(buf).rstrip().rstrip(";").strip()
            if "name" not in meta:
                raise ValueError(f"{path}: statement without '-- name:' : {sql[:60]}")
            queries.append(Query(meta["name"].strip(), sql, bool(meta.get("ordered")), bool(meta.get("expect_error")),
                                 str(meta.get("needs", "M1")).strip()))
            meta, buf = {}, []
    if buf:
        raise ValueError(f"{path}: unterminated statement: {buf[0][:60]}")
    return queries
