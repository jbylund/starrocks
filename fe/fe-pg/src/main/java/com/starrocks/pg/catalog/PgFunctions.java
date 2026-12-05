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

import com.starrocks.common.Version;
import com.starrocks.pg.api.PgConfig;
import com.starrocks.pg.api.PgSession;
import com.starrocks.pg.api.PgSetting;
import com.starrocks.pg.api.PgSqlException;
import com.starrocks.pg.api.PgType;
import com.starrocks.pg.api.PgTypes;
import com.starrocks.pg.compat.CompatMetadata;
import com.starrocks.pg.compat.CompatWs4Auth;
import com.starrocks.sql.analyzer.SemanticException;
import com.starrocks.sql.ast.expression.ArithmeticExpr;
import com.starrocks.sql.ast.expression.ArrayExpr;
import com.starrocks.sql.ast.expression.BinaryPredicate;
import com.starrocks.sql.ast.expression.BinaryType;
import com.starrocks.sql.ast.expression.CaseExpr;
import com.starrocks.sql.ast.expression.CaseWhenClause;
import com.starrocks.sql.ast.expression.CastExpr;
import com.starrocks.sql.ast.expression.CompoundPredicate;
import com.starrocks.sql.ast.expression.Expr;
import com.starrocks.sql.ast.expression.FunctionCallExpr;
import com.starrocks.sql.ast.expression.InPredicate;
import com.starrocks.sql.ast.expression.IntLiteral;
import com.starrocks.type.ArrayType;
import com.starrocks.type.IntegerType;
import com.starrocks.type.StringType;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * The catalog and session functions of {@code PgCatalogProvider.resolveFunction}. Constant answers are literals;
 * functions over column values become CASE or IN expressions over the OIDs known at analysis time, which the stock
 * BE evaluates.
 *
 * <p>Errors carry the {@code [pg:SSSSS]} marker so WS2 can report the SQLSTATE.
 */
final class PgFunctions {
    private static final Logger LOG = LogManager.getLogger(PgFunctions.class);

    /** Upper bound of WHEN branches a single function expansion may emit. */
    static final int MAX_EXPANSION = 5000;

    /** A catalog function as pg_proc lists it. */
    record Sig(String name, PgType ret, List<PgType> args, String volatility) {
    }

    private static final List<Sig> SIGS = new ArrayList<>();

    static {
        sig("version", PgTypes.TEXT);
        sig("current_database", PgTypes.NAME);
        sig("current_schema", PgTypes.NAME);
        sig("current_schemas", byName("_text"), PgTypes.BOOL);
        sig("pg_backend_pid", PgTypes.INT4);
        sig("current_setting", PgTypes.TEXT, PgTypes.TEXT);
        sig("current_setting", PgTypes.TEXT, PgTypes.TEXT, PgTypes.BOOL);
        sig("set_config", PgTypes.TEXT, PgTypes.TEXT, PgTypes.TEXT, PgTypes.BOOL);
        sig("pg_encoding_to_char", PgTypes.NAME, PgTypes.INT4);
        sig("format_type", PgTypes.TEXT, PgTypes.OID, PgTypes.INT4);
        sig("pg_get_userbyid", PgTypes.NAME, PgTypes.OID);
        sig("pg_table_size", PgTypes.INT8, PgTypes.OID);
        sig("pg_relation_size", PgTypes.INT8, PgTypes.OID);
        sig("pg_total_relation_size", PgTypes.INT8, PgTypes.OID);
        sig("pg_indexes_size", PgTypes.INT8, PgTypes.OID);
        sig("pg_size_pretty", PgTypes.TEXT, PgTypes.INT8);
        sig("pg_table_is_visible", PgTypes.BOOL, PgTypes.OID);
        sig("pg_type_is_visible", PgTypes.BOOL, PgTypes.OID);
        sig("pg_function_is_visible", PgTypes.BOOL, PgTypes.OID);
        sig("obj_description", PgTypes.TEXT, PgTypes.OID, PgTypes.NAME);
        sig("col_description", PgTypes.TEXT, PgTypes.OID, PgTypes.INT4);
        sig("shobj_description", PgTypes.TEXT, PgTypes.OID, PgTypes.NAME);
        sig("pg_get_expr", PgTypes.TEXT, PgTypes.TEXT, PgTypes.OID);
        sig("pg_get_constraintdef", PgTypes.TEXT, PgTypes.OID);
        sig("pg_get_indexdef", PgTypes.TEXT, PgTypes.OID);
        sig("pg_get_viewdef", PgTypes.TEXT, PgTypes.OID);
        sig("pg_get_serial_sequence", PgTypes.TEXT, PgTypes.TEXT, PgTypes.TEXT);
        sig("pg_relation_is_publishable", PgTypes.BOOL, PgTypes.OID);
        sig("has_table_privilege", PgTypes.BOOL, PgTypes.TEXT, PgTypes.TEXT);
        sig("has_schema_privilege", PgTypes.BOOL, PgTypes.TEXT, PgTypes.TEXT);
        sig("has_database_privilege", PgTypes.BOOL, PgTypes.TEXT, PgTypes.TEXT);
        sig("to_regclass", PgTypes.REGCLASS, PgTypes.TEXT);
        sig("to_regtype", PgTypes.REGTYPE, PgTypes.TEXT);
    }

