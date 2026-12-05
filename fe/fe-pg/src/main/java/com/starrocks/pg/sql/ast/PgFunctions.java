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

package com.starrocks.pg.sql.ast;

import com.starrocks.pg.api.PgConfig;
import com.starrocks.pg.sql.proto.PgQuery;
import com.starrocks.sql.ast.OrderByElement;
import com.starrocks.sql.ast.expression.CastExpr;
import com.starrocks.sql.ast.expression.Expr;
import com.starrocks.sql.ast.expression.FunctionCallExpr;
import com.starrocks.sql.ast.expression.FunctionParams;
import com.starrocks.sql.ast.expression.InformationFunction;
import com.starrocks.sql.ast.expression.IntLiteral;
import com.starrocks.sql.ast.expression.NullLiteral;
import com.starrocks.sql.ast.expression.StringLiteral;
import com.starrocks.sql.ast.expression.TypeDef;
import com.starrocks.sql.ast.expression.VariableExpr;
import com.starrocks.type.DateType;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The function map: PG function calls to StarRocks calls. Names StarRocks has with PG semantics pass through
 * unchanged; the ones below are renamed or rewritten. Everything not listed goes to the catalog provider first
 * ({@code PgCatalogProvider.resolveFunction}) and then, when it declines, passes through under its own name.
 */
final class PgFunctions {
    /** PG name to StarRocks name, same arguments. */
    private static final Map<String, String> RENAMES = Map.ofEntries(
            Map.entry("length", "char_length"),
            Map.entry("character_length", "char_length"),
            Map.entry("octet_length", "length"),
            Map.entry("substring", "substr"),
            Map.entry("strpos", "instr"),
            Map.entry("btrim", "trim"),
            Map.entry("random", "rand"),
            Map.entry("pg_sleep", "sleep"),
            Map.entry("json_build_object", "json_object"),
            Map.entry("jsonb_build_object", "json_object"),
            Map.entry("ceiling", "ceil"),
            Map.entry("power", "pow"),
            Map.entry("array_cat", "array_concat"),
            Map.entry("array_to_string", "array_join"),
            Map.entry("cardinality", "array_length"),
            Map.entry("chr", "char"),
            Map.entry("transaction_timestamp", "now"),
            Map.entry("statement_timestamp", "now"),
            Map.entry("clock_timestamp", "now"),
            Map.entry("bool_and", "min"),
            Map.entry("every", "min"),
            Map.entry("bool_or", "max"),
            Map.entry("stddev", "stddev_samp"),
            Map.entry("variance", "var_samp"));

    /** Aggregates: the only calls that may carry DISTINCT, ORDER BY or FILTER. */
    private static final Set<String> AGGREGATES = Set.of("count", "sum", "avg", "min", "max", "array_agg",
            "string_agg", "group_concat", "bool_and", "bool_or", "every", "stddev", "stddev_pop", "stddev_samp",
            "variance", "var_pop", "var_samp", "corr", "covar_pop", "covar_samp", "bit_and", "bit_or", "bit_xor",
            "json_agg", "jsonb_agg", "json_object_agg", "jsonb_object_agg");

    /** PG date format tokens to MySQL-style specifiers, longest first. */
    private static final String[][] FORMAT_TOKENS = {
            {"YYYY", "%Y"}, {"YY", "%y"}, {"MONTH", "%M"}, {"Month", "%M"}, {"month", "%M"}, {"MON", "%b"},
            {"Mon", "%b"}, {"mon", "%b"}, {"MM", "%m"}, {"DAY", "%W"}, {"Day", "%W"}, {"day", "%W"}, {"DY", "%a"},
            {"Dy", "%a"}, {"dy", "%a"}, {"DD", "%d"}, {"HH24", "%H"}, {"HH12", "%h"}, {"HH", "%h"}, {"MI", "%i"},
            {"SS", "%s"}, {"MS", "%f"}, {"US", "%f"}, {"AM", "%p"}, {"PM", "%p"}, {"am", "%p"}, {"pm", "%p"},
            {"D", "%w"}, {"DDD", "%j"}, {"WW", "%U"}, {"Q", "%q"}};

    private PgFunctions() {
    }

    /** The lower-case function name without schema. */
    static String lastName(PgQuery.FuncCall f) {
        List<String> parts = PgExprBuilder.names(f.getFuncnameList());
        return parts.get(parts.size() - 1).toLowerCase(Locale.ROOT);
    }

