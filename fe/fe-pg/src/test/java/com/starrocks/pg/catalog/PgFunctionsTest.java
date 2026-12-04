// Copyright 2021-present StarRocks, Inc. All rights reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     https://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package com.starrocks.pg.catalog;

import com.starrocks.pg.api.PgConfig;
import com.starrocks.pg.api.PgServices;
import com.starrocks.pg.api.PgSession;
import com.starrocks.sql.analyzer.SemanticException;
import com.starrocks.sql.ast.expression.Expr;
import com.starrocks.sql.ast.expression.ExprToSql;
import com.starrocks.sql.parser.SqlParser;
import com.starrocks.utframe.UtFrameUtils;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.List;

public class PgFunctionsTest extends PgCatalogTestBase {
    private static Expr parse(String sql) {
        return SqlParser.parseSqlToExpr(sql, 0);
    }

    private static Expr call(PgSession s, String fn, String... argSql) {
        List<Expr> args = new java.util.ArrayList<>();
        for (String a : argSql) {
            args.add(parse(a));
        }
        return PgServices.catalog().get().resolveFunction(fn, args, s).orElseThrow(
                () -> new AssertionError("not resolved: " + fn));
    }

    /** The SQL text of the resolved expression, which for constant answers is the literal itself. */
    private static String sql(PgSession s, String fn, String... argSql) {
        return ExprToSql.toSql(call(s, fn, argSql));
    }

    /**
     * Runs the expression through the stock planner over a one-row relation and returns the plan text. The
     * FE folds constants, so a correct CASE shows its answer in the plan.
     */
    private static String plan(PgSession s, String fn, String from, String... argSql) throws Exception {
        String expr = ExprToSql.toSql(call(s, fn, argSql));
        return UtFrameUtils.getFragmentPlan(s.context(), "select " + expr + " as r from " + from);
    }

    @Test
    public void testUnknownNamesAreNotOwned() {
        PgSession s = rootSession();
        Assertions.assertTrue(PgServices.catalog().get().resolveFunction("lower", List.of(parse("'A'")), s)
                .isEmpty());
        Assertions.assertTrue(PgServices.catalog().get().resolveFunction("array_agg", List.of(), s).isEmpty());
    }

    @Test
    public void testSessionFunctions() {
        TestSession s = rootSession();
        Assertions.assertTrue(sql(s, "version").contains("PostgreSQL 14.0 on StarRocks "), sql(s, "version"));
        Assertions.assertEquals("'default_catalog'", sql(s, "current_database"));
        Assertions.assertEquals("'pgdb'", sql(s, "current_schema"));
        Assertions.assertEquals("'root'", sql(s, "current_user"));
        Assertions.assertEquals("'root'", sql(s, "session_user"));
        Assertions.assertEquals(String.valueOf(s.context().getConnectionId()), sql(s, "pg_backend_pid"));
        Assertions.assertTrue(sql(s, "current_schemas", "true").contains("'pg_catalog'"));
        Assertions.assertFalse(sql(s, "current_schemas", "false").contains("'pg_catalog'"));
        Assertions.assertEquals("'UTF8'", sql(s, "pg_encoding_to_char", "6"));
        Assertions.assertEquals("'pgdb'", sql(s, "pg_catalog.current_schema"));
        PgConfig.install(PgConfig.of(java.util.Map.of(PgConfig.PG_SERVER_VERSION, "14.9")));
        Assertions.assertTrue(sql(s, "version").contains("PostgreSQL 14.9 on StarRocks "));
    }