    private static PgType byName(String n) {
        return PgTypes.byName(n);
    }

    private static void sig(String name, PgType ret, PgType... args) {
        SIGS.add(new Sig(name, ret, List.of(args), "s"));
    }

    private PgFunctions() {
    }

    static List<Sig> catalogFunctions() {
        return SIGS;
    }

    static List<String> catalogFunctionNames() {
        List<String> names = new ArrayList<>();
        for (Sig s : SIGS) {
            names.add(s.name());
        }
        return names;
    }

    /** OID of a function by name: its pg_proc row when it has one, otherwise a stable value below 16384. */
    static int procNameOid(String name) {
        for (int i = 0; i < SIGS.size(); i++) {
            if (SIGS.get(i).name().equals(name)) {
                return PgOids.function(i);
            }
        }
        return 12000 + Math.floorMod(PgOids.hash("proc:" + name), 4000);
    }

    // ---- errors ----------------------------------------------------------------------------------------------------

    static SemanticException error(String sqlState, String message) {
        return new SemanticException("[pg:" + sqlState + "] " + message);
    }

    // ---- entry point -----------------------------------------------------------------------------------------------

    static Optional<Expr> resolve(String rawName, List<Expr> args, PgSession session) {
        String name = rawName.toLowerCase(Locale.ROOT);
        if (name.startsWith("pg_catalog.")) {
            name = name.substring("pg_catalog.".length());
        }
        int n = args.size();
        switch (name) {
            case "version":
                return Optional.of(Lit.str("PostgreSQL " + PgConfig.get().serverVersion() + " on StarRocks "
                        + Version.STARROCKS_VERSION));
            case "current_database":
                return Optional.of(Lit.str(session.currentCatalog()));
            case "current_schema":
                return Optional.of(Lit.str(effectiveSchema(session)));
            case "current_schemas":
                return Optional.of(currentSchemas(session, n > 0 ? Lit.constBool(args.get(0)) : Boolean.TRUE));
            case "current_user":
            case "session_user":
            case "user":
                return Optional.of(Lit.str(session.context().getQualifiedUser()));
            case "pg_backend_pid":
                return Optional.of(Lit.oid(session.context().getConnectionId()));
            case "current_setting":
                return n >= 1 ? Optional.of(currentSetting(session, args)) : Optional.empty();
            case "set_config":
                return n == 3 ? Optional.of(setConfig(session, args)) : Optional.empty();
            case "pg_encoding_to_char":
                return n == 1 ? Optional.of(Lit.lookup(args.get(0), encodings(), StringType.STRING,
                        k -> Lit.str(""))) : Optional.empty();
            case "format_type":
                return n == 2 ? Optional.of(formatType(args.get(0), args.get(1))) : Optional.empty();
            case "pg_get_userbyid":
                return n == 1 ? Optional.of(userById(session, args.get(0))) : Optional.empty();
            case "pg_table_is_visible":
                return n == 1 ? Optional.of(tableIsVisible(session, args.get(0))) : Optional.empty();
            case "pg_type_is_visible":
                return n == 1 ? Optional.of(typeIsVisible(session, args.get(0))) : Optional.empty();
            case "pg_function_is_visible":
                return n == 1 ? Optional.of(Lit.bool(true)) : Optional.empty();
            case "pg_relation_is_publishable":
                return n == 1 ? Optional.of(Lit.bool(false)) : Optional.empty();
            case "obj_description":
                return n >= 1 && n <= 2 ? Optional.of(objDescription(session, args.get(0))) : Optional.empty();
            case "col_description":
                return n == 2 ? Optional.of(colDescription(session, args.get(0), args.get(1))) : Optional.empty();
            case "shobj_description":
            case "pg_get_serial_sequence":
            case "pg_get_triggerdef":
            case "pg_get_statisticsobjdef_columns":
            case "pg_get_function_result":
            case "pg_get_function_arguments":
                return Optional.of(Lit.of(null, StringType.STRING));
            case "pg_get_expr":
                return n >= 1 ? Optional.of(new CastExpr(StringType.STRING, args.get(0).clone())) : Optional.empty();
            case "pg_get_constraintdef":
                return n >= 1 ? Optional.of(constraintDef(session, args.get(0))) : Optional.empty();
            case "pg_get_indexdef":
                return n >= 1 ? Optional.of(indexDef(session, args)) : Optional.empty();
            case "pg_get_viewdef":
                return n >= 1 ? Optional.of(viewDef(session, args.get(0))) : Optional.empty();
            case "has_table_privilege":
            case "has_column_privilege":
            case "has_any_column_privilege":
                return n >= 2 ? Optional.of(hasTablePrivilege(session, args)) : Optional.empty();
            case "has_schema_privilege":
                return n >= 2 ? Optional.of(hasSchemaPrivilege(session, args)) : Optional.empty();
            case "has_database_privilege":
                return n >= 2 ? Optional.of(hasDatabasePrivilege(session, args)) : Optional.empty();
            case "regclass":
            case "to_regclass":
                return n == 1 ? Optional.of(regclass(session, args.get(0), name.startsWith("to_"))) : Optional.empty();
            case "regtype":
            case "to_regtype":
                return n == 1 ? Optional.of(regtype(args.get(0), name.startsWith("to_"))) : Optional.empty();
            case "regproc":
                return n == 1 ? Optional.of(regproc(args.get(0))) : Optional.empty();
            case "regnamespace":
                return n == 1 ? Optional.of(regnamespace(session, args.get(0))) : Optional.empty();
            case "pg_table_size":
            case "pg_relation_size":
            case "pg_total_relation_size":
                return n >= 1 ? Optional.of(relationSize(session, args.get(0))) : Optional.empty();
            case "pg_indexes_size":
                return n == 1 ? Optional.of(Lit.of(0L, IntegerType.BIGINT)) : Optional.empty();
            case "pg_size_pretty":
                return n == 1 ? Optional.of(sizePretty(args.get(0))) : Optional.empty();
            case "json_build_object":
            case "jsonb_build_object":
                return n % 2 == 0 ? Optional.of(new FunctionCallExpr("json_object", cloneAll(args)))
                        : Optional.empty();
            case "json_build_array":
            case "jsonb_build_array":
                return Optional.of(new FunctionCallExpr("json_array", cloneAll(args)));
            case "regclass_name":
                return n == 1 ? Optional.of(regclassName(session, args.get(0))) : Optional.empty();
            case "regtype_name":
                return n == 1 ? Optional.of(regtypeName(args.get(0))) : Optional.empty();
            case "regproc_name":
                return n == 1 ? Optional.of(regprocName(args.get(0))) : Optional.empty();
            case "regnamespace_name":
                return n == 1 ? Optional.of(regnamespaceName(session, args.get(0))) : Optional.empty();
            default:
                return Optional.empty();
        }
    }

