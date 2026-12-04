import java.math.BigDecimal;
import java.sql.*;
import java.util.concurrent.*;
import org.postgresql.util.PGobject;

/** Exercises pgJDBC startup, DatabaseMetaData and common statement features against one server. */
public class Record {
    static Connection c;

    static void mark(String s) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute("SELECT 'fepg-mark:pgjdbc " + s + "'");
        }
    }

    static int drain(ResultSet rs) throws SQLException {
        int n = 0;
        ResultSetMetaData md = rs.getMetaData();
        while (rs.next()) {
            n++;
            for (int i = 1; i <= md.getColumnCount(); i++) {
                rs.getObject(i);
            }
        }
        rs.close();
        return n;
    }

    public static void main(String[] a) throws Exception {
        String url = a[0];
        c = DriverManager.getConnection(url, "postgres", "fepg");
        DatabaseMetaData md = c.getMetaData();

        mark("connect and driver info");
        md.getDatabaseProductVersion();
        md.getDatabaseMajorVersion();
        md.getDatabaseMinorVersion();
        md.getURL();
        md.getUserName();
        md.getSQLKeywords();
        md.getNumericFunctions();
        md.getStringFunctions();
        md.getSystemFunctions();
        md.getTimeDateFunctions();
        md.getMaxColumnNameLength();
        md.getDefaultTransactionIsolation();

        mark("DatabaseMetaData.getCatalogs");
        drain(md.getCatalogs());
        mark("DatabaseMetaData.getSchemas");
        drain(md.getSchemas());
        mark("DatabaseMetaData.getSchemas(catalog, pattern)");
        drain(md.getSchemas(null, "sales"));
        mark("DatabaseMetaData.getTableTypes");
        drain(md.getTableTypes());
        mark("DatabaseMetaData.getTables schema sales, all types");
        drain(md.getTables(null, "sales", "%", null));
        mark("DatabaseMetaData.getTables TABLE and VIEW types");
        drain(md.getTables(null, null, "%", new String[] {"TABLE", "VIEW"}));
        mark("DatabaseMetaData.getTables MATERIALIZED VIEW type");
        drain(md.getTables(null, null, "%", new String[] {"MATERIALIZED VIEW"}));
        mark("DatabaseMetaData.getTables single table");
        drain(md.getTables(null, "public", "users", new String[] {"TABLE"}));
        mark("DatabaseMetaData.getColumns of sales.orders");
        drain(md.getColumns(null, "sales", "orders", "%"));
        mark("DatabaseMetaData.getColumns of every table");
        drain(md.getColumns(null, null, "%", "%"));
        mark("DatabaseMetaData.getPrimaryKeys");
        drain(md.getPrimaryKeys(null, "sales", "orders"));
        drain(md.getPrimaryKeys(null, "sales", "order_items"));
        mark("DatabaseMetaData.getImportedKeys");
        drain(md.getImportedKeys(null, "sales", "orders"));
        mark("DatabaseMetaData.getExportedKeys");
        drain(md.getExportedKeys(null, "public", "users"));
        mark("DatabaseMetaData.getCrossReference");
        drain(md.getCrossReference(null, "public", "users", null, "sales", "orders"));
        mark("DatabaseMetaData.getIndexInfo");
        drain(md.getIndexInfo(null, "sales", "orders", false, true));
        mark("DatabaseMetaData.getTypeInfo");
        drain(md.getTypeInfo());
        mark("DatabaseMetaData.getBestRowIdentifier");
        drain(md.getBestRowIdentifier(null, "sales", "orders", DatabaseMetaData.bestRowSession, true));
        mark("DatabaseMetaData.getVersionColumns");
        drain(md.getVersionColumns(null, "sales", "orders"));
        mark("DatabaseMetaData.getTablePrivileges");
        drain(md.getTablePrivileges(null, "sales", "orders"));
        mark("DatabaseMetaData.getColumnPrivileges");
        drain(md.getColumnPrivileges(null, "sales", "orders", "%"));
        mark("DatabaseMetaData.getProcedures");
        drain(md.getProcedures(null, "public", "%"));
        mark("DatabaseMetaData.getProcedureColumns");
        drain(md.getProcedureColumns(null, "public", "%", "%"));
        mark("DatabaseMetaData.getFunctions");
        drain(md.getFunctions(null, "public", "%"));
        mark("DatabaseMetaData.getFunctionColumns");
        drain(md.getFunctionColumns(null, "public", "%", "%"));
        mark("DatabaseMetaData.getUDTs");
        drain(md.getUDTs(null, "public", "%", null));
        mark("DatabaseMetaData.getClientInfoProperties");
        drain(md.getClientInfoProperties());
        mark("DatabaseMetaData.getSuperTables");
        try { drain(md.getSuperTables(null, "public", "%")); } catch (SQLFeatureNotSupportedException e) { System.out.println("not implemented: getSuperTables"); }
        mark("DatabaseMetaData.getAttributes");
        try { drain(md.getAttributes(null, "public", "%", "%")); } catch (SQLFeatureNotSupportedException e) { System.out.println("not implemented: getAttributes"); }

        mark("simple Statement query and ResultSetMetaData");
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT * FROM sales.orders")) {
            ResultSetMetaData rm = rs.getMetaData();
            for (int i = 1; i <= rm.getColumnCount(); i++) {
                rm.getColumnName(i);
                rm.getColumnTypeName(i);
                rm.getTableName(i);
                rm.getSchemaName(i);
                rm.isNullable(i);
                rm.isAutoIncrement(i);
                rm.getPrecision(i);
                rm.getScale(i);
            }
            drain(rs);
        }

        mark("prepared statement with parameters of each type");
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT order_id, amount, status, paid, order_date, updated_at FROM sales.orders "
                        + "WHERE order_id >= ? AND amount > ? AND status = ? AND paid = ? AND order_date >= ? AND updated_at >= ?")) {
            for (int i = 0; i < 7; i++) { // more than prepareThreshold (5): switches to a named server statement
                ps.setLong(1, 1L);
                ps.setBigDecimal(2, new BigDecimal("1.25"));
                ps.setString(3, "paid");
                ps.setBoolean(4, true);
                ps.setDate(5, Date.valueOf("2026-01-01"));
                ps.setTimestamp(6, Timestamp.valueOf("2026-01-01 00:00:00"));
                drain(ps.executeQuery());
            }
        }
        mark("prepared statement with int, null and json parameters");
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT id, name, profile FROM public.users WHERE id = ? OR email IS NOT DISTINCT FROM ? OR profile::text = ?")) {
            ps.setInt(1, 1);
            ps.setNull(2, Types.VARCHAR);
            PGobject j = new PGobject();
            j.setType("json");
            j.setValue("{\"tier\":\"gold\"}");
            ps.setString(3, j.getValue());
            drain(ps.executeQuery());
        }
        mark("getObject on every column type");
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SELECT id, name, email, age, active, created_at, birthday, profile FROM public.users")) {
            drain(rs);
        }

        mark("setFetchSize cursor");
        c.setAutoCommit(false);
        try (Statement st = c.createStatement()) {
            st.setFetchSize(1);
            drain(st.executeQuery("SELECT generate_series(1, 5) AS g"));
        }
        c.commit();
        mark("transaction control");
        c.setAutoCommit(true);
        c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        c.setAutoCommit(false);
        c.setReadOnly(true);
        try (Statement st = c.createStatement()) {
            drain(st.executeQuery("SELECT count(*) FROM public.users"));
        }
        c.rollback();
        c.setReadOnly(false);
        c.setAutoCommit(true);

        mark("batch insert into a temp table");
        try (Statement st = c.createStatement()) {
            st.execute("CREATE TEMP TABLE batch_t (i int, s text)");
        }
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO batch_t VALUES (?, ?)")) {
            for (int i = 0; i < 3; i++) {
                ps.setInt(1, i);
                ps.setString(2, "v" + i);
                ps.addBatch();
            }
            ps.executeBatch();
        }
        mark("generated keys");
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO batch_t VALUES (?, ?)", Statement.RETURN_GENERATED_KEYS)) {
            ps.setInt(1, 9);
            ps.setString(2, "k");
            ps.executeUpdate();
            ps.getGeneratedKeys().close();
        }

        mark("Statement.cancel of a running query");
        Statement slow = c.createStatement();
        ExecutorService ex = Executors.newSingleThreadExecutor();
        Future<?> f = ex.submit(() -> {
            try {
                slow.execute("SELECT pg_sleep(30)");
            } catch (SQLException e) {
                System.out.println("cancelled: " + e.getSQLState());
            }
        });
        Thread.sleep(1500);
        slow.cancel();
        f.get(10, TimeUnit.SECONDS);
        ex.shutdown();

        mark("connection validity and close");
        c.isValid(2);
        c.getSchema();
        c.getCatalog();
        c.setSchema("sales");
        try (Statement st = c.createStatement()) {
            drain(st.executeQuery("SELECT current_schema(), current_database()"));
        }
        c.close();
        System.out.println("pgjdbc done");
    }
}
