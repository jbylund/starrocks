#!/usr/bin/env python3
"""Propose dual-dialect SQL tester cases.

Scans test/sql/*/T/* and prints the case files that contain none of the constructs known to be MySQL- or
StarRocks-only on the wire (backticks, shell:/function:/trino:/spark:/hive:/arrow: lines, SHOW/ADMIN/SET GLOBAL/
EXPLAIN/ANALYZE/SYSTEM statements, user variables @x, sleep/failpoint helpers, [UC] markers). A hit list is only a
candidate list: confirm each case through the PG port and move the survivors into dual_dialect_cases.txt.

  scan_dual.py [--root test/sql] [--max N] [--dirs]
"""
import argparse
import pathlib
import re

BAD = [r"`", r"^\s*(shell|function|trino|spark|hive|arrow):", r"^\s*(show|admin|explain|analyze|kill|grant|revoke|alter\s+system|alter\s+user|create\s+user|create\s+(external|resource|storage|catalog|materialized)|refresh|submit|export|backup|restore|load|broker|insert\s+overwrite|set\s+global|use\s+catalog|set\s+catalog)\b",
       r"@\w+", r"\[UC\]", r"(?i)\bsleep\(", r"(?i)\bfailpoint\b", r"(?i)\bproperties\s*\(.*\"(storage|replication)", r"(?i)\bunnest\b|\bjson_|\bget_json|\barray_|\bmap_|\bbitmap|\bhll_"]
BAD_RE = [re.compile(p, re.IGNORECASE | re.MULTILINE) for p in BAD]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default=str(pathlib.Path(__file__).resolve().parents[2] / "sql"))
    ap.add_argument("--max", type=int, default=0)
    ap.add_argument("--dirs", action="store_true", help="print case directories whose T files are all clean")
    a = ap.parse_args()
    root = pathlib.Path(a.root)
    clean_dirs = []
    for d in sorted(p for p in root.iterdir() if (p / "T").is_dir()):
        files = sorted((d / "T").iterdir())
        good = [f for f in files if not any(r.search(f.read_text(errors="replace")) for r in BAD_RE)]
        if a.dirs:
            if files and len(good) == len(files):
                clean_dirs.append(f"sql/{d.name}")
        else:
            for f in good:
                print(f"sql/{d.name}/T/{f.name}")
    if a.dirs:
        print("\n".join(clean_dirs[: a.max or None]))


if __name__ == "__main__":
    main()