    // ---- session functions -----------------------------------------------------------------------------------------

    /**
     * The schemas on the session's search path that exist and are visible, current database first. A PG client
     * connects without a StarRocks database, so the default {@code "$user", public} path decides: {@code public}
     * resolves to the database of that name when there is one.
     */
    static List<String> searchSchemas(PgSession session) {
        List<String> out = new ArrayList<>();
        String cur = session.currentSchema();
        if (cur != null && !cur.isEmpty()) {
            out.add(cur);
        }
        String path = PgSettingsRegistryImpl.INSTANCE.get(session, "search_path").orElse("");
        for (String raw : path.split(",")) {
            String e = raw.trim();
            if (e.length() > 1 && e.startsWith("\"") && e.endsWith("\"")) {
                e = e.substring(1, e.length() - 1);
            }
            if (e.equals("$user")) {
                e = session.context().getQualifiedUser();
            }
            if (e == null || e.isEmpty() || e.equals("pg_catalog") || out.contains(e)) {
                continue;
            }
            if (CompatMetadata.getDatabase(session.context(), session.currentCatalog(), e).isPresent()
                    && CompatMetadata.isDatabaseVisible(session.context(), session.currentCatalog(), e)) {
                out.add(e);
            }
        }
        return out;
    }

    /** {@code current_schema()}: the first of {@link #searchSchemas}, or null. */
    static String effectiveSchema(PgSession session) {
        List<String> all = searchSchemas(session);
        return all.isEmpty() ? null : all.get(0);
    }

    private static Expr currentSchemas(PgSession session, Boolean includeImplicit) {
        List<Expr> items = new ArrayList<>();
        if (Boolean.TRUE.equals(includeImplicit)) {
            items.add(Lit.str("pg_catalog"));
        }
        for (String schema : searchSchemas(session)) {
            items.add(Lit.str(schema));
        }
        return new ArrayExpr(new ArrayType(StringType.STRING), items);
    }

    private static Expr currentSetting(PgSession session, List<Expr> args) {
        PgSettingsRegistryImpl reg = PgSettingsRegistryImpl.INSTANCE;
        boolean missingOk = args.size() > 1 && Boolean.TRUE.equals(Lit.constBool(args.get(1)));
        String name = Lit.constString(args.get(0));
        if (name != null) {
            Optional<String> v = reg.get(session, name);
            if (v.isEmpty() && !missingOk) {
                throw error("42704", "unrecognized configuration parameter \"" + name + "\"");
            }
            return Lit.str(v.orElse(null));
        }
        List<CaseWhenClause> whens = new ArrayList<>();
        for (PgSetting s : reg.all(session)) {
            whens.add(new CaseWhenClause(Lit.str(s.name().toLowerCase(Locale.ROOT)), Lit.str(s.value())));
        }
        return new CaseExpr(new FunctionCallExpr("lower", List.of(args.get(0).clone())), whens,
                Lit.of(null, StringType.STRING));
    }