    @Test
    public void testCurrentSetting() throws Exception {
        TestSession s = rootSession();
        Assertions.assertEquals("'14.0'", sql(s, "current_setting", "'server_version'"));
        Assertions.assertEquals("'ISO, MDY'", sql(s, "current_setting", "'DateStyle'"));
        Assertions.assertTrue(sql(s, "current_setting", "'nope'", "true").toUpperCase().contains("NULL"));
        SemanticException e = Assertions.assertThrows(SemanticException.class,
                () -> call(s, "current_setting", "'nope'"));
        Assertions.assertTrue(e.getMessage().contains("[pg:42704]"), e.getMessage());
        new PgSettingsRegistryImpl().set(s, "application_name", "fnapp");
        Assertions.assertEquals("'fnapp'", sql(s, "current_setting", "'application_name'"));
        Assertions.assertEquals("'on'", sql(s, "current_setting", "'standard_conforming_strings'"));
        // set_config goes through the registry
        Assertions.assertEquals("'z'", sql(s, "set_config", "'application_name'", "'z'", "false"));
        Assertions.assertEquals("z", new PgSettingsRegistryImpl().get(s, "application_name").get());
    }

    @Test
    public void testFormatTypeConstants() {
        TestSession s = rootSession();
        Assertions.assertEquals("'integer'", sql(s, "format_type", "23", "-1"));
        Assertions.assertEquals("'bigint'", sql(s, "format_type", "20", "-1"));
        Assertions.assertEquals("'text'", sql(s, "format_type", "25", "-1"));
        Assertions.assertEquals("'boolean'", sql(s, "format_type", "16", "NULL"));
        Assertions.assertEquals("'character varying(20)'", sql(s, "format_type", "1043", "24"));
        Assertions.assertEquals("'character varying'", sql(s, "format_type", "1043", "-1"));
        Assertions.assertEquals("'character(3)'", sql(s, "format_type", "1042", "7"));
        Assertions.assertEquals("'bpchar'", sql(s, "format_type", "1042", "-1"));
        Assertions.assertEquals("'numeric(10,2)'", sql(s, "format_type", "1700", String.valueOf(((10 << 16) | 2) + 4)));
        Assertions.assertEquals("'numeric'", sql(s, "format_type", "1700", "-1"));
        Assertions.assertEquals("'text[]'", sql(s, "format_type", "1009", "-1"));
        Assertions.assertEquals("'integer[]'", sql(s, "format_type", "1007", "-1"));
        Assertions.assertEquals("'timestamp without time zone'", sql(s, "format_type", "1114", "-1"));
        Assertions.assertEquals("'???'", sql(s, "format_type", "999999", "-1"));
        Assertions.assertEquals("'-'", sql(s, "format_type", "0", "-1"));
    }

    @Test
    public void testFormatTypeOverColumnsEvaluatesInThePlanner() throws Exception {
        TestSession s = rootSession();
        String from = "(select 1043 as o, 24 as m union all select 1700, 655366) t";
        Expr e = call(s, "format_type", "t.o", "t.m");
        String sqlText = ExprToSql.toSql(e);
        Assertions.assertTrue(sqlText.toLowerCase().contains("case"), sqlText);
        String plan = UtFrameUtils.getFragmentPlan(s.context(), "select " + sqlText + " as r from " + from);
        Assertions.assertTrue(plan.contains("character varying("), plan);
        Assertions.assertTrue(plan.contains("numeric("), plan);
    }

    /** Runs one function over a one-row relation through the stock planner and returns the plan text. */
    private static String evaluate(TestSession s, String fn, String from, String... argSql) throws Exception {
        String sqlText = ExprToSql.toSql(call(s, fn, argSql));
        return UtFrameUtils.getFragmentPlan(s.context(), "select " + sqlText + " as r from " + from);
    }

