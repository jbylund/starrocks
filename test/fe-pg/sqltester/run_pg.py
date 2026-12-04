#!/usr/bin/env python3
"""Run SQL tester cases through the PG port.

Usage (from anywhere):
  .venv-fepg/bin/python test/fe-pg/sqltester/run_pg.py [--cases-file FILE] [run.py options...]

It changes into test/, replaces lib.sr_sql_lib.MysqlLib with lib.pg_lib.PgLib, and executes the unmodified
test/run.py. With no -d/--dir/-l option it runs every directory listed in dual_dialect_cases.txt, one run.py
pass per directory, with --config test/fe-pg/sqltester/sr-pg.conf unless --config is given.
Cases are validated against the R files recorded on the MySQL port.
"""
import os
import pathlib
import runpy
import sys

HERE = pathlib.Path(__file__).resolve().parent
TEST_DIR = HERE.parents[1]


def read_cases(path):
    out = []
    for line in pathlib.Path(path).read_text().splitlines():
        line = line.split("#", 1)[0].strip()
        if line:
            out.append(line)
    return out


def run_once(argv):
    sys.argv = ["run.py"] + argv
    os.chdir(TEST_DIR)
    sys.path.insert(0, str(TEST_DIR))
    import lib.sr_sql_lib as sr_sql_lib
    from lib.pg_lib import PgLib

    sr_sql_lib.MysqlLib = PgLib
    try:
        runpy.run_path(str(TEST_DIR / "run.py"), run_name="__main__")
    except SystemExit as e:
        return 0 if e.code in (None, 0) else (e.code if isinstance(e.code, int) else 1)
    return 0


def main():
    args = sys.argv[1:]
    cases_file = str(HERE / "dual_dialect_cases.txt")
    if "--cases-file" in args:
        i = args.index("--cases-file")
        cases_file = args[i + 1]
        del args[i:i + 2]
    if "--config" not in args:
        args += ["--config", str(HERE / "sr-pg.conf")]
    if any(a in ("-d", "--dir", "-l", "--list") or a.startswith("--dir=") for a in args):
        return run_once(args)
    # Each run.py pass is a separate process because it initialises global state and calls sys.exit.
    import subprocess
    rc = 0
    for case in read_cases(cases_file):
        print(f"=== {case}", flush=True)
        p = subprocess.run([sys.executable, __file__, "-d", case, *args])
        rc = rc or p.returncode
    return rc


if __name__ == "__main__":
    sys.exit(main())