    private static Expr setConfig(PgSession session, List<Expr> args) {
        String name = Lit.constString(args.get(0));
        String value = Lit.constString(args.get(1));
        if (name == null || value == null) {
            throw error("0A000", "set_config requires constant arguments");
        }
        try {
            PgSettingsRegistryImpl.INSTANCE.set(session, name, value);
        } catch (PgSqlException e) {
            throw error(e.sqlState(), e.getMessage());
        }
        return Lit.str(PgSettingsRegistryImpl.INSTANCE.get(session, name).orElse(value));
    }

    private static Map<Long, String> encodings() {
        Map<Long, String> m = new LinkedHashMap<>();
        m.put(0L, "SQL_ASCII");
        m.put(6L, "UTF8");
        m.put(8L, "LATIN1");
        return m;
    }

    // ---- types -----------------------------------------------------------------------------------------------------

    private static Expr formatType(Expr oid, Expr typmod) {
        Long o = Lit.constLong(oid);
        Long m = Lit.isNull(typmod) ? Long.valueOf(-1) : Lit.constLong(typmod);
        if (o != null && m != null) {
            return Lit.str(PgFormat.formatType(o.intValue(), m.intValue()));
        }
        if (Lit.isNull(oid)) {
            return Lit.of(null, StringType.STRING);
        }
        List<CaseWhenClause> whens = new ArrayList<>();
        for (PgType t : PgTypes.builtins()) {
            if (o != null && t.oid() != o) {
                continue;
            }
            Expr then;
            switch (t.name()) {
                case "varchar":
                    then = modified(typmod, "character varying", t);
                    break;
                case "bpchar":
                    then = modified(typmod, "character", t);
                    break;
                case "numeric":
                    then = numeric(typmod);
                    break;
                default:
                    then = Lit.str(PgFormat.formatType(t.oid(), -1));
            }
            whens.add(new CaseWhenClause(Lit.oid(t.oid()), then));
        }
        Expr unknown = Lit.str("???");
        if (o != null) {
            return whens.isEmpty() ? unknown : whens.get(0).getThenExpr();
        }
        whens.add(new CaseWhenClause(Lit.oid(0), Lit.str("-")));
        return new CaseExpr(oid.clone(), whens, unknown);
    }

    /** {@code IF(typmod > 4, concat(base, '(', typmod - 4, ')'), noModifier)}. */
    private static Expr modified(Expr typmod, String base, PgType t) {
        Expr plain = Lit.str(PgFormat.formatType(t.oid(), -1));
        Expr len = new CastExpr(StringType.STRING, new ArithmeticExpr(ArithmeticExpr.Operator.SUBTRACT,
                typmod.clone(), Lit.oid(4)));
        Expr withLen = new FunctionCallExpr("concat", List.of(Lit.str(base + "("), len, Lit.str(")")));
        return new FunctionCallExpr("if", List.of(gt4(typmod), withLen, plain));
    }

    private static Expr numeric(Expr typmod) {
        Expr m = new ArithmeticExpr(ArithmeticExpr.Operator.SUBTRACT, typmod.clone(), Lit.oid(4));
        Expr p = new CastExpr(StringType.STRING,
                new FunctionCallExpr("bit_shift_right", List.of(m.clone(), Lit.oid(16))));
        Expr s = new CastExpr(StringType.STRING, new FunctionCallExpr("bitand", List.of(m.clone(), Lit.oid(65535))));
        Expr withMod = new FunctionCallExpr("concat", List.of(Lit.str("numeric("), p, Lit.str(","), s, Lit.str(")")));
        return new FunctionCallExpr("if", List.of(new BinaryPredicate(BinaryType.GE, typmod.clone(), Lit.oid(4)),
                withMod, Lit.str("numeric")));
    }

    private static Expr gt4(Expr typmod) {
        return new BinaryPredicate(BinaryType.GT, typmod.clone(), Lit.oid(4));
    }

    private static Expr regtype(Expr arg, boolean orNull) {
        String s = Lit.constString(arg);
        if (s != null && Lit.constLong(arg) == null) {
            PgType t = PgFormat.parseTypeName(s);
            if (t == null) {
                if (orNull) {
                    return Lit.of(null, IntegerType.INT);
                }
                throw error("42704", "type \"" + s + "\" does not exist");
            }
            return Lit.oid(t.oid());
        }
        return asOid(arg);
    }

    private static Expr regproc(Expr arg) {
        String s = Lit.constString(arg);
        if (s != null && Lit.constLong(arg) == null) {
            String n = s.trim();
            if (n.toLowerCase(Locale.ROOT).startsWith("pg_catalog.")) {
                n = n.substring("pg_catalog.".length());
            }
            int paren = n.indexOf('(');
            if (paren > 0) {
                n = n.substring(0, paren);
            }
            return Lit.oid(procNameOid(unquote(n)));
        }
        return asOid(arg);
    }

