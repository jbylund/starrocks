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

import com.starrocks.catalog.Column;
import com.starrocks.catalog.MaterializedView;
import com.starrocks.catalog.Table;
import com.starrocks.catalog.View;
import com.starrocks.pg.api.PgType;
import com.starrocks.pg.api.PgTypes;
import com.starrocks.pg.compat.CompatMetadata;
import com.starrocks.pg.compat.CompatWs4Auth;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The relation definitions of {@code pg_catalog}: column lists as PG 14 has them and the row builders that read live
 * StarRocks metadata. Relations the corpus touches but StarRocks has no data for are declared with no rows.
 */
final class PgRelations {
    static final String PG_CATALOG = "pg_catalog";
    static final String INFORMATION_SCHEMA = "information_schema";

    private static final Map<String, RelSpec> CATALOG = new LinkedHashMap<>();
    private static final Map<String, RelSpec> INFO = new LinkedHashMap<>();

    private static final RelSpec.HintCols CLASS_HINTS = new RelSpec.HintCols(List.of(), List.of("relnamespace"),
            List.of("relname"), List.of("oid"), true);

    static {
        pg("pg_type", "oid:oid typname:name typnamespace:oid typowner:oid typlen:int2 typbyval:bool typtype:char "
                + "typcategory:char typispreferred:bool typisdefined:bool typdelim:char typrelid:oid typsubscript:regproc "
                + "typelem:oid typarray:oid typinput:regproc typoutput:regproc typreceive:regproc typsend:regproc "
                + "typmodin:regproc typmodout:regproc typanalyze:regproc typalign:char typstorage:char "
                + "typnotnull:bool typbasetype:oid typtypmod:int4 typndims:int4 typcollation:oid "
                + "typdefaultbin:pg_node_tree typdefault:text typacl:aclitem[]",
                new RelSpec.HintCols(List.of(), List.of("typnamespace"), List.of("typname"),
                        List.of("oid", "typrelid"), false), PgRelations::pgType);
        pg("pg_namespace", "oid:oid nspname:name nspowner:oid nspacl:aclitem[]",
                new RelSpec.HintCols(List.of("nspname"), List.of("oid"), List.of(), List.of(), false),
                PgRelations::pgNamespace);
        pg("pg_class", "oid:oid relname:name relnamespace:oid reltype:oid reloftype:oid relowner:oid relam:oid "
                + "relfilenode:oid reltablespace:oid relpages:int4 reltuples:float4 relallvisible:int4 "
                + "relallfrozen:int4 reltoastrelid:oid relhasindex:bool relisshared:bool relpersistence:char relkind:char "
                + "relnatts:int2 relchecks:int2 relhasrules:bool relhastriggers:bool relhassubclass:bool "
                + "relrowsecurity:bool relforcerowsecurity:bool relispopulated:bool relreplident:char "
                + "relispartition:bool relrewrite:oid relfrozenxid:xid relminmxid:xid relacl:aclitem[] "
                + "reloptions:text[] relpartbound:pg_node_tree", CLASS_HINTS, PgRelations::pgClass);
        pg("pg_attribute", "attrelid:oid attname:name atttypid:oid attlen:int2 attnum:int2 "
                + "atttypmod:int4 attndims:int2 attbyval:bool attalign:char attstorage:char "
                + "attcompression:char attnotnull:bool atthasdef:bool atthasmissing:bool attidentity:char "
                + "attgenerated:char attisdropped:bool attislocal:bool attinhcount:int2 attcollation:oid "
                + "attstattarget:int2 attacl:aclitem[] attoptions:text[] attfdwoptions:text[] "
                + "attmissingval:text[]",
                new RelSpec.HintCols(List.of(), List.of(), List.of(), List.of("attrelid"), false),
                PgRelations::pgAttribute);
        pg("pg_attrdef", "oid:oid adrelid:oid adnum:int2 adbin:text",
                new RelSpec.HintCols(List.of(), List.of(), List.of(), List.of("adrelid"), false),
                PgRelations::pgAttrdef);
        pg("pg_description", "objoid:oid classoid:oid objsubid:int4 description:text",
                new RelSpec.HintCols(List.of(), List.of(), List.of(), List.of("objoid"), false),
                PgRelations::pgDescription);
        pg("pg_constraint", "oid:oid conname:name connamespace:oid contype:char condeferrable:bool "
                + "condeferred:bool conenforced:bool convalidated:bool conrelid:oid contypid:oid conindid:oid conparentid:oid "
                + "confrelid:oid confupdtype:char confdeltype:char confmatchtype:char conislocal:bool "
                + "coninhcount:int4 connoinherit:bool conperiod:bool conkey:int2[] confkey:int2[] conpfeqop:oid[] "
                + "conppeqop:oid[] conffeqop:oid[] confdelsetcols:int2[] conexclop:oid[] conbin:pg_node_tree",
                new RelSpec.HintCols(List.of(), List.of("connamespace"), List.of(),
                        List.of("conrelid", "oid", "conindid"), false), PgRelations::pgConstraint);
        pg("pg_index", "indexrelid:oid indrelid:oid indnatts:int2 indnkeyatts:int2 indisunique:bool "
                + "indnullsnotdistinct:bool indisprimary:bool indisexclusion:bool indimmediate:bool "
                + "indisclustered:bool indisvalid:bool "
                + "indcheckxmin:bool indisready:bool indislive:bool indisreplident:bool indkey:int2vector "
                + "indcollation:oidvector indclass:oidvector indoption:int2vector indexprs:pg_node_tree "
                + "indpred:pg_node_tree",
                new RelSpec.HintCols(List.of(), List.of(), List.of(), List.of("indexrelid", "indrelid"), false),
                PgRelations::pgIndex);
        pg("pg_am", "oid:oid amname:name amhandler:regproc amtype:char", RelSpec.HintCols.NONE, PgRelations::pgAm);
        pg("pg_collation", "oid:oid collname:name collnamespace:oid collowner:oid collprovider:char "
                + "collisdeterministic:bool collencoding:int4 collcollate:text collctype:text colllocale:text "
                + "collicurules:text collversion:text",
                RelSpec.HintCols.NONE, PgRelations::pgCollation);
        pg("pg_database", "oid:oid datname:name datdba:oid encoding:int4 datlocprovider:char "
                + "datistemplate:bool datallowconn:bool dathasloginevt:bool datconnlimit:int4 datfrozenxid:xid "
                + "datminmxid:xid dattablespace:oid datcollate:text datctype:text datlocale:text daticurules:text "
                + "datcollversion:text datacl:aclitem[]", RelSpec.HintCols.NONE, PgRelations::pgDatabase);
        pg("pg_roles", "rolname:name rolsuper:bool rolinherit:bool rolcreaterole:bool rolcreatedb:bool "
                + "rolcanlogin:bool rolreplication:bool rolconnlimit:int4 rolpassword:text "
                + "rolvaliduntil:timestamptz rolbypassrls:bool rolconfig:text[] oid:oid", RelSpec.HintCols.NONE,
                PgRelations::pgRoles);
        pg("pg_user", "usename:name usesysid:oid usecreatedb:bool usesuper:bool userepl:bool usebypassrls:bool "
                + "passwd:text valuntil:timestamptz useconfig:text[]", RelSpec.HintCols.NONE, PgRelations::pgUser);
        pg("pg_proc", "oid:oid proname:name pronamespace:oid proowner:oid prolang:oid procost:float4 "
                + "prorows:float4 provariadic:oid prosupport:regproc prokind:char prosecdef:bool proleakproof:bool "
                + "proisstrict:bool proretset:bool provolatile:char proparallel:char pronargs:int2 "
                + "pronargdefaults:int2 prorettype:oid proargtypes:oidvector proallargtypes:oid[] "
                + "proargmodes:text[] proargnames:text[] proargdefaults:pg_node_tree protrftypes:oid[] "
                + "prosrc:text probin:text prosqlbody:pg_node_tree proconfig:text[] proacl:aclitem[]",
                RelSpec.HintCols.NONE, PgRelations::pgProc);
        pg("pg_settings", "name:text setting:text unit:text category:text short_desc:text extra_desc:text "
                + "context:text vartype:text source:text min_val:text max_val:text enumvals:text[] boot_val:text "
                + "reset_val:text sourcefile:text sourceline:int4 pending_restart:bool", RelSpec.HintCols.NONE,
                PgRelations::pgSettings);
        pg("pg_tables", "schemaname:name tablename:name tableowner:name tablespace:name hasindexes:bool "
                + "hasrules:bool hastriggers:bool rowsecurity:bool",
                new RelSpec.HintCols(List.of("schemaname"), List.of(), List.of("tablename"), List.of(), false),
                PgRelations::pgTables);
        pg("pg_views", "schemaname:name viewname:name viewowner:name definition:text",
                new RelSpec.HintCols(List.of("schemaname"), List.of(), List.of("viewname"), List.of(), false),
                PgRelations::pgViews);
        pg("pg_matviews", "schemaname:name matviewname:name matviewowner:name tablespace:name hasindexes:bool "
                + "ispopulated:bool definition:text",
                new RelSpec.HintCols(List.of("schemaname"), List.of(), List.of("matviewname"), List.of(), false),
                PgRelations::pgMatviews);
        pg("pg_indexes", "schemaname:name tablename:name indexname:name tablespace:name indexdef:text",
                new RelSpec.HintCols(List.of("schemaname"), List.of(), List.of("tablename"), List.of(), false),
                PgRelations::pgIndexes);

        // Relations StarRocks has no data for: correct columns, no rows.
        empty("pg_inherits", "inhrelid:oid inhparent:oid inhseqno:int4 inhdetachpending:bool");
        empty("pg_enum", "oid:oid enumtypid:oid enumsortorder:float4 enumlabel:name");
        empty("pg_range", "rngtypid:oid rngsubtype:oid rngmultitypid:oid rngcollation:oid rngsubopc:oid "
                + "rngcanonical:regproc rngsubdiff:regproc");
        empty("pg_extension", "oid:oid extname:name extowner:oid extnamespace:oid extrelocatable:bool "
                + "extversion:text extconfig:oid[] extcondition:text[]");
        empty("pg_trigger", "oid:oid tgrelid:oid tgparentid:oid tgname:name tgfoid:oid tgtype:int2 tgenabled:char "
                + "tgisinternal:bool tgconstrrelid:oid tgconstrindid:oid tgconstraint:oid tgdeferrable:bool "
                + "tginitdeferred:bool tgnargs:int2 tgattr:int2vector tgargs:text tgqual:pg_node_tree "
                + "tgoldtable:name tgnewtable:name");
        empty("pg_policy", "oid:oid polname:name polrelid:oid polcmd:char polpermissive:bool polroles:oid[] "
                + "polqual:pg_node_tree polwithcheck:pg_node_tree");
        empty("pg_publication", "oid:oid pubname:name pubowner:oid puballtables:bool pubinsert:bool "
                + "pubupdate:bool pubdelete:bool pubtruncate:bool pubviaroot:bool pubgencols:char");
        empty("pg_publication_rel", "oid:oid prpubid:oid prrelid:oid prqual:pg_node_tree prattrs:int2vector");
        empty("pg_publication_namespace", "oid:oid pnpubid:oid pnnspid:oid");
        empty("pg_sequence", "seqrelid:oid seqtypid:oid seqstart:int8 seqincrement:int8 seqmax:int8 seqmin:int8 "
                + "seqcache:int8 seqcycle:bool");
        empty("pg_depend", "classid:oid objid:oid objsubid:int4 refclassid:oid refobjid:oid refobjsubid:int4 "
                + "deptype:char");
        empty("pg_statistic_ext", "oid:oid stxrelid:oid stxname:name stxnamespace:oid stxowner:oid "
                + "stxstattarget:int4 stxkeys:int2vector stxkind:text[] stxexprs:pg_node_tree");
        empty("pg_auth_members", "oid:oid roleid:oid member:oid grantor:oid admin_option:bool inherit_option:bool "
                + "set_option:bool");
        empty("pg_opclass", "oid:oid opcmethod:oid opcname:name opcnamespace:oid opcowner:oid opcfamily:oid "
                + "opcintype:oid opcdefault:bool opckeytype:oid");
        empty("pg_tablespace", "oid:oid spcname:name spcowner:oid spcacl:aclitem[] spcoptions:text[]");
        empty("pg_language", "oid:oid lanname:name lanowner:oid lanispl:bool lanpltrusted:bool lanplcallfoid:oid "
                + "laninline:oid lanvalidator:oid lanacl:aclitem[]");

        info("tables", "table_catalog:text table_schema:text table_name:text table_type:text "
                + "self_referencing_column_name:text reference_generation:text user_defined_type_catalog:text "
                + "user_defined_type_schema:text user_defined_type_name:text is_insertable_into:text "
                + "is_typed:text commit_action:text", PgRelations::isTables);
        info("columns", "table_catalog:text table_schema:text table_name:text column_name:text "
                + "ordinal_position:int4 column_default:text is_nullable:text data_type:text "
                + "character_maximum_length:int4 character_octet_length:int4 numeric_precision:int4 "
                + "numeric_precision_radix:int4 numeric_scale:int4 datetime_precision:int4 interval_type:text "
                + "collation_name:text udt_catalog:text udt_schema:text udt_name:text is_identity:text "
                + "identity_generation:text is_generated:text generation_expression:text is_updatable:text",
                PgRelations::isColumns);
        info("schemata", "catalog_name:text schema_name:text schema_owner:text default_character_set_catalog:text "
                + "default_character_set_schema:text default_character_set_name:text sql_path:text",
                PgRelations::isSchemata);
        info("views", "table_catalog:text table_schema:text table_name:text view_definition:text "
                + "check_option:text is_updatable:text is_insertable_into:text is_trigger_updatable:text "
                + "is_trigger_deletable:text is_trigger_insertable_into:text", PgRelations::isViews);
        info("table_constraints", "constraint_catalog:text constraint_schema:text constraint_name:text "
                + "table_catalog:text table_schema:text table_name:text constraint_type:text is_deferrable:text "
                + "initially_deferred:text enforced:text", PgRelations::isTableConstraints);
        info("key_column_usage", "constraint_catalog:text constraint_schema:text constraint_name:text "
                + "table_catalog:text table_schema:text table_name:text column_name:text ordinal_position:int4 "
                + "position_in_unique_constraint:int4", PgRelations::isKeyColumnUsage);
    }