    static Expr build(PgExprBuilder eb, PgBuildState st, PgQuery.FuncCall f) {
        String name = lastName(f);
        if (f.getAggWithinGroup()) {
            throw PgParsingException.unsupported("ordered-set aggregates (WITHIN GROUP)");
        }
        if (f.getFuncVariadic()) {
            throw PgParsingException.unsupported("VARIADIC");
        }
        if (AGGREGATES.contains(name) || f.getAggStar() || f.getAggDistinct() || f.getAggOrderCount() > 0
                || f.hasAggFilter()) {
            return aggregate(eb, name, f);
        }
        List<Expr> args = eb.buildAll(f.getArgsList());
        switch (name) {
            case "extract":
            case "date_part":
                return extract(args);
            case "position":
                // PG passes (string, substring); StarRocks locate takes (substring, string)
                return call("locate", List.of(args.get(1), args.get(0)));
            case "substring":
                if (args.size() == 2 && !(args.get(1) instanceof IntLiteral)) {
                    throw PgParsingException.unsupported("substring by regular expression");
                }
                return call("substr", args);
            case "overlay":
                throw PgParsingException.unsupported("overlay()");
            case "timezone":
                // timezone(zone, ts) is ts AT TIME ZONE zone
                return call("convert_tz", List.of(args.get(1), new VariableExpr("time_zone"), args.get(0)));
            case "to_char":
                return toChar(args);
            case "to_timestamp":
                return args.size() == 1 ? call("from_unixtime", args)
                        : call("str_to_date", List.of(args.get(0), formatArg(args.get(1))));
            case "to_date":
                return new CastExpr(new TypeDef(DateType.DATE),
                        call("str_to_date", List.of(args.get(0), formatArg(args.get(1)))));
            case "log":
                // PG log(x) is base 10; StarRocks log(x) is natural
                return args.size() == 1 ? call("log10", args) : call("log", args);
            case "trunc":
                return call("truncate", args.size() == 1 ? List.of(args.get(0), new IntLiteral(0)) : args);
            case "div":
                return intDivide(args);
            case "array_length":
                // array_length(arr, dim): only dimension 1 exists in StarRocks
                return call("array_length", List.of(args.get(0)));
            case "date_trunc":
                return call("date_trunc", args);
            case "version":
            case "current_database":
            case "current_schema":
            case "current_user":
            case "session_user":
                return providerOrFallback(eb, name, args);
            case "now":
                return call("now", args);
            case "random":
                if (args.size() == 2) {
                    // PG 17 random(min, max): an integer in [min, max]
                    Expr span = new com.starrocks.sql.ast.expression.ArithmeticExpr(
                            com.starrocks.sql.ast.expression.ArithmeticExpr.Operator.ADD,
                            new com.starrocks.sql.ast.expression.ArithmeticExpr(
                                    com.starrocks.sql.ast.expression.ArithmeticExpr.Operator.SUBTRACT, args.get(1),
                                    args.get(0).clone()), new IntLiteral(1));
                    Expr scaled = new com.starrocks.sql.ast.expression.ArithmeticExpr(
                            com.starrocks.sql.ast.expression.ArithmeticExpr.Operator.MULTIPLY, call("rand", List.of()), span);
                    return new CastExpr(new TypeDef(com.starrocks.type.IntegerType.BIGINT), new com.starrocks.sql.ast.expression
                            .ArithmeticExpr(com.starrocks.sql.ast.expression.ArithmeticExpr.Operator.ADD,
                            call("floor", List.of(scaled)), args.get(0).clone()));
                }
                return call("rand", args);
            case "to_bin":
                return call("bin", args);
            case "to_oct":
                return call("conv", List.of(args.get(0), new IntLiteral(10), new IntLiteral(8)));
            case "array_reverse":
                return call("reverse", args);
            case "casefold":
                return call("lower", args);
            case "array_sort":
                if (args.size() == 1) {
                    // PG sorts NULLs last; array_sort puts them first
                    Expr array = args.get(0);
                    return call("array_concat", List.of(
                            call("array_sort", List.of(arrayFilter(array.clone(), true))), arrayFilter(array, false)));
                }
                throw PgParsingException.unsupported("array_sort with a direction or NULL ordering");
            default:
                break;
        }
        Optional<Expr> json = PgJson.function(name, args);
        if (json.isPresent()) {
            return json.get();
        }
        String renamed = RENAMES.get(name);
        if (renamed != null) {
            return call(renamed, args);
        }
        Optional<Expr> resolved = eb.providerFunction(name, args);
        if (resolved.isPresent()) {
            return resolved.get();
        }
        return PgExprBuilder.sugar(new FunctionCallExpr(name, args));
    }