    private static Expr asOid(Expr arg) {
        Long v = Lit.constLong(arg);
        if (v != null) {
            return Lit.oid(v);
        }
        if (Lit.isNull(arg)) {
            return Lit.of(null, IntegerType.INT);
        }
        return new CastExpr(IntegerType.INT, arg.clone());
    }

    private static Expr regtypeName(Expr oid) {
        Map<Long, String> m = new LinkedHashMap<>();
        for (PgType t : PgTypes.builtins()) {
            m.put((long) t.oid(), PgFormat.formatType(t.oid(), -1));
        }
        return Lit.lookup(oid, m, StringType.STRING, PgFunctions::oidText);
    }

    private static Expr regprocName(Expr oid) {
        Map<Long, String> m = new LinkedHashMap<>();
        for (int i = 0; i < SIGS.size(); i++) {
            m.putIfAbsent((long) PgOids.function(i), SIGS.get(i).name());
        }
        for (PgType t : PgTypes.builtins()) {
            boolean array = PgTypes.elementOid(t.oid()) != 0;
            for (String suffix : new String[] {"in", "out", "recv", "send"}) {
                String fn = array ? "array_" + suffix : t.name().equals("record") ? "record_" + suffix
                        : t.name() + suffix;
                m.putIfAbsent((long) procNameOid(fn), fn);
            }
        }
        return Lit.lookup(oid, m, StringType.STRING, PgFunctions::oidText);
    }

    private static Expr oidText(Expr key) {
        return key instanceof IntLiteral i ? Lit.str(String.valueOf(i.getLongValue()))
                : new CastExpr(StringType.STRING, key);
    }

    // ---- users -----------------------------------------------------------------------------------------------------

    private static Expr userById(PgSession session, Expr oid) {
        Map<Long, String> m = new LinkedHashMap<>();
        m.put((long) PgOids.ROLE_SUPERUSER, "root");
        for (String u : CompatWs4Auth.visibleUsers(session.context())) {
            m.put((long) PgOids.role(u), u);
        }
        return Lit.lookup(oid, m, StringType.STRING, k -> k instanceof IntLiteral i
                ? Lit.str("unknown (OID=" + i.getLongValue() + ")")
                : new FunctionCallExpr("concat", List.of(Lit.str("unknown (OID="),
                        new CastExpr(StringType.STRING, k), Lit.str(")"))));
    }

    // ---- relations -------------------------------------------------------------------------------------------------

    private static CatalogSnapshot snapshot(PgSession session, CatalogSnapshot.Filter filter) {
        return CatalogSnapshot.build(session.context(), session.currentCatalog(), filter,
                PgConfig.get().getInt(PgConfig.PG_CATALOG_MAX_ROWS));
    }

    private static CatalogSnapshot currentSchemaRels(PgSession session, Long oidOrNull) {
        List<String> schemas = searchSchemas(session);
        if (schemas.isEmpty()) {
            return snapshot(session, new CatalogSnapshot.Filter(x -> false, null, null, null));
        }
        return snapshot(session, new CatalogSnapshot.Filter(schemas::contains, null, null,
                oidOrNull == null ? null : o -> o.longValue() == oidOrNull));
    }

    private static Expr inList(Expr key, List<Long> values, boolean whenNone) {
        Long k = Lit.constLong(key);
        if (k != null) {
            return Lit.bool(values.contains(k));
        }
        if (Lit.isNull(key)) {
            return Lit.of(null, com.starrocks.type.BooleanType.BOOLEAN);
        }
        if (values.isEmpty()) {
            return Lit.bool(whenNone);
        }
        List<Expr> items = new ArrayList<>();
        for (Long v : values) {
            items.add(Lit.oid(v));
        }
        return new InPredicate(key.clone(), items, false);
    }

    private static Expr tableIsVisible(PgSession session, Expr oid) {
        Long k = Lit.constLong(oid);
        List<Long> visible = new ArrayList<>();
        for (int catalogOid : PgOids.catalogRelations().values()) {
            visible.add((long) catalogOid);
        }
        for (CatalogSnapshot.Rel r : currentSchemaRels(session, k).rels) {
            visible.add((long) r.oid);
            if (r.hasPrimaryKey()) {
                visible.add((long) r.pkIndexOid);
            }
        }
        return inList(oid, cap(visible), false);
    }

    private static Expr typeIsVisible(PgSession session, Expr oid) {
        Long k = Lit.constLong(oid);
        List<Long> visible = new ArrayList<>();
        for (PgType t : PgTypes.builtins()) {
            visible.add((long) t.oid());
        }
        if (k == null || k >= PgOids.FIRST_USER_OID) {
            for (CatalogSnapshot.Rel r : currentSchemaRels(session, null).rels) {
                visible.add((long) r.rowTypeOid);
            }
        }
        return inList(oid, cap(visible), false);
    }