    private PgRelations() {
    }

    private static void pg(String name, String cols, RelSpec.HintCols hints, RelSpec.RowSource source) {
        CATALOG.put(name, new RelSpec(PG_CATALOG, name, cols, hints, source));
    }

    private static void empty(String name, String cols) {
        pg(name, cols, RelSpec.HintCols.NONE, (b, r) -> { });
    }

    private static void info(String name, String cols, RelSpec.RowSource source) {
        INFO.put(name, new RelSpec(INFORMATION_SCHEMA, name, cols,
                new RelSpec.HintCols(List.of(), List.of(), List.of(), List.of(), false), source));
    }

    static Set<String> relationNames() {
        return CATALOG.keySet();
    }

    static java.util.Collection<RelSpec> allCatalogRelations() {
        return CATALOG.values();
    }

    static java.util.Collection<RelSpec> allInformationSchemaRelations() {
        return INFO.values();
    }

    static RelSpec catalogRelation(String name) {
        return CATALOG.get(name);
    }

    static RelSpec informationSchemaRelation(String name) {
        return INFO.get(name);
    }

    // ---- helpers -------------------------------------------------------------------------------------------------

    private static String ch(char c) {
        return String.valueOf(c);
    }

    private static List<Integer> ints(List<Integer> in) {
        return in;
    }

