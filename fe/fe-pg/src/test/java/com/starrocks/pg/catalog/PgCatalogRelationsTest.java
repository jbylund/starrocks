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

import com.starrocks.catalog.Database;
import com.starrocks.catalog.Table;
import com.starrocks.pg.api.PgCatalogHints;
import com.starrocks.pg.api.PgCatalogProvider;
import com.starrocks.pg.api.PgServices;
import com.starrocks.pg.api.PgTypes;
import com.starrocks.server.GlobalStateMgr;
import com.starrocks.sql.ast.QualifiedName;
import com.starrocks.sql.ast.Relation;
import com.starrocks.sql.ast.ValuesRelation;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

public class PgCatalogRelationsTest extends PgCatalogTestBase {
    private static Database db(String name) {
        return GlobalStateMgr.getCurrentState().getLocalMetastore().getDb(name);
    }

    private static Table table(String db, String name) {
        return GlobalStateMgr.getCurrentState().getLocalMetastore().getTable(db, name);
    }

    private static Object[] find(String relation, List<Object[]> rows, String column, Object value) {
        for (Object[] r : rows) {
            if (value.equals(get(relation, r, column))) {
                return r;
            }
        }
        Assertions.fail("no " + relation + " row with " + column + " = " + value);
        return null;
    }

    @Test
    public void testRegisteredThroughServiceLoader() {
        Assertions.assertTrue(PgServices.catalog().isPresent());
        Assertions.assertTrue(PgServices.settings().isPresent());
    }

    @Test
    public void testNamespaces() {
        List<Object[]> rows = rows("pg_namespace", rootSession());
        Assertions.assertEquals(PgOids.NS_PG_CATALOG, get("pg_namespace", find("pg_namespace", rows, "nspname",
                "pg_catalog"), "oid"));
        Assertions.assertEquals(PgOids.NS_INFORMATION_SCHEMA, get("pg_namespace", find("pg_namespace", rows,
                "nspname", "information_schema"), "oid"));
        Assertions.assertEquals(PgOids.NS_PUBLIC, get("pg_namespace", find("pg_namespace", rows, "nspname",
                "public"), "oid"));
        Assertions.assertEquals((int) (db("pgdb").getId() + 16384), get("pg_namespace", find("pg_namespace", rows,
                "nspname", "pgdb"), "oid"));
        find("pg_namespace", rows, "nspname", "otherdb");
    }

    @Test
    public void testClassKindsAndOids() {
        List<Object[]> rows = rows("pg_class", rootSession(), PgCatalogHints.of(Map.of("relnamespace",
                (long) (db("pgdb").getId() + 16384))));
        Object[] t1 = find("pg_class", rows, "relname", "t1");
        Assertions.assertEquals("r", get("pg_class", t1, "relkind"));
        Assertions.assertEquals((int) (table("pgdb", "t1").getId() + 16384), get("pg_class", t1, "oid"));
        Assertions.assertEquals(5, get("pg_class", t1, "relnatts"));
        Assertions.assertEquals(true, get("pg_class", t1, "relhasindex"));
        Assertions.assertEquals("r", get("pg_class", find("pg_class", rows, "relname", "t2"), "relkind"));
        Assertions.assertEquals("v", get("pg_class", find("pg_class", rows, "relname", "v1"), "relkind"));
        Object[] pk = find("pg_class", rows, "relname", "t1_pkey");
        Assertions.assertEquals("i", get("pg_class", pk, "relkind"));
        Assertions.assertEquals(PgOids.AM_BTREE, get("pg_class", pk, "relam"));
        Assertions.assertEquals(4, rows.size());
    }