    /** Data size of the table (OLAP tables only; other relations report 0). */
    private static Expr relationSize(PgSession session, Expr oid) {
        Long k = Lit.constLong(oid);
        Map<Long, Long> sizes = new TreeMap<>();
        for (CatalogSnapshot.Rel r : visibleRels(session, k).rels) {
            long size = r.table instanceof com.starrocks.catalog.OlapTable o ? o.getDataSize() : 0L;
            sizes.put((long) r.oid, size);
            if (sizes.size() >= MAX_EXPANSION) {
                break;
            }
        }
        return Lit.lookup(oid, sizes, IntegerType.BIGINT, Lit.nullOf(IntegerType.BIGINT));
    }

    /** {@code pg_size_pretty}: bytes below 10 kB, then kB, MB, GB, TB at 10 times the unit, rounded. */
    private static Expr sizePretty(Expr size) {
        Long k = Lit.constLong(size);
        if (k != null) {
            return Lit.str(prettySize(k));
        }
        if (Lit.isNull(size)) {
            return Lit.of(null, StringType.STRING);
        }
        String[] units = {"kB", "MB", "GB", "TB"};
        List<CaseWhenClause> whens = new ArrayList<>();
        whens.add(new CaseWhenClause(new BinaryPredicate(BinaryType.LT, size.clone(), new IntLiteral(10240L,
                IntegerType.BIGINT)), new FunctionCallExpr("concat", List.of(new CastExpr(StringType.STRING,
                size.clone()), Lit.str(" bytes")))));
        long limit = 10240L;
        long div = 1024L;
        for (int i = 0; i < units.length; i++) {
            limit *= 1024L;
            Expr rounded = new CastExpr(StringType.STRING, new CastExpr(IntegerType.BIGINT,
                    new FunctionCallExpr("round", List.of(new ArithmeticExpr(ArithmeticExpr.Operator.DIVIDE,
                            size.clone(), new IntLiteral(div, IntegerType.BIGINT))))));
            Expr text = new FunctionCallExpr("concat", List.of(rounded, Lit.str(" " + units[i])));
            if (i == units.length - 1) {
                return new CaseExpr(null, whens, text);
            }
            whens.add(new CaseWhenClause(new BinaryPredicate(BinaryType.LT, size.clone(),
                    new IntLiteral(limit, IntegerType.BIGINT)), text));
            div *= 1024L;
        }
        throw new IllegalStateException();
    }

    static String prettySize(long bytes) {
        if (bytes < 10240L) {
            return bytes + " bytes";
        }
        String[] units = {"kB", "MB", "GB", "TB"};
        double v = bytes;
        for (int i = 0; i < units.length; i++) {
            v /= 1024d;
            if (Math.abs(v) < 10240d || i == units.length - 1) {
                return Math.round(v) + " " + units[i];
            }
        }
        throw new IllegalStateException();
    }

    private static List<Expr> cloneAll(List<Expr> in) {
        List<Expr> out = new ArrayList<>();
        for (Expr e : in) {
            out.add(e.clone());
        }
        return out;
    }

    private static <T> List<T> cap(List<T> in) {
        if (in.size() > MAX_EXPANSION) {
            LOG.info("pg_catalog function expansion truncated from {} to {} entries", in.size(), MAX_EXPANSION);
            return in.subList(0, MAX_EXPANSION);
        }
        return in;
    }

    private static CatalogSnapshot visibleRels(PgSession session, Long oidOrNull) {
        return snapshot(session, new CatalogSnapshot.Filter(null, null, null,
                oidOrNull == null ? null : o -> o.longValue() == oidOrNull));
    }

    private static Expr objDescription(PgSession session, Expr oid) {
        Long k = Lit.constLong(oid);
        Map<Long, String> m = new TreeMap<>();
        for (CatalogSnapshot.Rel r : visibleRels(session, k).rels) {
            String c = r.table.getComment();
            if (c != null && !c.isEmpty()) {
                m.put((long) r.oid, c);
            }
            if (m.size() >= MAX_EXPANSION) {
                break;
            }
        }
        return Lit.lookup(oid, m, StringType.STRING, Lit.nullOf(StringType.STRING));
    }

    private static Expr colDescription(PgSession session, Expr oid, Expr col) {
        Long k = Lit.constLong(oid);
        Long c = Lit.constLong(col);
        List<CaseWhenClause> whens = new ArrayList<>();
        for (CatalogSnapshot.Rel r : visibleRels(session, k).rels) {
            List<com.starrocks.catalog.Column> cols = r.columns();
            for (int i = 0; i < cols.size(); i++) {
                String cc = cols.get(i).getComment();
                if (cc == null || cc.isEmpty() || (c != null && c != i + 1)) {
                    continue;
                }
                Expr cond = new BinaryPredicate(BinaryType.EQ, oid.clone(), Lit.oid(r.oid));
                if (c == null) {
                    cond = new CompoundPredicate(CompoundPredicate.Operator.AND, cond,
                            new BinaryPredicate(BinaryType.EQ, col.clone(), Lit.oid(i + 1)));
                }
                whens.add(new CaseWhenClause(cond, Lit.str(cc)));
            }
            if (whens.size() >= MAX_EXPANSION) {
                break;
            }
        }
        if (whens.isEmpty()) {
            return Lit.of(null, StringType.STRING);
        }
        if (k != null && c != null) {
            return whens.get(0).getThenExpr();
        }
        return new CaseExpr(null, whens, Lit.of(null, StringType.STRING));
    }