    private static int collationOf(PgType t) {
        switch (t.name()) {
            case "text":
            case "varchar":
            case "bpchar":
                return PgOids.COLL_DEFAULT;
            case "name":
                return PgOids.COLL_C;
            default:
                return 0;
        }
    }

    // ---- rows ----------------------------------------------------------------------------------------------------

    private static void pgType(Build b, RelSpec.Rows r) {
        for (PgType t : PgTypes.builtins()) {
            boolean array = t.category() == 'A' && PgTypes.elementOid(t.oid()) != 0;
            int elem = array ? PgTypes.elementOid(t.oid()) : 0;
            String name = t.name();
            if (!array) {
                if (name.equals("name")) {
                    elem = PgTypes.CHAR.oid();
                } else if (name.equals("int2vector")) {
                    elem = PgTypes.INT2.oid();
                } else if (name.equals("oidvector")) {
                    elem = PgTypes.OID.oid();
                }
            }
            boolean pseudo = name.equals("record") || name.equals("void") || name.equals("unknown");
            String in = array ? "array_in" : name.equals("record") ? "record_in" : name + "in";
            String out = array ? "array_out" : name.equals("record") ? "record_out" : name + "out";
            String recv = array ? "array_recv" : name.equals("record") ? "record_recv" : name + "recv";
            String send = array ? "array_send" : name.equals("record") ? "record_send" : name + "send";
            int len = t.len();
            char align = len == 1 ? 'c' : len == 2 ? 's' : len == 4 ? 'i' : len == 8 ? 'd' : 'i';
            if (name.equals("name")) {
                align = 'c';
            } else if (array || len == -1) {
                align = array ? (PgTypes.byOid(elem) != null && PgTypes.byOid(elem).len() == 8 ? 'd' : 'i') : 'i';
            }
            r.add("oid", t.oid(), "typname", name, "typnamespace", PgOids.NS_PG_CATALOG, "typowner",
                    PgOids.ROLE_SUPERUSER, "typlen", t.len(), "typbyval", t.len() > 0 && t.len() <= 8,
                    "typtype", ch(pseudo ? 'p' : 'b'), "typcategory", ch(t.category()), "typispreferred",
                    name.equals("text") || name.equals("float8") || name.equals("bool") || name.equals("timestamptz"),
                    "typisdefined", true, "typdelim", ",", "typelem", elem, "typarray", array ? 0 : t.arrayOid(),
                    "typinput", PgFunctions.procNameOid(in), "typoutput", PgFunctions.procNameOid(out),
                    "typreceive", PgFunctions.procNameOid(recv), "typsend", PgFunctions.procNameOid(send),
                    "typalign", ch(align), "typstorage", ch(len > 0 && len <= 8 && !array ? 'p' : 'x'),
                    "typbasetype", 0, "typtypmod", -1, "typndims", 0, "typcollation",
                    array ? 0 : collationOf(t));
        }
        if (b.noUserObjects()) {
            return;
        }
        for (CatalogSnapshot.Rel rel : b.snapshot().rels) {
            if (rel.relkind == 'v' || rel.relkind == 'm' || rel.relkind == 'r') {
                r.add("oid", rel.rowTypeOid, "typname", rel.name, "typnamespace", rel.ns.oid(), "typowner",
                        PgOids.ROLE_SUPERUSER, "typlen", -1, "typtype", "c", "typcategory", "C", "typisdefined", true,
                        "typdelim", ",", "typrelid", rel.oid, "typinput", PgFunctions.procNameOid("record_in"),
                        "typoutput", PgFunctions.procNameOid("record_out"), "typreceive",
                        PgFunctions.procNameOid("record_recv"), "typsend", PgFunctions.procNameOid("record_send"),
                        "typalign", "d", "typstorage", "x", "typtypmod", -1);
            }
        }
    }