    @Test
    public void testColumnValuedFunctionsRunInTheStockPlanner() throws Exception {
        TestSession s = rootSession();
        long t1 = com.starrocks.server.GlobalStateMgr.getCurrentState().getLocalMetastore()
                .getTable("pgdb", "t1").getId() + 16384;
        long secret = com.starrocks.server.GlobalStateMgr.getCurrentState().getLocalMetastore()
                .getTable("otherdb", "secret").getId() + 16384;
        String from = "(select 10 as u, " + t1 + " as o, 2 as n) t";
        Assertions.assertTrue(evaluate(s, "pg_get_userbyid", from, "t.u").contains("'root'"));
        Assertions.assertTrue(evaluate(s, "obj_description", from, "t.o", "'pg_class'").contains("table one"));
        Assertions.assertTrue(evaluate(s, "col_description", from, "t.o", "t.n").contains("the name"));
        Assertions.assertTrue(evaluate(s, "regclass_name", from, "t.o").contains("'t1'"));
        Assertions.assertTrue(evaluate(s, "regtype_name", "(select 1009 as o) t", "t.o").contains("text[]"));
        Assertions.assertTrue(evaluate(s, "format_type", "(select 23 as o, -1 as m) t", "t.o", "t.m")
                .contains("integer"));
        Assertions.assertTrue(evaluate(s, "pg_table_is_visible", from, "t.o").toLowerCase().contains("true"));
        String hidden = evaluate(s, "pg_table_is_visible", "(select " + secret + " as o) t", "t.o");
        Assertions.assertTrue(hidden.toLowerCase().contains("false"), hidden);
        Assertions.assertTrue(evaluate(s, "pg_get_expr", "(select '1.5' as e, 1 as r) t", "t.e", "t.r")
                .contains("1.5"));
        Assertions.assertTrue(evaluate(s, "regclass", from, "t.o").contains(String.valueOf(t1)));
    }

    @Test
    public void testUserAndVisibility() {
        TestSession s = rootSession();
        Assertions.assertEquals("'root'", sql(s, "pg_get_userbyid", "10"));
        Assertions.assertEquals("'unknown (OID=77)'", sql(s, "pg_get_userbyid", "77"));
        long t1 = com.starrocks.server.GlobalStateMgr.getCurrentState().getLocalMetastore()
                .getTable("pgdb", "t1").getId() + 16384;
        long secret = com.starrocks.server.GlobalStateMgr.getCurrentState().getLocalMetastore()
                .getTable("otherdb", "secret").getId() + 16384;
        Assertions.assertEquals("TRUE", sql(s, "pg_table_is_visible", String.valueOf(t1)).toUpperCase());
        Assertions.assertEquals("FALSE", sql(s, "pg_table_is_visible", String.valueOf(secret)).toUpperCase());
        Assertions.assertEquals("TRUE", sql(s, "pg_table_is_visible", "1259").toUpperCase());
        Assertions.assertEquals("TRUE", sql(s, "pg_type_is_visible", "23").toUpperCase());
        Assertions.assertEquals("FALSE", sql(s, "pg_type_is_visible", "99999999").toUpperCase());
        Assertions.assertTrue(sql(s, "pg_table_is_visible", "c.oid").toLowerCase().contains(" in "));
    }

    @Test
    public void testDescriptionsAndDefinitions() {
        TestSession s = rootSession();
        long t1 = com.starrocks.server.GlobalStateMgr.getCurrentState().getLocalMetastore()
                .getTable("pgdb", "t1").getId() + 16384;
        Assertions.assertEquals("'table one'", sql(s, "obj_description", String.valueOf(t1), "'pg_class'"));
        Assertions.assertEquals("'the name'", sql(s, "col_description", String.valueOf(t1), "2"));
        Assertions.assertTrue(sql(s, "col_description", String.valueOf(t1), "4").toUpperCase().contains("NULL"));
        List<Object[]> cons = rows("pg_constraint", s);
        long conOid = ((Number) cons.stream().filter(r -> "t1_pkey".equals(get("pg_constraint", r, "conname")))
                .findFirst().get()[PgRelations.catalogRelation("pg_constraint").index.get("oid")]).longValue();
        Assertions.assertEquals("'PRIMARY KEY (id)'", sql(s, "pg_get_constraintdef", String.valueOf(conOid)));
        long idxOid = ((Number) rows("pg_index", s).stream().filter(r -> ((Number) get("pg_index", r, "indrelid"))
                .longValue() == t1).findFirst().get()[PgRelations.catalogRelation("pg_index").index
                .get("indexrelid")]).longValue();
        Assertions.assertEquals("'CREATE UNIQUE INDEX t1_pkey ON pgdb.t1 USING btree (id)'",
                sql(s, "pg_get_indexdef", String.valueOf(idxOid)));
        Assertions.assertEquals("'id'", sql(s, "pg_get_indexdef", String.valueOf(idxOid), "1", "true"));
        Assertions.assertTrue(sql(s, "pg_get_expr", "'1.5'", "5").toLowerCase().contains("1.5"));
        Assertions.assertTrue(sql(s, "pg_get_viewdef", "1").toUpperCase().contains("NULL"));
    }