    @Test
    public void testHintsLimitRows() {
        TestSession s = rootSession();
        int all = rows("pg_class", s).size();
        Assertions.assertTrue(all >= 5);
        List<Object[]> byName = rows("pg_class", s, PgCatalogHints.of(Map.of("relname", "t2")));
        Assertions.assertEquals(1, byName.size());
        long oid = ((Number) get("pg_class", byName.get(0), "oid")).longValue();
        List<Object[]> byOid = rows("pg_class", s, PgCatalogHints.of(Map.of("oid", oid)));
        Assertions.assertEquals(1, byOid.size());
        Assertions.assertEquals("t2", get("pg_class", byOid.get(0), "relname"));
        // the primary key index is found by its own OID and its own name
        List<Object[]> byIndexName = rows("pg_class", s, PgCatalogHints.of(Map.of("relname", "t1_pkey")));
        Assertions.assertEquals(1, byIndexName.size());
        Assertions.assertEquals(0, rows("pg_class", s, PgCatalogHints.of(Map.of("oid", 1259L))).size());
        Assertions.assertEquals(1, rows("pg_namespace", s, PgCatalogHints.of(Map.of("nspname", "otherdb"))).size());
        Assertions.assertEquals(1, rows("pg_type", s, PgCatalogHints.of(Map.of("oid", 23L))).size());
        Assertions.assertEquals(1, rows("pg_type", s, PgCatalogHints.of(Map.of("typname", "int4"))).size());
        List<Object[]> attrs = rows("pg_attribute", s, PgCatalogHints.of(Map.of("attrelid", oid)));
        Assertions.assertEquals(2, attrs.size());
    }

    @Test
    public void testAttributes() {
        TestSession s = rootSession();
        long oid = table("pgdb", "t1").getId() + 16384;
        List<Object[]> rows = rows("pg_attribute", s, PgCatalogHints.of(Map.of("attrelid", oid)));
        Assertions.assertEquals(List.of("id", "name", "amount", "note", "ts"), column("pg_attribute", rows,
                "attname"));
        Assertions.assertEquals(List.of(1, 2, 3, 4, 5), column("pg_attribute", rows, "attnum"));
        Assertions.assertEquals(List.of(PgTypes.INT4.oid(), PgTypes.VARCHAR.oid(), PgTypes.NUMERIC.oid(),
                PgTypes.TEXT.oid(), PgTypes.TIMESTAMP.oid()), column("pg_attribute", rows, "atttypid"));
        Assertions.assertEquals(24, get("pg_attribute", rows.get(1), "atttypmod"));
        Assertions.assertEquals(((10 << 16) | 2) + 4, get("pg_attribute", rows.get(2), "atttypmod"));
        Assertions.assertEquals(-1, get("pg_attribute", rows.get(0), "atttypmod"));
        Assertions.assertEquals(true, get("pg_attribute", rows.get(0), "attnotnull"));
        Assertions.assertEquals(false, get("pg_attribute", rows.get(1), "attnotnull"));
        Assertions.assertEquals(true, get("pg_attribute", rows.get(2), "atthasdef"));
        Assertions.assertEquals(false, get("pg_attribute", rows.get(1), "atthasdef"));

        List<Object[]> defs = rows("pg_attrdef", s, PgCatalogHints.of(Map.of("adrelid", oid)));
        Assertions.assertEquals(1, defs.size());
        Assertions.assertEquals(3, get("pg_attrdef", defs.get(0), "adnum"));
        Assertions.assertEquals("1.5", get("pg_attrdef", defs.get(0), "adbin"));
    }

    @Test
    public void testDescriptions() {
        TestSession s = rootSession();
        long oid = table("pgdb", "t1").getId() + 16384;
        List<Object[]> rows = rows("pg_description", s, PgCatalogHints.of(Map.of("objoid", oid)));
        Assertions.assertEquals(3, rows.size());
        Object[] tableComment = find("pg_description", rows, "objsubid", 0);
        Assertions.assertEquals("table one", get("pg_description", tableComment, "description"));
        Assertions.assertEquals(1259, get("pg_description", tableComment, "classoid"));
        Assertions.assertEquals("the name", get("pg_description", find("pg_description", rows, "objsubid", 2),
                "description"));
    }