    private static void pgNamespace(Build b, RelSpec.Rows r) {
        r.add("oid", PgOids.NS_PG_CATALOG, "nspname", PG_CATALOG, "nspowner", PgOids.ROLE_SUPERUSER);
        r.add("oid", PgOids.NS_INFORMATION_SCHEMA, "nspname", INFORMATION_SCHEMA, "nspowner",
                PgOids.ROLE_SUPERUSER);
        boolean realPublic = CompatMetadata.getDatabase(b.ctx, b.catalog, "public").isPresent();
        if (!realPublic) {
            r.add("oid", PgOids.NS_PUBLIC, "nspname", "public", "nspowner", PgOids.ROLE_SUPERUSER);
        }
        if (b.noUserObjects()) {
            return;
        }
        for (CatalogSnapshot.Ns ns : b.snapshot().namespaces) {
            r.add("oid", ns.oid(), "nspname", ns.name(), "nspowner", PgOids.ROLE_SUPERUSER);
        }
    }

    private static void pgClass(Build b, RelSpec.Rows r) {
        if (b.noUserObjects()) {
            return;
        }
        for (CatalogSnapshot.Rel rel : b.snapshot().rels) {
            List<Column> cols = rel.columns();
            r.add("oid", rel.oid, "relname", rel.name, "relnamespace", rel.ns.oid(), "reltype", rel.rowTypeOid,
                    "relowner", PgOids.ROLE_SUPERUSER, "relam", rel.relkind == 'v' ? 0 : PgOids.AM_HEAP,
                    "relfilenode", rel.oid, "relhasindex", rel.hasPrimaryKey(), "relpersistence", "p", "relkind",
                    ch(rel.relkind), "relnatts", cols.size(), "relispopulated", true, "relreplident", "d");
            if (rel.hasPrimaryKey()) {
                r.add("oid", rel.pkIndexOid, "relname", rel.pkIndexName(), "relnamespace", rel.ns.oid(), "relowner",
                        PgOids.ROLE_SUPERUSER, "relam", PgOids.AM_BTREE, "relfilenode", rel.pkIndexOid,
                        "relpersistence", "p", "relkind", "i", "relnatts", rel.pkAttnums().size(),
                        "relispopulated", true, "relreplident", "n");
            }
        }
    }