    @Test
    public void testPrivilegeFunctions() {
        TestSession s = rootSession();
        Assertions.assertEquals("TRUE", sql(s, "has_table_privilege", "'pgdb.t1'", "'SELECT'").toUpperCase());
        Assertions.assertEquals("TRUE", sql(s, "has_table_privilege", "'root'", "'pgdb.t1'", "'SELECT'")
                .toUpperCase());
        Assertions.assertEquals("TRUE", sql(s, "has_schema_privilege", "'pgdb'", "'USAGE'").toUpperCase());
        Assertions.assertEquals("TRUE", sql(s, "has_database_privilege", "'default_catalog'", "'CONNECT'")
                .toUpperCase());
        TestSession limited = limitedSession();
        Assertions.assertEquals("FALSE", sql(limited, "has_schema_privilege", "'otherdb'", "'USAGE'")
                .toUpperCase());
        SemanticException e = Assertions.assertThrows(SemanticException.class,
                () -> call(limited, "has_table_privilege", "'pgdb.t2'", "'SELECT'"));
        Assertions.assertTrue(e.getMessage().contains("[pg:42P01]"), e.getMessage());
    }

    @Test
    public void testRegclassCasts() {
        TestSession s = rootSession();
        long t1 = com.starrocks.server.GlobalStateMgr.getCurrentState().getLocalMetastore()
                .getTable("pgdb", "t1").getId() + 16384;
        Assertions.assertEquals(String.valueOf(t1), sql(s, "regclass", "'t1'"));
        Assertions.assertEquals(String.valueOf(t1), sql(s, "regclass", "'pgdb.t1'"));
        Assertions.assertEquals(String.valueOf(t1), sql(s, "regclass", "'public.t1'"));
        Assertions.assertEquals(String.valueOf(t1), sql(s, "regclass", "'\"pgdb\".\"t1\"'"));
        Assertions.assertEquals("1259", sql(s, "regclass", "'pg_catalog.pg_class'"));
        Assertions.assertEquals("1259", sql(s, "regclass", "'pg_class'"));
        Assertions.assertEquals("1249", sql(s, "regclass", "'PG_ATTRIBUTE'"));
        Assertions.assertEquals("16385", sql(s, "regclass", "16385"));
        Assertions.assertEquals(String.valueOf(PgOids.primaryKeyIndex("default_catalog", "pgdb", "t1")),
                String.valueOf(PgOids.primaryKeyIndex("default_catalog", "pgdb", "t1")));
        Assertions.assertTrue(sql(s, "regclass", "c.oid").toLowerCase().contains("cast"));
        SemanticException e = Assertions.assertThrows(SemanticException.class,
                () -> call(s, "regclass", "'nosuch'"));
        Assertions.assertTrue(e.getMessage().contains("[pg:42P01]"), e.getMessage());
        Assertions.assertTrue(e.getMessage().contains("relation \"nosuch\" does not exist"));
        Assertions.assertTrue(sql(s, "to_regclass", "'nosuch'").toUpperCase().contains("NULL"));
    }