    private static Expr constraintDef(PgSession session, Expr oid) {
        Long k = Lit.constLong(oid);
        Map<Long, String> m = new TreeMap<>();
        for (CatalogSnapshot.Rel r : visibleRels(session, k).rels) {
            if (r.hasPrimaryKey()) {
                m.put((long) r.pkConstraintOid, "PRIMARY KEY (" + String.join(", ", r.pkColumnNames()) + ")");
            }
        }
        return Lit.lookup(oid, m, StringType.STRING, Lit.nullOf(StringType.STRING));
    }

    private static Expr indexDef(PgSession session, List<Expr> args) {
        Expr oid = args.get(0);
        Long k = Lit.constLong(oid);
        Long colno = args.size() > 1 ? Lit.constLong(args.get(1)) : Long.valueOf(0);
        Map<Long, String> m = new TreeMap<>();
        for (CatalogSnapshot.Rel r : visibleRels(session, k).rels) {
            if (r.hasPrimaryKey()) {
                if (colno != null && colno > 0) {
                    List<String> names = r.pkColumnNames();
                    if (colno <= names.size()) {
                        m.put((long) r.pkIndexOid, names.get(colno.intValue() - 1));
                    }
                } else {
                    m.put((long) r.pkIndexOid, PgRelations.indexDef(r));
                }
            }
        }
        return Lit.lookup(oid, m, StringType.STRING, Lit.nullOf(StringType.STRING));
    }

    private static Expr viewDef(PgSession session, Expr oid) {
        Long k = Lit.constLong(oid);
        Map<Long, String> m = new TreeMap<>();
        for (CatalogSnapshot.Rel r : visibleRels(session, k).rels) {
            String def = PgRelations.viewDefinition(r.table);
            if (def != null) {
                m.put((long) r.oid, def);
            }
        }
        return Lit.lookup(oid, m, StringType.STRING, Lit.nullOf(StringType.STRING));
    }

    // ---- privileges (a table is accessible when the user holds any privilege on it) --------------------------------

    private static Expr hasTablePrivilege(PgSession session, List<Expr> args) {
        Expr table = args.get(args.size() == 2 ? 0 : args.size() - 2);
        String name = Lit.constString(table);
        if (name != null && Lit.constLong(table) == null) {
            Long oid = lookupRelation(session, name);
            if (oid == null) {
                throw error("42P01", "relation \"" + name + "\" does not exist");
            }
            return Lit.bool(true);
        }
        Long k = Lit.constLong(table);
        List<Long> visible = new ArrayList<>();
        for (CatalogSnapshot.Rel r : visibleRels(session, k).rels) {
            visible.add((long) r.oid);
        }
        for (int catalogOid : PgOids.catalogRelations().values()) {
            visible.add((long) catalogOid);
        }
        return inList(asLongExpr(table), cap(visible), false);
    }

    private static Expr asLongExpr(Expr e) {
        return e;
    }

    private static Expr hasSchemaPrivilege(PgSession session, List<Expr> args) {
        Expr schema = args.get(args.size() == 2 ? 0 : args.size() - 2);
        String name = Lit.constString(schema);
        if (name != null && Lit.constLong(schema) == null) {
            if (name.equals("pg_catalog") || name.equals("information_schema") || name.equals("public")) {
                return Lit.bool(true);
            }
            return Lit.bool(CompatMetadata.isDatabaseVisible(session.context(), session.currentCatalog(), name));
        }
        return Lit.bool(true);
    }

    private static Expr hasDatabasePrivilege(PgSession session, List<Expr> args) {
        Expr db = args.get(args.size() == 2 ? 0 : args.size() - 2);
        String name = Lit.constString(db);
        if (name != null && Lit.constLong(db) == null) {
            return Lit.bool(PgOids.isInternalCatalog(name) || CompatWs4Auth.isCatalogVisible(session.context(), name));
        }
        return Lit.bool(true);
    }

    // ---- reg* ------------------------------------------------------------------------------------------------------

