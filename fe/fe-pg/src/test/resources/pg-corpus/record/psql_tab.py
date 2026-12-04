"""Drive host psql through a pty and press TAB so libreadline/libedit completion queries run."""
import os, pty, select, subprocess, sys, time

DBG = []

def main():
    env = dict(os.environ, PGPASSWORD="fepg", TERM="xterm", PAGER="cat")
    port = os.environ.get("PG_PORT", "56401")
    master, slave = pty.openpty()
    p = subprocess.Popen(["psql", "-X", "-h", "localhost", "-p", port, "-U", "postgres", "-d", "sr"],
                         stdin=slave, stdout=slave, stderr=slave, env=env, close_fds=True)
    def drain(t=0.6):
        end = time.time() + t
        while time.time() < end:
            r, _, _ = select.select([master], [], [], 0.1)
            if r:
                DBG.append(os.read(master, 65536))
    def send(s, wait=0.8):
        os.write(master, s.encode()); drain(wait)
    drain(1.5)
    def tab(mark, text, tabs="\t"):
        send("SELECT 'fepg-mark:psql tab: %s';\n" % mark)
        send(text + tabs)
        send("\x15")  # ctrl-u clears the line
    tab("table names after FROM", "SELECT * FROM us")
    tab("table names after FROM, list all", "SELECT * FROM ", "\t\t")
    tab("column names", "SELECT * FROM users WHERE na")
    tab("schema-qualified table names", "SELECT * FROM sales.or")
    tab("schema names", "SELECT * FROM sal")
    tab("backslash-d table names", "\\d us")
    tab("SET variable names", "SET search_p")
    tab("function names", "SELECT current_sch")
    tab("type names", "CREATE TABLE x (a timest")
    tab("ALTER TABLE column names", "ALTER TABLE users DROP COLUMN em")
    tab("view names", "SELECT * FROM paid_")
    tab("database names", "\\c s")
    send("\\q\n", 1.0)
    try:
        p.wait(timeout=5)
    except subprocess.TimeoutExpired:
        p.kill()

main()
if os.environ.get("TAB_DEBUG"): print(b"".join(DBG).decode(errors="replace")[:3000])