    @Test
    public void testRegtypeRegprocRegnamespace() {
        TestSession s = rootSession();
        Assertions.assertEquals("23", sql(s, "regtype", "'int4'"));
        Assertions.assertEquals("23", sql(s, "regtype", "'integer'"));
        Assertions.assertEquals("1043", sql(s, "regtype", "'character varying'"));
        Assertions.assertEquals("1043", sql(s, "regtype", "'varchar(20)'"));
        Assertions.assertEquals("1009", sql(s, "regtype", "'text[]'"));
        Assertions.assertEquals("1009", sql(s, "regtype", "'_text'"));
        Assertions.assertEquals("25", sql(s, "regtype", "'pg_catalog.text'"));
        Assertions.assertEquals("25", sql(s, "regtype", "25"));
        SemanticException e = Assertions.assertThrows(SemanticException.class,
                () -> call(s, "regtype", "'nosuchtype'"));
        Assertions.assertTrue(e.getMessage().contains("[pg:42704]"), e.getMessage());
        Assertions.assertTrue(sql(s, "to_regtype", "'nosuchtype'").toUpperCase().contains("NULL"));
        Assertions.assertEquals(String.valueOf(PgFunctions.procNameOid("array_in")), sql(s, "regproc", "'array_in'"));
        Assertions.assertEquals(String.valueOf(PgFunctions.procNameOid("format_type")),
                sql(s, "regproc", "'pg_catalog.format_type'"));
        Assertions.assertEquals("11", sql(s, "regnamespace", "'pg_catalog'"));
        Assertions.assertEquals("2200", sql(s, "regnamespace", "'public'"));
        long pgdb = com.starrocks.server.GlobalStateMgr.getCurrentState().getLocalMetastore().getDb("pgdb")
                .getId() + 16384;
        Assertions.assertEquals(String.valueOf(pgdb), sql(s, "regnamespace", "'pgdb'"));
        e = Assertions.assertThrows(SemanticException.class, () -> call(s, "regnamespace", "'nosuchschema'"));
        Assertions.assertTrue(e.getMessage().contains("[pg:3F000]"), e.getMessage());
    }

    @Test
    public void testOidToNameCasts() {
        TestSession s = rootSession();
        long t1 = com.starrocks.server.GlobalStateMgr.getCurrentState().getLocalMetastore()
                .getTable("pgdb", "t1").getId() + 16384;
        long secret = com.starrocks.server.GlobalStateMgr.getCurrentState().getLocalMetastore()
                .getTable("otherdb", "secret").getId() + 16384;
        Assertions.assertEquals("'t1'", sql(s, "regclass_name", String.valueOf(t1)));
        Assertions.assertEquals("'otherdb.secret'", sql(s, "regclass_name", String.valueOf(secret)));
        Assertions.assertEquals("'pg_class'", sql(s, "regclass_name", "1259"));
        Assertions.assertEquals("'12345'", sql(s, "regclass_name", "12345"));
        Assertions.assertEquals("'integer'", sql(s, "regtype_name", "23"));
        Assertions.assertEquals("'text[]'", sql(s, "regtype_name", "1009"));
        Assertions.assertEquals("'array_in'", sql(s, "regproc_name", String.valueOf(PgFunctions.procNameOid(
                "array_in"))));
        Assertions.assertEquals("'format_type'", sql(s, "regproc_name", String.valueOf(PgFunctions.procNameOid(
                "format_type"))));
        Assertions.assertEquals("'pg_catalog'", sql(s, "regnamespace_name", "11"));
        Assertions.assertEquals("'pgdb'", sql(s, "regnamespace_name", String.valueOf(
                com.starrocks.server.GlobalStateMgr.getCurrentState().getLocalMetastore().getDb("pgdb").getId()
                        + 16384)));
        Assertions.assertTrue(sql(s, "regclass_name", "c.oid").toLowerCase().contains("case"));
        Assertions.assertEquals("pgdb.\"Odd Name\"", PgFunctions.quoteIdent("pgdb") + "."
                + PgFunctions.quoteIdent("Odd Name"));
    }

