// pgJDBC smoke checks. Usage: java -cp postgresql.jar Smoke.java host port user password dbname
// Prints one line per check: "CHECK <name> PASS|FAIL <message>". Exit code is always 0 so that the
// pytest wrapper reports each check separately.
import java.sql.*;
import java.util.Properties;
import java.util.concurrent.*;

public class Smoke {
    interface Check { void run(Connection c) throws Exception; }

    static void check(String name, Connection c, Check body) {
        try {
            body.run(c);
            System.out.println("CHECK " + name + " PASS");
        } catch (Throwable t) {
            System.out.println("CHECK " + name + " FAIL " + String.valueOf(t).replace('\n', ' '));
        }
    }

    static void require(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    public static void main(String[] a) throws Exception {
        String url = "jdbc:postgresql://" + a[0] + ":" + a[1] + "/" + a[4];
        Properties p = new Properties();
        p.setProperty("user", a[2]);
        p.setProperty("password", a[3]);
        p.setProperty("sslmode", "disable");
        p.setProperty("connectTimeout", "15");
        p.setProperty("loginTimeout", "15");
        Connection conn;
        try {
            conn = DriverManager.getConnection(url, p);
            System.out.println("CHECK connect PASS");
        } catch (Throwable t) {
            System.out.println("CHECK connect FAIL " + String.valueOf(t).replace('\n', ' '));
            return;
        }
        conn.setAutoCommit(true);

        check("query", conn, c -> {
            try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT 1")) {
                require(rs.next() && rs.getInt(1) == 1, "SELECT 1");
            }
            try (Statement s = c.createStatement();
                 ResultSet rs = s.executeQuery("SELECT id, name FROM fepg_smoke.t WHERE id = 1")) {
                require(rs.next() && rs.getInt(1) == 1 && "alpha".equals(rs.getString(2)), "table row");
            }
        });

        check("prepared_statement", conn, c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT id, name FROM fepg_smoke.t WHERE id = ? AND name = ?")) {
                ps.setInt(1, 1);
                ps.setString(2, "alpha");
                try (ResultSet rs = ps.executeQuery()) {
                    require(rs.next() && rs.getInt(1) == 1, "prepared result");
                }
            }
        });

        check("prepared_statement_reuse", conn, c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT id FROM fepg_smoke.t WHERE id = ?")) {
                ps.unwrap(org.postgresql.PGStatement.class).setPrepareThreshold(1); // switch to a named server-side statement
                for (int i = 1; i <= 3; i++) {
                    ps.setInt(1, i);
                    try (ResultSet rs = ps.executeQuery()) {
                        require(rs.next() && rs.getInt(1) == i, "execution " + i);
                    }
                }
            }
        });

        check("metadata_get_tables", conn, c -> {
            DatabaseMetaData md = c.getMetaData();
            boolean found = false;
            try (ResultSet rs = md.getTables(null, "fepg_smoke", "%", new String[] {"TABLE"})) {
                while (rs.next()) found |= "t".equals(rs.getString("TABLE_NAME"));
            }
            require(found, "table t not listed by getTables");
        });

        check("metadata_get_columns", conn, c -> {
            DatabaseMetaData md = c.getMetaData();
            int n = 0;
            try (ResultSet rs = md.getColumns(null, "fepg_smoke", "t", "%")) {
                while (rs.next()) n++;
            }
            require(n == 3, "expected 3 columns, got " + n);
        });

        check("cancel", conn, c -> {
            ScheduledExecutorService ex = Executors.newSingleThreadScheduledExecutor();
            try (Statement s = c.createStatement()) {
                ex.schedule(() -> { try { s.cancel(); } catch (SQLException e) { throw new RuntimeException(e); } },
                            2, TimeUnit.SECONDS);
                long start = System.currentTimeMillis();
                try {
                    s.executeQuery("SELECT pg_sleep(30)");
                    throw new AssertionError("query finished without being cancelled");
                } catch (SQLException e) {
                    require("57014".equals(e.getSQLState()), "SQLSTATE " + e.getSQLState() + " " + e.getMessage());
                }
                require(System.currentTimeMillis() - start < 15000, "cancel took too long");
            } finally {
                ex.shutdownNow();
            }
        });

        conn.close();
    }
}