    private static void pgAttribute(Build b, RelSpec.Rows r) {
        if (b.noUserObjects()) {
            return;
        }
        for (CatalogSnapshot.Rel rel : b.snapshot().rels) {
            List<Column> cols = rel.columns();
            for (int i = 0; i < cols.size(); i++) {
                Column c = cols.get(i);
                PgType t = PgTypes.forStarRocks(c.getType());
                char storage = t.len() > 0 && t.len() <= 8 ? 'p' : 'x';
                r.add("attrelid", rel.oid, "attname", c.getName(), "atttypid", t.oid(), "attstattarget", -1,
                        "attlen", t.len(), "attnum", i + 1, "atttypmod", PgTypes.typmod(c.getType()), "attbyval",
                        t.len() > 0 && t.len() <= 8, "attalign", t.len() == 8 ? "d" : t.len() == 1 ? "c" : "i",
                        "attstorage", ch(storage), "attcompression", "", "attnotnull", !c.isAllowNull(),
                        "atthasdef", hasDefault(c), "attidentity", "", "attgenerated", "", "attislocal", true,
                        "attcollation", collationOf(t));
            }
        }
    }

    private static boolean hasDefault(Column c) {
        return defaultText(c) != null;
    }

    /** The default as PG's pg_get_expr would print it, or null. */
    static String defaultText(Column c) {
        String expr = c.getDefaultExpr() == null ? null : c.getDefaultExpr().getExpr();
        if (expr != null && !expr.isEmpty()) {
            return expr;
        }
        String v = c.getDefaultValue();
        if (v == null) {
            return null;
        }
        PgType t = PgTypes.forStarRocks(c.getType());
        if (t.category() == 'S' || t.category() == 'D') {
            return "'" + v.replace("'", "''") + "'::" + PgFormat.baseName(t);
        }
        return v;
    }

    private static void pgAttrdef(Build b, RelSpec.Rows r) {
        if (b.noUserObjects()) {
            return;
        }
        for (CatalogSnapshot.Rel rel : b.snapshot().rels) {
            List<Column> cols = rel.columns();
            for (int i = 0; i < cols.size(); i++) {
                String def = defaultText(cols.get(i));
                if (def != null) {
                    r.add("oid", PgOids.hash("def:" + rel.oid + "." + (i + 1)), "adrelid", rel.oid, "adnum", i + 1,
                            "adbin", def);
                }
            }
        }
    }