    @Test
    public void testPrimaryKeyConstraintAndIndex() {
        TestSession s = rootSession();
        long oid = table("pgdb", "t1").getId() + 16384;
        List<Object[]> cons = rows("pg_constraint", s, PgCatalogHints.of(Map.of("conrelid", oid)));
        Assertions.assertEquals(1, cons.size());
        Assertions.assertEquals("p", get("pg_constraint", cons.get(0), "contype"));
        Assertions.assertEquals("t1_pkey", get("pg_constraint", cons.get(0), "conname"));
        Assertions.assertEquals(List.of(1), get("pg_constraint", cons.get(0), "conkey"));
        List<Object[]> idx = rows("pg_index", s, PgCatalogHints.of(Map.of("indrelid", oid)));
        Assertions.assertEquals(1, idx.size());
        Assertions.assertEquals(true, get("pg_index", idx.get(0), "indisprimary"));
        Assertions.assertEquals(List.of(1), get("pg_index", idx.get(0), "indkey"));
        Assertions.assertEquals(get("pg_constraint", cons.get(0), "conindid"), get("pg_index", idx.get(0),
                "indexrelid"));
        // PostgreSQL 18 columns the clients select
        Assertions.assertEquals(true, get("pg_constraint", cons.get(0), "conenforced"));
        Assertions.assertEquals(false, get("pg_constraint", cons.get(0), "conperiod"));
        Assertions.assertEquals(false, get("pg_index", idx.get(0), "indnullsnotdistinct"));
        // a duplicate-key table has no primary key
        long t2 = table("pgdb", "t2").getId() + 16384;
        Assertions.assertEquals(0, rows("pg_constraint", s, PgCatalogHints.of(Map.of("conrelid", t2))).size());
    }

    @Test
    public void testTypes() {
        List<Object[]> rows = rows("pg_type", rootSession());
        Object[] int4 = find("pg_type", rows, "typname", "int4");
        Assertions.assertEquals(23, get("pg_type", int4, "oid"));
        Assertions.assertEquals(1007, get("pg_type", int4, "typarray"));
        Assertions.assertEquals(11, get("pg_type", int4, "typnamespace"));
        Object[] arr = find("pg_type", rows, "typname", "_int4");
        Assertions.assertEquals(23, get("pg_type", arr, "typelem"));
        Assertions.assertEquals(PgFunctions.procNameOid("array_in"), get("pg_type", arr, "typinput"));
        Assertions.assertEquals((int) (table("pgdb", "t1").getId() + 16384), get("pg_type", find("pg_type", rows,
                "typname", "t1"), "typrelid"));
        Assertions.assertTrue(rows.size() >= PgTypes.builtins().size() + 4, "row types of the user tables");
    }

    @Test
    public void testSmallStaticRelations() {
        TestSession s = rootSession();
        Assertions.assertEquals(List.of("heap", "btree"), column("pg_am", rows("pg_am", s), "amname"));
        Assertions.assertTrue(column("pg_collation", rows("pg_collation", s), "collname").contains("default"));
        List<Object[]> dbs = rows("pg_database", s);
        Assertions.assertEquals("default_catalog", get("pg_database", dbs.get(0), "datname"));
        Assertions.assertEquals("c", get("pg_database", dbs.get(0), "datlocprovider"));
        Assertions.assertEquals(false, get("pg_database", dbs.get(0), "dathasloginevt"));
        for (String r : List.of("pg_publication", "pg_publication_rel", "pg_statistic_ext", "pg_auth_members",
                "pg_publication_namespace")) {
            Assertions.assertTrue(rows(r, s).isEmpty());
        }
        Assertions.assertTrue(column("pg_roles", rows("pg_roles", s), "rolname").contains("root"));
        Assertions.assertTrue(column("pg_user", rows("pg_user", s), "usename").contains("root"));
        List<Object[]> procs = rows("pg_proc", s);
        Assertions.assertTrue(column("pg_proc", procs, "proname").contains("format_type"));
        List<Object[]> settings = rows("pg_settings", s);
        Assertions.assertTrue(column("pg_settings", settings, "name").contains("TimeZone"));
        Assertions.assertEquals("18.4", get("pg_settings", find("pg_settings", settings, "name", "server_version"),
                "setting"));
    }

    @Test
    public void testEmptyRelationsHaveColumns() {
        TestSession s = rootSession();
        for (String name : List.of("pg_inherits", "pg_enum", "pg_extension", "pg_trigger", "pg_policy",
                "pg_publication", "pg_publication_rel", "pg_sequence", "pg_depend", "pg_statistic_ext",
                "pg_auth_members", "pg_opclass", "pg_range")) {
            Assertions.assertEquals(0, rows(name, s).size(), name);
            Assertions.assertFalse(PgRelations.catalogRelation(name).cols.isEmpty(), name);
        }
    }