    @Test
    public void testCurrentSettingAcceptsMultiWordNames() {
        TestSession s = rootSession();
        Assertions.assertEquals("'read committed'", sql(s, "current_setting", "'transaction isolation level'"));
    }

    @Test
    public void testTableFunctions() {
        TestSession s = rootSession();
        var provider = PgServices.catalog().get();
        var kw = (com.starrocks.sql.ast.ValuesRelation) provider.resolveTableFunction("pg_get_keywords", List.of(), s)
                .get();
        Assertions.assertEquals(List.of("word", "catcode", "catdesc"), kw.getExplicitColumnNames());
        Assertions.assertTrue(kw.getRows().size() > 50);
        var anc = (com.starrocks.sql.ast.ValuesRelation) provider.resolveTableFunction("pg_partition_ancestors",
                List.of(parse("5")), s).get();
        Assertions.assertEquals(List.of("relid"), anc.getExplicitColumnNames());
        Assertions.assertTrue(anc.getRows().isEmpty());
        var ext = (com.starrocks.sql.ast.ValuesRelation) provider.resolveTableFunction("pg_available_extensions",
                List.of(), s).get();
        // the function has three columns in PG 14 and 18 (the view adds installed_version)
        Assertions.assertEquals(List.of("name", "default_version", "comment"), ext.getExplicitColumnNames());
        Assertions.assertTrue(provider.resolveTableFunction("generate_series", List.of(parse("1")), s).isEmpty());
    }

    @Test
    public void testSearchPathDecidesWhenNoDatabaseIsSelected() {
        com.starrocks.qe.ConnectContext ctx = UtFrameUtils.createDefaultCtx();
        ctx.setDatabase("");
        TestSession s = new TestSession(ctx);
        s.settingValues().put("search_path", "\"$user\", nodb, otherdb, pgdb");
        Assertions.assertEquals(List.of("otherdb", "pgdb"), PgFunctions.searchSchemas(s));
        Assertions.assertEquals("'otherdb'", sql(s, "current_schema"));
        Assertions.assertTrue(sql(s, "current_schemas", "true").contains("'pg_catalog'"));
        Assertions.assertTrue(sql(s, "current_schemas", "true").contains("'pgdb'"));
        // tables of every schema on the path are visible
        Assertions.assertEquals("false", sql(s, "pg_table_is_visible", "5").toLowerCase());
    }

    @Test
    public void testJsonBuildAndSizeFunctions() {
        TestSession s = rootSession();
        Assertions.assertTrue(sql(s, "json_build_object", "'a'", "1", "'b'", "true").startsWith("json_object("));
        Assertions.assertTrue(sql(s, "jsonb_build_array", "1", "'x'").startsWith("json_array("));
        Assertions.assertTrue(PgServices.catalog().get().resolveFunction("json_build_object",
                List.of(parse("'a'")), s).isEmpty());
        Assertions.assertEquals("'5 bytes'", sql(s, "pg_size_pretty", "5"));
        Assertions.assertEquals("'12 MB'", sql(s, "pg_size_pretty", "12345678"));
        Assertions.assertEquals("'1953 kB'", sql(s, "pg_size_pretty", "2000000"));
        Assertions.assertFalse(sql(s, "pg_table_size", "1").isEmpty());
        Assertions.assertEquals("0", sql(s, "pg_indexes_size", "1"));
    }

    @Test
    public void testSplitName() {
        Assertions.assertEquals(List.of("a", "b"), PgFunctions.splitName("A.B"));
        Assertions.assertEquals(List.of("A", "b.c"), PgFunctions.splitName("\"A\".\"b.c\""));
        Assertions.assertEquals(List.of("say \"hi\""), PgFunctions.splitName("\"say \"\"hi\"\"\""));
    }
}