    private static void pgDescription(Build b, RelSpec.Rows r) {
        if (b.noUserObjects()) {
            return;
        }
        int classOid = PgOids.catalogRelation("pg_class");
        for (CatalogSnapshot.Rel rel : b.snapshot().rels) {
            String comment = rel.table.getComment();
            if (comment != null && !comment.isEmpty()) {
                r.add("objoid", rel.oid, "classoid", classOid, "objsubid", 0, "description", comment);
            }
            List<Column> cols = rel.columns();
            for (int i = 0; i < cols.size(); i++) {
                String cc = cols.get(i).getComment();
                if (cc != null && !cc.isEmpty()) {
                    r.add("objoid", rel.oid, "classoid", classOid, "objsubid", i + 1, "description", cc);
                }
            }
        }
    }

    private static void pgConstraint(Build b, RelSpec.Rows r) {
        if (b.noUserObjects()) {
            return;
        }
        for (CatalogSnapshot.Rel rel : b.snapshot().rels) {
            if (rel.hasPrimaryKey()) {
                r.add("oid", rel.pkConstraintOid, "conname", rel.pkIndexName(), "connamespace", rel.ns.oid(),
                        "contype", "p", "conenforced", true, "convalidated", true, "conrelid", rel.oid,
                        "conindid", rel.pkIndexOid,
                        "confupdtype", "a", "confdeltype", "a", "confmatchtype", "s", "conislocal", true,
                        "connoinherit", true, "conkey", ints(rel.pkAttnums()));
            }
        }
    }

    private static void pgIndex(Build b, RelSpec.Rows r) {
        if (b.noUserObjects()) {
            return;
        }
        for (CatalogSnapshot.Rel rel : b.snapshot().rels) {
            if (rel.hasPrimaryKey()) {
                List<Integer> keys = rel.pkAttnums();
                List<Integer> zeros = new ArrayList<>();
                for (int i = 0; i < keys.size(); i++) {
                    zeros.add(0);
                }
                r.add("indexrelid", rel.pkIndexOid, "indrelid", rel.oid, "indnatts", keys.size(), "indnkeyatts",
                        keys.size(), "indisunique", true, "indisprimary", true, "indimmediate", true,
                        "indisvalid", true, "indisready", true, "indislive", true, "indkey", keys,
                        "indcollation", zeros, "indclass", zeros, "indoption", zeros);
            }
        }
    }

    private static void pgAm(Build b, RelSpec.Rows r) {
        r.add("oid", PgOids.AM_HEAP, "amname", "heap", "amhandler", PgFunctions.procNameOid("heap_tableam_handler"),
                "amtype", "t");
        r.add("oid", PgOids.AM_BTREE, "amname", "btree", "amhandler", PgFunctions.procNameOid("bthandler"),
                "amtype", "i");
    }

    private static void pgCollation(Build b, RelSpec.Rows r) {
        r.add("oid", PgOids.COLL_DEFAULT, "collname", "default", "collnamespace", PgOids.NS_PG_CATALOG, "collowner",
                PgOids.ROLE_SUPERUSER, "collprovider", "d", "collisdeterministic", true, "collencoding", -1);
        r.add("oid", PgOids.COLL_C, "collname", "C", "collnamespace", PgOids.NS_PG_CATALOG, "collowner",
                PgOids.ROLE_SUPERUSER, "collprovider", "c", "collisdeterministic", true, "collencoding", -1,
                "collcollate", "C", "collctype", "C");
        r.add("oid", PgOids.COLL_POSIX, "collname", "POSIX", "collnamespace", PgOids.NS_PG_CATALOG, "collowner",
                PgOids.ROLE_SUPERUSER, "collprovider", "c", "collisdeterministic", true, "collencoding", -1,
                "collcollate", "POSIX", "collctype", "POSIX");
    }

    private static void pgDatabase(Build b, RelSpec.Rows r) {
        List<String> catalogs = new ArrayList<>(CompatMetadata.listCatalogs());
        if (!catalogs.contains("default_catalog")) {
            catalogs.add("default_catalog");     // the internal catalog is not part of the external catalog list
        }
        catalogs.sort(String::compareTo);
        for (String c : catalogs) {
            if (!PgOids.isInternalCatalog(c) && !CompatWs4Auth.isCatalogVisible(b.ctx, c)) {
                continue;
            }
            r.add("oid", PgOids.catalog(c), "datname", c, "datdba", PgOids.ROLE_SUPERUSER, "encoding", 6,
                    "datlocprovider", "c", "datcollate", "en_US.UTF-8", "datctype", "en_US.UTF-8",
                    "datallowconn", true, "datconnlimit", -1,
                    "datminmxid", 1, "dattablespace", 1663);
        }
    }