    @Test
    public void testViewsAndTablesRelations() {
        TestSession s = rootSession();
        List<Object[]> tables = rows("pg_tables", s, PgCatalogHints.of(Map.of("schemaname", "pgdb")));
        Assertions.assertEquals(List.of("t1", "t2"), column("pg_tables", tables, "tablename"));
        List<Object[]> views = rows("pg_views", s, PgCatalogHints.of(Map.of("schemaname", "pgdb")));
        Assertions.assertEquals(List.of("v1"), column("pg_views", views, "viewname"));
        Assertions.assertNotNull(get("pg_views", views.get(0), "definition"));
        Assertions.assertEquals(List.of("t1_pkey"), column("pg_indexes", rows("pg_indexes", s,
                PgCatalogHints.of(Map.of("schemaname", "pgdb"))), "indexname"));
    }

    @Test
    public void testInformationSchema() {
        TestSession s = rootSession();
        Map<String, Object> hint = Map.of("table_schema", "pgdb", "table_name", "t1");
        List<Object[]> cols = rows(PgRelations.INFORMATION_SCHEMA, "columns", s, PgCatalogHints.of(hint));
        Assertions.assertEquals(List.of("id", "name", "amount", "note", "ts"), column("columns", cols,
                "column_name"));
        Assertions.assertEquals(List.of("integer", "character varying", "numeric", "text",
                "timestamp without time zone"), column("columns", cols, "data_type"));
        Assertions.assertEquals(20, get("columns", cols.get(1), "character_maximum_length"));
        Assertions.assertEquals(10, get("columns", cols.get(2), "numeric_precision"));
        Assertions.assertEquals("NO", get("columns", cols.get(0), "is_nullable"));
        List<Object[]> tables = rows(PgRelations.INFORMATION_SCHEMA, "tables", s, PgCatalogHints.of(
                Map.of("table_schema", "pgdb")));
        Assertions.assertEquals("BASE TABLE", get("tables", find("tables", tables, "table_name", "t1"),
                "table_type"));
        Assertions.assertEquals("VIEW", get("tables", find("tables", tables, "table_name", "v1"), "table_type"));
        List<Object[]> schemata = rows(PgRelations.INFORMATION_SCHEMA, "schemata", s, PgCatalogHints.empty());
        Assertions.assertTrue(column("schemata", schemata, "schema_name").contains("pgdb"));
        List<Object[]> tc = rows(PgRelations.INFORMATION_SCHEMA, "table_constraints", s, PgCatalogHints.of(
                Map.of("table_schema", "pgdb")));
        Assertions.assertEquals("PRIMARY KEY", get("table_constraints", tc.get(0), "constraint_type"));
        List<Object[]> kcu = rows(PgRelations.INFORMATION_SCHEMA, "key_column_usage", s, PgCatalogHints.of(
                Map.of("table_schema", "pgdb")));
        Assertions.assertEquals("id", get("key_column_usage", kcu.get(0), "column_name"));
        Assertions.assertEquals(1, rows(PgRelations.INFORMATION_SCHEMA, "views", s, PgCatalogHints.of(
                Map.of("table_schema", "pgdb"))).size());
    }

    @Test
    public void testNameResolution() {
        PgCatalogProvider provider = PgServices.catalog().get();
        TestSession s = rootSession();
        String[][] names = {
            {"pg_catalog", "pg_class"}, {"pg_class"}, {"information_schema", "columns"}
        };
        for (String[] parts : names) {
            Optional<Relation> rel = provider.resolveRelation(QualifiedName.of(parts), s, PgCatalogHints.empty());
            Assertions.assertTrue(rel.isPresent(), String.join(".", parts));
            Assertions.assertTrue(rel.get() instanceof ValuesRelation);
        }
        Assertions.assertTrue(provider.resolveRelation(QualifiedName.of("information_schema", "be_tablets"), s,
                PgCatalogHints.empty()).isEmpty());
        Assertions.assertTrue(provider.resolveRelation(QualifiedName.of("t1"), s, PgCatalogHints.empty())
                .isEmpty());
        Assertions.assertTrue(provider.resolveRelation(QualifiedName.of("pg_nosuch"), s, PgCatalogHints.empty())
                .isEmpty());
        Assertions.assertTrue(provider.resolveRelation(QualifiedName.of("PG_CATALOG", "PG_CLASS"), s,
                PgCatalogHints.empty()).isPresent());
    }