    static boolean isAggregateName(String name) {
        return name != null && AGGREGATES.contains(name.toLowerCase(Locale.ROOT));
    }

    /** {@code array_filter(a, x -> x IS [NOT] NULL)}. */
    private static Expr arrayFilter(Expr array, boolean notNull) {
        Expr body = new com.starrocks.sql.ast.expression.IsNullPredicate(
                new com.starrocks.sql.ast.expression.SlotRef(com.starrocks.sql.ast.QualifiedName.of(List.of("__pg_x"))),
                notNull);
        Expr lambda = new com.starrocks.sql.ast.expression.LambdaFunctionExpr(List.of(body,
                new com.starrocks.sql.ast.expression.LambdaArgument("__pg_x")));
        return call("array_filter", List.of(array, call("array_map", List.of(lambda, array.clone()))));
    }

    private static Expr intDivide(List<Expr> args) {
        return new com.starrocks.sql.ast.expression.ArithmeticExpr(
                com.starrocks.sql.ast.expression.ArithmeticExpr.Operator.INT_DIVIDE, args.get(0), args.get(1));
    }

    private static Expr call(String name, List<Expr> args) {
        return PgExprBuilder.sugar(new FunctionCallExpr(name, new ArrayList<>(args)));
    }

    /** Session functions the catalog provider (WS4) owns; the fallback keeps simple setups working without it. */
    private static Expr providerOrFallback(PgExprBuilder eb, String name, List<Expr> args) {
        Optional<Expr> resolved = eb.providerFunction(name, args);
        if (resolved.isPresent()) {
            return resolved.get();
        }
        switch (name) {
            case "version":
                return new StringLiteral("PostgreSQL " + PgConfig.get().serverVersion() + " (StarRocks fe-pg)");
            case "current_database":
                return new InformationFunction("CATALOG");
            case "current_schema":
                return new InformationFunction("SCHEMA");
            case "session_user":
                return new InformationFunction("USER");
            default:
                return new InformationFunction("CURRENT_USER");
        }
    }

    // ------------------------------------------------------------------------------------------------ aggregates

    private static Expr aggregate(PgExprBuilder eb, String name, PgQuery.FuncCall f) {
        List<Expr> args = eb.buildAll(f.getArgsList());
        boolean distinct = f.getAggDistinct();
        List<OrderByElement> order = eb.sortClause(f.getAggOrderList());
        if (name.equals("json_agg") || name.equals("jsonb_agg") || name.equals("json_object_agg")
                || name.equals("jsonb_object_agg")) {
            return PgJson.aggregate(name, args, order, f.hasAggFilter() ? eb.build(f.getAggFilter()) : null);
        }
        String target = name;
        if (name.equals("string_agg")) {
            // string_agg(x, sep) is group_concat(x SEPARATOR sep)
            target = "group_concat";
        } else if (RENAMES.containsKey(name)) {
            target = RENAMES.get(name);
        }
        List<Expr> exprs = new ArrayList<>(args);
        for (OrderByElement o : order) {
            exprs.add(o.getExpr());
        }
        FunctionParams params;
        if (f.getAggStar()) {
            params = FunctionParams.createStarParam();
        } else {
            params = new FunctionParams(distinct, exprs, order);
        }
        if (f.hasAggFilter()) {
            Expr filter = eb.build(f.getAggFilter());
            if (f.getAggStar()) {
                // count(*) FILTER (WHERE p) is count(if(p, 1, NULL))
                return new FunctionCallExpr(target, new FunctionParams(false,
                        List.of(new FunctionCallExpr("if", List.of(filter, new IntLiteral(1), new NullLiteral())))));
            }
            if (args.isEmpty()) {
                throw PgParsingException.unsupported("FILTER on this aggregate");
            }
            List<Expr> filtered = new ArrayList<>(args);
            filtered.set(0, new FunctionCallExpr("if", List.of(filter, args.get(0), new NullLiteral())));
            List<Expr> all = new ArrayList<>(filtered);
            for (OrderByElement o : order) {
                all.add(o.getExpr());
            }
            params = new FunctionParams(distinct, all, order);
        }
        if (name.equals("bool_and") || name.equals("every") || name.equals("bool_or")) {
            // min/max over boolean cast to integer, compared back to a boolean
            return boolAggregate(target, exprs);
        }
        return PgExprBuilder.sugar(new FunctionCallExpr(target, params));
    }