    private static void pgRoles(Build b, RelSpec.Rows r) {
        String me = b.ctx.getQualifiedUser();
        boolean superMe = CompatWs4Auth.isSuperuser(b.ctx);
        for (String name : CompatWs4Auth.visibleUsers(b.ctx)) {
            boolean sup = name.equals("root") || (name.equals(me) && superMe);
            r.add("rolname", name, "rolsuper", sup, "rolinherit", true, "rolcreaterole", sup, "rolcreatedb", sup,
                    "rolcanlogin", true, "rolconnlimit", -1, "rolpassword", "********", "rolbypassrls", sup,
                    "oid", PgOids.role(name));
        }
    }

    private static void pgUser(Build b, RelSpec.Rows r) {
        String me = b.ctx.getQualifiedUser();
        boolean superMe = CompatWs4Auth.isSuperuser(b.ctx);
        for (String name : CompatWs4Auth.visibleUsers(b.ctx)) {
            boolean sup = name.equals("root") || (name.equals(me) && superMe);
            r.add("usename", name, "usesysid", PgOids.role(name), "usecreatedb", sup, "usesuper", sup,
                    "usebypassrls", sup, "passwd", "********");
        }
    }

    private static void pgProc(Build b, RelSpec.Rows r) {
        List<PgFunctions.Sig> sigs = PgFunctions.catalogFunctions();
        for (int i = 0; i < sigs.size(); i++) {
            PgFunctions.Sig s = sigs.get(i);
            List<Integer> args = new ArrayList<>();
            for (PgType a : s.args()) {
                args.add(a.oid());
            }
            r.add("oid", PgOids.function(i), "proname", s.name(), "pronamespace", PgOids.NS_PG_CATALOG, "proowner",
                    PgOids.ROLE_SUPERUSER, "prolang", 12, "procost", 1.0, "prokind", "f", "provolatile",
                    s.volatility(), "proparallel", "s", "pronargs", s.args().size(), "prorettype", s.ret().oid(),
                    "proargtypes", args, "prosrc", s.name());
        }
    }

    private static void pgSettings(Build b, RelSpec.Rows r) {
        for (PgSettingsRegistryImpl.Described d : PgSettingsRegistryImpl.describe(b.session)) {
            r.add("name", d.name(), "setting", d.value(), "unit", d.unit(), "category", d.category(), "short_desc",
                    d.description(), "context", d.context(), "vartype", d.vartype(), "source", d.source(),
                    "boot_val", d.bootVal(), "reset_val", d.bootVal());
        }
    }

    private static void pgTables(Build b, RelSpec.Rows r) {
        if (b.noUserObjects()) {
            return;
        }
        for (CatalogSnapshot.Rel rel : b.snapshot().rels) {
            if (rel.relkind == 'r') {
                r.add("schemaname", rel.ns.name(), "tablename", rel.name, "tableowner", "root", "hasindexes",
                        rel.hasPrimaryKey());
            }
        }
    }

    private static void pgViews(Build b, RelSpec.Rows r) {
        if (b.noUserObjects()) {
            return;
        }
        for (CatalogSnapshot.Rel rel : b.snapshot().rels) {
            if (rel.relkind == 'v') {
                r.add("schemaname", rel.ns.name(), "viewname", rel.name, "viewowner", "root", "definition",
                        viewDefinition(rel.table));
            }
        }
    }

    private static void pgMatviews(Build b, RelSpec.Rows r) {
        if (b.noUserObjects()) {
            return;
        }
        for (CatalogSnapshot.Rel rel : b.snapshot().rels) {
            if (rel.relkind == 'm') {
                r.add("schemaname", rel.ns.name(), "matviewname", rel.name, "matviewowner", "root", "ispopulated",
                        true, "definition", viewDefinition(rel.table));
            }
        }
    }

    static String viewDefinition(Table table) {
        if (table instanceof View v) {
            return v.getInlineViewDef();
        }
        if (table instanceof MaterializedView mv) {
            return mv.getViewDefineSql();
        }
        return null;
    }

    private static void pgIndexes(Build b, RelSpec.Rows r) {
        if (b.noUserObjects()) {
            return;
        }
        for (CatalogSnapshot.Rel rel : b.snapshot().rels) {
            if (rel.hasPrimaryKey()) {
                r.add("schemaname", rel.ns.name(), "tablename", rel.name, "indexname", rel.pkIndexName(),
                        "indexdef", indexDef(rel));
            }
        }
    }

    static String indexDef(CatalogSnapshot.Rel rel) {
        return "CREATE UNIQUE INDEX " + rel.pkIndexName() + " ON " + rel.ns.name() + "." + rel.name
                + " USING btree (" + String.join(", ", rel.pkColumnNames()) + ")";
    }

    // ---- information_schema ----------------------------------------------------------------------------------------

    private static void isTables(Build b, RelSpec.Rows r) {
        for (CatalogSnapshot.Rel rel : b.snapshot().rels) {
            boolean view = rel.relkind == 'v' || rel.relkind == 'm';
            r.add("table_catalog", b.catalog, "table_schema", rel.ns.name(), "table_name", rel.name, "table_type",
                    view ? "VIEW" : "BASE TABLE", "is_insertable_into", view ? "NO" : "YES", "is_typed", "NO");
        }
    }