    @Test
    public void testPrivilegeFilteringForNonAdmin() {
        TestSession limited = limitedSession();
        List<Object[]> ns = rows("pg_namespace", limited);
        List<Object> names = column("pg_namespace", ns, "nspname");
        Assertions.assertTrue(names.contains("pgdb"));
        Assertions.assertFalse(names.contains("otherdb"));
        List<Object[]> cls = rows("pg_class", limited);
        List<Object> rel = column("pg_class", cls, "relname");
        Assertions.assertTrue(rel.contains("t1"));
        Assertions.assertFalse(rel.contains("t2"), rel.toString());
        Assertions.assertFalse(rel.contains("v1"));
        Assertions.assertFalse(rel.contains("secret"));
        long t1 = table("pgdb", "t1").getId() + 16384;
        Assertions.assertEquals(5, rows("pg_attribute", limited, PgCatalogHints.of(Map.of("attrelid", t1))).size());
        long t2 = table("pgdb", "t2").getId() + 16384;
        Assertions.assertEquals(0, rows("pg_attribute", limited, PgCatalogHints.of(Map.of("attrelid", t2))).size());
        Assertions.assertEquals(List.of(LIMITED_USER), column("pg_roles", rows("pg_roles", limited), "rolname"));
        Assertions.assertEquals(List.of("t1"), column("pg_tables", rows("pg_tables", limited), "tablename"));
        // root sees all of it
        TestSession root = rootSession();
        Assertions.assertTrue(column("pg_class", rows("pg_class", root), "relname").contains("secret"));
        Assertions.assertTrue(column("pg_roles", rows("pg_roles", root), "rolname").contains(LIMITED_USER));
    }

    @Test
    public void testRowCapTruncatesAndCounts() {
        long before = PgCatalogProviderImpl.truncations();
        useConfig("pg_catalog_max_rows", "2");
        List<Object[]> rows = rows("pg_class", rootSession());
        Assertions.assertEquals(2, rows.size());
        Assertions.assertTrue(PgCatalogProviderImpl.truncations() > before);
    }

    @Test
    public void testSessionCacheHonoursTtl() throws Exception {
        PgCatalogProviderImpl provider = new PgCatalogProviderImpl();
        RelSpec spec = PgRelations.catalogRelation("pg_namespace");
        TestSession live = rootSession();
        List<Object[]> first = provider.rows(spec, live, PgCatalogHints.empty());
        Assertions.assertSame(first, provider.rows(spec, live, PgCatalogHints.empty()));
        Assertions.assertNotSame(first, provider.rows(spec, live, PgCatalogHints.of(Map.of("nspname", "pgdb"))));
        // another session never shares the cache
        Assertions.assertNotSame(first, provider.rows(spec, rootSession(), PgCatalogHints.empty()));
        // ttl 0 turns the cache off
        useConfig("pg_catalog_cache_ttl_ms", "0");
        Assertions.assertNotSame(first, provider.rows(spec, live, PgCatalogHints.empty()));
    }

    @Test
    public void testReadOnlySessionOnLeaderSkipsCache() {
        PgCatalogProviderImpl provider = new PgCatalogProviderImpl();
        RelSpec spec = PgRelations.catalogRelation("pg_class");
        com.starrocks.pg.api.PgSession readOnly = com.starrocks.pg.api.PgSession.of(rootSession().context());
        Assertions.assertFalse(readOnly.isLive());
        List<Object[]> a = provider.rows(spec, readOnly, PgCatalogHints.empty());
        List<Object[]> b = provider.rows(spec, readOnly, PgCatalogHints.empty());
        Assertions.assertNotSame(a, b);
        Assertions.assertEquals(a.size(), b.size());
        Assertions.assertTrue(column("pg_class", a, "relname").contains("t1"));
        Assertions.assertEquals(column("pg_class", a, "relname").stream().collect(Collectors.toSet()),
                column("pg_class", b, "relname").stream().collect(Collectors.toSet()));
    }
}