    private static Expr boolAggregate(String target, List<Expr> args) {
        Expr asInt = new CastExpr(new TypeDef(com.starrocks.type.IntegerType.TINYINT), args.get(0));
        Expr agg = new FunctionCallExpr(target, new ArrayList<>(List.of(asInt)));
        return new CastExpr(new TypeDef(com.starrocks.type.BooleanType.BOOLEAN), agg);
    }

    // ------------------------------------------------------------------------------------------------ dates

    /** {@code extract(field FROM x)} and {@code date_part('field', x)}. */
    private static Expr extract(List<Expr> args) {
        if (!(args.get(0) instanceof StringLiteral field)) {
            throw PgParsingException.unsupported("extract() with a field that is not a constant");
        }
        Expr x = args.get(1);
        switch (field.getValue().toLowerCase(Locale.ROOT)) {
            case "epoch":
                return call("unix_timestamp", List.of(x));
            case "year":
            case "years":
                return call("year", List.of(x));
            case "month":
            case "months":
                return call("month", List.of(x));
            case "day":
            case "days":
                return call("day", List.of(x));
            case "hour":
            case "hours":
                return call("hour", List.of(x));
            case "minute":
            case "minutes":
                return call("minute", List.of(x));
            case "second":
            case "seconds":
                return call("second", List.of(x));
            case "quarter":
                return call("quarter", List.of(x));
            case "week":
                return call("week_iso", List.of(x));
            case "doy":
                return call("dayofyear", List.of(x));
            case "dow":
                // PG: Sunday is 0; StarRocks dayofweek: Sunday is 1
                return new com.starrocks.sql.ast.expression.ArithmeticExpr(
                        com.starrocks.sql.ast.expression.ArithmeticExpr.Operator.SUBTRACT,
                        call("dayofweek", List.of(x)), new IntLiteral(1));
            case "isodow":
                return call("dayofweek_iso", List.of(x));
            case "isoyear":
                return call("year", List.of(x));
            default:
                throw PgParsingException.unsupported("extract(" + field.getValue() + ")");
        }
    }

    private static Expr toChar(List<Expr> args) {
        if (args.size() != 2) {
            throw PgParsingException.unsupported("to_char with this signature");
        }
        return call("date_format", List.of(args.get(0), formatArg(args.get(1))));
    }

    /** Translates a constant PG date format into the MySQL-style specifiers StarRocks uses. */
    private static Expr formatArg(Expr format) {
        if (!(format instanceof StringLiteral literal)) {
            throw PgParsingException.unsupported("a date format that is not a constant");
        }
        return new StringLiteral(translateFormat(literal.getValue()));
    }

    static String translateFormat(String pg) {
        StringBuilder out = new StringBuilder();
        int i = 0;
        outer:
        while (i < pg.length()) {
            char c = pg.charAt(i);
            if (c == '"') {
                int end = pg.indexOf('"', i + 1);
                end = end < 0 ? pg.length() : end;
                out.append(pg, i + 1, end);
                i = end + 1;
                continue;
            }
            for (String[] token : FORMAT_TOKENS) {
                if (pg.startsWith(token[0], i)) {
                    // a longer token sharing the prefix wins (HH24 before HH, DDD before DD)
                    String best = token[0];
                    String replacement = token[1];
                    for (String[] other : FORMAT_TOKENS) {
                        if (other[0].length() > best.length() && pg.startsWith(other[0], i)) {
                            best = other[0];
                            replacement = other[1];
                        }
                    }
                    out.append(replacement);
                    i += best.length();
                    continue outer;
                }
            }
            if (c == '%') {
                out.append("%%");
            } else {
                out.append(c);
            }
            i++;
        }
        return out.toString();
    }
}