    /** Splits {@code schema.rel} with optional double quotes; unquoted parts are folded to lower case as PG does. */
    static List<String> splitName(String text) {
        List<String> parts = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean quoted = false;
        boolean wasQuoted = false;
        String s = text.trim();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"') {
                if (quoted && i + 1 < s.length() && s.charAt(i + 1) == '"') {
                    cur.append('"');
                    i++;
                } else {
                    quoted = !quoted;
                    wasQuoted = true;
                }
            } else if (c == '.' && !quoted) {
                parts.add(wasQuoted ? cur.toString() : cur.toString().toLowerCase(Locale.ROOT));
                cur.setLength(0);
                wasQuoted = false;
            } else {
                cur.append(c);
            }
        }
        parts.add(wasQuoted ? cur.toString() : cur.toString().toLowerCase(Locale.ROOT));
        return parts;
    }

    private static String unquote(String s) {
        return splitName(s).get(0);
    }

    /** The OID of a relation named by text, or null when it does not exist. */
    static Long lookupRelation(PgSession session, String text) {
        List<String> parts = splitName(text);
        String schema = null;
        String rel;
        if (parts.size() == 1) {
            rel = parts.get(0);
        } else if (parts.size() == 2) {
            schema = parts.get(0);
            rel = parts.get(1);
        } else if (parts.size() == 3) {
            schema = parts.get(1);
            rel = parts.get(2);
        } else {
            return null;
        }
        if (schema == null || schema.equals("pg_catalog")) {
            int oid = PgOids.catalogRelation(rel);
            if (oid >= 0) {
                return (long) oid;
            }
            if (schema != null) {
                return null;
            }
            schema = effectiveSchema(session);
        } else if (schema.equals("information_schema") && PgRelations.informationSchemaRelation(rel) != null) {
            return (long) PgOids.hash("rel:information_schema." + rel);
        }
        if (schema == null) {
            return null;
        }
        if (schema.equals("public") && CompatMetadata.getDatabase(session.context(), session.currentCatalog(),
                "public").isEmpty()) {
            schema = effectiveSchema(session);
            if (schema == null) {
                return null;
            }
        }
        String db = schema;
        String relName = rel;
        CatalogSnapshot snap = snapshot(session, new CatalogSnapshot.Filter(db::equals, null,
                t -> t.equals(relName) || (t + "_pkey").equals(relName), null));
        for (CatalogSnapshot.Rel r : snap.rels) {
            if (r.name.equals(rel)) {
                return (long) r.oid;
            }
            if (r.hasPrimaryKey() && r.pkIndexName().equals(rel)) {
                return (long) r.pkIndexOid;
            }
        }
        return null;
    }

    private static Expr regclass(PgSession session, Expr arg, boolean orNull) {
        String s = Lit.constString(arg);
        if (s != null && Lit.constLong(arg) == null) {
            Long oid = lookupRelation(session, s);
            if (oid == null) {
                if (orNull) {
                    return Lit.of(null, IntegerType.INT);
                }
                throw error("42P01", "relation \"" + s + "\" does not exist");
            }
            return Lit.oid(oid);
        }
        return asOid(arg);
    }

    private static Expr regnamespace(PgSession session, Expr arg) {
        String s = Lit.constString(arg);
        if (s != null && Lit.constLong(arg) == null) {
            String name = unquote(s);
            switch (name) {
                case "pg_catalog":
                    return Lit.oid(PgOids.NS_PG_CATALOG);
                case "information_schema":
                    return Lit.oid(PgOids.NS_INFORMATION_SCHEMA);
                default:
                    break;
            }
            CatalogSnapshot snap = snapshot(session, new CatalogSnapshot.Filter(name::equals, null,
                    t -> false, null));
            if (!snap.namespaces.isEmpty()) {
                return Lit.oid(snap.namespaces.get(0).oid());
            }
            if (name.equals("public")) {
                return Lit.oid(PgOids.NS_PUBLIC);
            }
            throw error("3F000", "schema \"" + s + "\" does not exist");
        }
        return asOid(arg);
    }

    static String quoteIdent(String name) {
        if (name.matches("[a-z_][a-z0-9_$]*")) {
            return name;
        }
        return "\"" + name.replace("\"", "\"\"") + "\"";
    }

    private static Expr regclassName(PgSession session, Expr oid) {
        Long k = Lit.constLong(oid);
        Map<Long, String> m = new HashMap<>();
        for (Map.Entry<String, Integer> e : PgOids.catalogRelations().entrySet()) {
            m.put((long) e.getValue(), e.getKey());
        }
        String current = effectiveSchema(session);
        for (CatalogSnapshot.Rel r : visibleRels(session, k).rels) {
            String prefix = r.ns.name().equals(current) ? "" : quoteIdent(r.ns.name()) + ".";
            m.put((long) r.oid, prefix + quoteIdent(r.name));
            if (r.hasPrimaryKey()) {
                m.put((long) r.pkIndexOid, prefix + quoteIdent(r.pkIndexName()));
            }
            if (m.size() >= MAX_EXPANSION) {
                break;
            }
        }
        return Lit.lookup(oid, new LinkedHashMap<>(m), StringType.STRING, PgFunctions::oidText);
    }

    private static Expr regnamespaceName(PgSession session, Expr oid) {
        Map<Long, String> m = new LinkedHashMap<>();
        m.put((long) PgOids.NS_PG_CATALOG, "pg_catalog");
        m.put((long) PgOids.NS_INFORMATION_SCHEMA, "information_schema");
        m.put((long) PgOids.NS_PUBLIC, "public");
        for (CatalogSnapshot.Ns ns : snapshot(session, new CatalogSnapshot.Filter(null, null, t -> false, null))
                .namespaces) {
            m.put((long) ns.oid(), quoteIdent(ns.name()));
        }
        return Lit.lookup(oid, m, StringType.STRING, PgFunctions::oidText);
    }
}