    private static void isColumns(Build b, RelSpec.Rows r) {
        for (CatalogSnapshot.Rel rel : b.snapshot().rels) {
            List<Column> cols = rel.columns();
            for (int i = 0; i < cols.size(); i++) {
                Column c = cols.get(i);
                PgType t = PgTypes.forStarRocks(c.getType());
                int typmod = PgTypes.typmod(c.getType());
                Integer charLen = (t == PgTypes.VARCHAR || t == PgTypes.BPCHAR) && typmod > 4 ? typmod - 4 : null;
                Integer precision = null;
                Integer scale = null;
                Integer radix = null;
                if (t == PgTypes.NUMERIC && typmod >= 4) {
                    precision = (typmod - 4) >> 16;
                    scale = (typmod - 4) & 0xffff;
                    radix = 10;
                } else if (t == PgTypes.INT2 || t == PgTypes.INT4 || t == PgTypes.INT8) {
                    precision = t.len() * 8;
                    scale = 0;
                    radix = 2;
                } else if (t == PgTypes.FLOAT4 || t == PgTypes.FLOAT8) {
                    precision = t == PgTypes.FLOAT4 ? 24 : 53;
                    radix = 2;
                }
                boolean datetime = t == PgTypes.TIMESTAMP || t == PgTypes.TIME;
                r.add("table_catalog", b.catalog, "table_schema", rel.ns.name(), "table_name", rel.name,
                        "column_name", c.getName(), "ordinal_position", i + 1, "column_default", defaultText(c),
                        "is_nullable", c.isAllowNull() ? "YES" : "NO", "data_type",
                        PgFormat.informationSchemaType(t), "character_maximum_length", charLen,
                        "character_octet_length", charLen == null ? null : charLen * 4, "numeric_precision",
                        precision, "numeric_precision_radix", radix, "numeric_scale", scale,
                        "datetime_precision", datetime ? 6 : null, "udt_catalog", b.catalog, "udt_schema",
                        PG_CATALOG, "udt_name", t.name(), "is_identity", "NO", "is_generated", "NEVER",
                        "is_updatable", rel.relkind == 'r' ? "YES" : "NO");
            }
        }
    }

    private static void isSchemata(Build b, RelSpec.Rows r) {
        r.add("catalog_name", b.catalog, "schema_name", PG_CATALOG, "schema_owner", "root");
        r.add("catalog_name", b.catalog, "schema_name", INFORMATION_SCHEMA, "schema_owner", "root");
        if (CompatMetadata.getDatabase(b.ctx, b.catalog, "public").isEmpty()) {
            r.add("catalog_name", b.catalog, "schema_name", "public", "schema_owner", "root");
        }
        for (CatalogSnapshot.Ns ns : b.snapshot().namespaces) {
            r.add("catalog_name", b.catalog, "schema_name", ns.name(), "schema_owner", "root");
        }
    }

    private static void isViews(Build b, RelSpec.Rows r) {
        for (CatalogSnapshot.Rel rel : b.snapshot().rels) {
            if (rel.relkind == 'v' || rel.relkind == 'm') {
                r.add("table_catalog", b.catalog, "table_schema", rel.ns.name(), "table_name", rel.name,
                        "view_definition", viewDefinition(rel.table), "check_option", "NONE", "is_updatable", "NO",
                        "is_insertable_into", "NO", "is_trigger_updatable", "NO", "is_trigger_deletable", "NO",
                        "is_trigger_insertable_into", "NO");
            }
        }
    }

    private static void isTableConstraints(Build b, RelSpec.Rows r) {
        for (CatalogSnapshot.Rel rel : b.snapshot().rels) {
            if (rel.hasPrimaryKey()) {
                r.add("constraint_catalog", b.catalog, "constraint_schema", rel.ns.name(), "constraint_name",
                        rel.pkIndexName(), "table_catalog", b.catalog, "table_schema", rel.ns.name(), "table_name",
                        rel.name, "constraint_type", "PRIMARY KEY", "is_deferrable", "NO", "initially_deferred",
                        "NO", "enforced", "YES");
            }
        }
    }

    private static void isKeyColumnUsage(Build b, RelSpec.Rows r) {
        for (CatalogSnapshot.Rel rel : b.snapshot().rels) {
            if (rel.hasPrimaryKey()) {
                List<String> names = rel.pkColumnNames();
                for (int i = 0; i < names.size(); i++) {
                    r.add("constraint_catalog", b.catalog, "constraint_schema", rel.ns.name(), "constraint_name",
                            rel.pkIndexName(), "table_catalog", b.catalog, "table_schema", rel.ns.name(),
                            "table_name", rel.name, "column_name", names.get(i), "ordinal_position", i + 1);
                }
            }
        }
    }
}
