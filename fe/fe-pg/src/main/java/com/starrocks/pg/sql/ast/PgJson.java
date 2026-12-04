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

import com.starrocks.pg.sql.proto.PgQuery;
import com.starrocks.sql.ast.OrderByElement;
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
import com.starrocks.sql.ast.expression.FunctionParams;
import com.starrocks.sql.ast.expression.IntLiteral;
import com.starrocks.sql.ast.expression.IsNullPredicate;
import com.starrocks.sql.ast.expression.LikePredicate;
import com.starrocks.sql.ast.expression.NullLiteral;
import com.starrocks.sql.ast.expression.SlotRef;
import com.starrocks.sql.ast.expression.StringLiteral;
import com.starrocks.sql.ast.expression.SubfieldExpr;
import com.starrocks.sql.ast.expression.TypeDef;
import com.starrocks.type.ArrayType;
import com.starrocks.type.JsonType;
import com.starrocks.type.StringType;
import com.starrocks.type.StructField;
import com.starrocks.type.StructType;
import com.starrocks.type.Type;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * The PG JSON functions and operators over StarRocks JSON: path reads, array and object expansion, typed records.
 *
 * <p>A record ({@code jsonb_to_record(j) AS t(a int, b text)}) is one {@code CAST(j AS STRUCT<a INT, b STRING>)}, so the
 * document is parsed once however many fields are read. Fields that the BE cannot cast from JSON (DECIMAL, DATE, DATETIME)
 * are read as strings and cast after the struct.
 */
final class PgJson {
    /** A step of a JSON path: an object key or an array index. */
    record Step(String key, Long index) {
        static Step key(String key) {
            return new Step(key, null);
        }

        static Step index(long index) {
            return new Step(null, index);
        }

        static Step wildcard() {
            return new Step(null, null);
        }
    }

    /** One column of a record definition list: the type PG gives it, and the one it is stored as inside the struct. */
    record Field(String name, Type mapped, Type stored) {
        boolean needsCast() {
            return !mapped.equals(stored);
        }
    }

    static final String RECORD_COLUMN = "__pg_rec";

    private static final Set<String> ELEMENTS = Set.of("json_array_elements", "jsonb_array_elements",
            "json_array_elements_text", "jsonb_array_elements_text");

    private PgJson() {
    }

    // ------------------------------------------------------------------------------------------------ paths

    static String path(List<Step> steps) {
        StringBuilder sb = new StringBuilder("$");
        for (Step s : steps) {
            if (s.key() != null) {
                sb.append(".\"").append(s.key().replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
            } else if (s.index() == null) {
                sb.append("[*]");
            } else {
                sb.append('[').append(s.index()).append(']');
            }
        }
        return sb.toString();
    }

    /** {@code json -> path} (a JSON value) or {@code json ->> path} (text: a JSON string unquoted, a JSON null NULL). */
    static Expr extract(Expr json, List<Step> steps, boolean text) {
        String function = text ? "get_json_string" : "json_query";
        int negative = -1;
        for (int i = 0; i < steps.size(); i++) {
            if (steps.get(i).index() != null && steps.get(i).index() < 0) {
                negative = i;
            }
        }
        if (negative < 0) {
            return new FunctionCallExpr(function, new ArrayList<>(List.of(json, new StringLiteral(path(steps)))));
        }
        int count = 0;
        for (Step step : steps) {
            if (step.index() != null && step.index() < 0) {
                count++;
            }
        }
        if (count > 1) {
            throw PgParsingException.unsupported("more than one negative JSON array index in a path");
        }
        // the BE has no negative index: count from the end with the length of the array
        List<Step> prefix = steps.subList(0, negative);
        String suffix = path(steps.subList(negative + 1, steps.size())).substring(1);
        Expr array = prefix.isEmpty() ? json.clone() : extract(json.clone(), prefix, false);
        Expr position = new ArithmeticExpr(ArithmeticExpr.Operator.ADD, new FunctionCallExpr("json_length",
                new ArrayList<>(List.of(array))), new IntLiteral(steps.get(negative).index()));
        Expr path = new FunctionCallExpr("concat", new ArrayList<>(List.of(new StringLiteral(path(prefix) + "["),
                new CastExpr(new TypeDef(StringType.STRING), position.clone()), new StringLiteral("]" + suffix))));
        Expr guarded = new FunctionCallExpr("if", new ArrayList<>(List.of(
                new BinaryPredicate(BinaryType.LT, position, new IntLiteral(0)), new NullLiteral(), path)));
        return new FunctionCallExpr(function, new ArrayList<>(List.of(json, guarded)));
    }

    /** The one step of {@code ->} and {@code ->>}: a constant text key or an integer index. */
    static Optional<List<Step>> singleStep(Expr key) {
        if (key instanceof StringLiteral s) {
            return Optional.of(List.of(Step.key(s.getValue())));
        }
        if (key instanceof IntLiteral i) {
            return Optional.of(List.of(Step.index(i.getValue())));
        }
        if (key instanceof CastExpr c && c.getChild(0) instanceof IntLiteral i) {
            return Optional.of(List.of(Step.index(i.getValue())));
        }
        return Optional.empty();
    }

    /** The path of {@code #>}: a text array constant, as {@code '{a,b,0}'} or {@code ARRAY['a','b']}. */
    static Optional<List<Step>> arrayPath(Expr array) {
        List<String> items = constantTexts(array);
        if (items == null) {
            return Optional.empty();
        }
        List<Step> steps = new ArrayList<>();
        for (String item : items) {
            steps.add(item.matches("-?\\d+") ? Step.index(Long.parseLong(item)) : Step.key(item));
        }
        return Optional.of(steps);
    }

    /** The constant strings of a text array literal or an ARRAY[...] of constants; null when it is not constant. */
    static List<String> constantTexts(Expr array) {
        Expr e = array instanceof CastExpr c && c.getChild(0) instanceof ArrayExpr ? c.getChild(0) : array;
        List<String> out = new ArrayList<>();
        if (e instanceof StringLiteral s) {
            String t = s.getValue().trim();
            if (!t.startsWith("{") || !t.endsWith("}")) {
                return null;
            }
            String inner = t.substring(1, t.length() - 1);
            if (!inner.isEmpty()) {
                for (String piece : inner.split(",", -1)) {
                    String p = piece.trim();
                    if (p.length() >= 2 && p.startsWith("\"") && p.endsWith("\"")) {
                        p = p.substring(1, p.length() - 1).replace("\\\"", "\"").replace("\\\\", "\\");
                    }
                    out.add(p);
                }
            }
            return out;
        }
        if (e instanceof ArrayExpr a) {
            for (Expr item : a.getChildren()) {
                if (item instanceof StringLiteral s) {
                    out.add(s.getValue());
                } else if (item instanceof IntLiteral i) {
                    out.add(String.valueOf(i.getValue()));
                } else {
                    return null;
                }
            }
            return out;
        }
        return null;
    }

    // ------------------------------------------------------------------------------------------------ operators

    /** The JSON forms of {@code ?}, {@code ?|}, {@code ?&}, {@code @>}, {@code <@}, {@code #>} and {@code #>>}. */
    static Optional<Expr> operator(String op, Expr left, Expr right) {
        switch (op) {
            case "#>":
            case "#>>": {
                Optional<List<Step>> steps = arrayPath(right);
                if (steps.isEmpty()) {
                    throw PgParsingException.unsupported("a JSON path that is not a constant");
                }
                return Optional.of(extract(left, steps.get(), op.equals("#>>")));
            }
            case "?":
                if (right instanceof StringLiteral s) {
                    return Optional.of(exists(left, s.getValue()));
                }
                throw PgParsingException.unsupported("a JSON key that is not a constant");
            case "?|":
            case "?&": {
                List<String> keys = constantTexts(right);
                if (keys == null || keys.isEmpty()) {
                    throw PgParsingException.unsupported("a JSON key list that is not a constant");
                }
                Expr result = null;
                for (String k : keys) {
                    Expr one = exists(left.clone(), k);
                    result = result == null ? one : new CompoundPredicate(
                            op.equals("?|") ? CompoundPredicate.Operator.OR : CompoundPredicate.Operator.AND, result, one);
                }
                return Optional.of(result);
            }
            case "@>":
                return isJson(left, right) ? Optional.of(contains(left, right)) : Optional.empty();
            case "<@":
                return isJson(left, right) ? Optional.of(contains(right, left)) : Optional.empty();
            default:
                return Optional.empty();
        }
    }

    /** A top-level key of an object (or a string element of an array), as the PG {@code ?} operator reads it. */
    private static Expr exists(Expr json, String key) {
        Expr asObject = new FunctionCallExpr("json_exists", new ArrayList<>(List.of(json, new StringLiteral(path(
                List.of(Step.key(key)))))));
        Expr asElement = new FunctionCallExpr("json_contains", new ArrayList<>(List.of(json.clone(), jsonString(key))));
        return new CompoundPredicate(CompoundPredicate.Operator.OR, asObject, asElement);
    }

    static Expr contains(Expr container, Expr candidate) {
        return new FunctionCallExpr("json_contains", new ArrayList<>(List.of(asJson(container), asJson(candidate))));
    }

    /** A JSON string value: a JSON array's first element selected with a path. */
    private static Expr jsonString(String text) {
        Expr array = new FunctionCallExpr("json_array", new ArrayList<>(List.of(new StringLiteral(text))));
        return new FunctionCallExpr("json_query", new ArrayList<>(List.of(array, new StringLiteral("$[0]"))));
    }

    /** The argument of a JSON function as JSON: text is parsed by a cast, JSON values stay as they are. */
    static Expr json(Expr e) {
        if (e instanceof CastExpr c && c.getTargetTypeDef() != null && c.getTargetTypeDef().getType().isJsonType()) {
            return e;
        }
        if (e instanceof FunctionCallExpr f && (f.getFunctionName().equals("json_query")
                || f.getFunctionName().equals("parse_json"))) {
            return e;
        }
        return e instanceof SlotRef || e instanceof SubfieldExpr ? e : new CastExpr(new TypeDef(JsonType.JSON), e);
    }

    private static Expr asJson(Expr e) {
        if (e instanceof StringLiteral) {
            return new CastExpr(new TypeDef(JsonType.JSON), e);
        }
        return e;
    }

    /** Whether the operands of {@code @>} are JSON, not arrays: a cast to json(b), a path read, or JSON object text. */
    static boolean isJson(Expr left, Expr right) {
        return jsonish(left) || jsonish(right);
    }

    private static boolean jsonish(Expr e) {
        if (e instanceof CastExpr c && c.getTargetTypeDef() != null && c.getTargetTypeDef().getType().isJsonType()) {
            return true;
        }
        if (e instanceof FunctionCallExpr f) {
            String n = f.getFunctionName();
            return n.equals("json_query") || n.equals("parse_json") || n.equals("json_object") || n.equals("json_array");
        }
        if (e instanceof StringLiteral s) {
            String t = s.getValue().trim();
            return t.startsWith("[") && t.endsWith("]") || t.startsWith("{") && t.endsWith("}") && t.contains(":");
        }
        return false;
    }

    // ------------------------------------------------------------------------------------------------ functions

    /** The JSON function with its PG name, or empty when the name is not a JSON function. */
    static Optional<Expr> function(String name, List<Expr> args) {
        String base = name.startsWith("jsonb_") ? name.substring(1 + name.indexOf('_')) : name.startsWith("json_")
                ? name.substring(5) : null;
        if (base == null) {
            if (name.equals("to_json") || name.equals("to_jsonb")) {
                return Optional.of(toJson(args.get(0)));
            }
            return Optional.empty();
        }
        switch (base) {
            case "extract_path":
            case "extract_path_text": {
                List<Step> steps = new ArrayList<>();
                for (Expr a : args.subList(1, args.size())) {
                    Optional<List<Step>> one = a instanceof StringLiteral s && !s.getValue().matches("-?\\d+")
                            ? Optional.of(List.of(Step.key(s.getValue())))
                            : a instanceof StringLiteral s2 ? Optional.of(List.of(Step.index(Long.parseLong(s2.getValue()))))
                            : Optional.empty();
                    if (one.isEmpty()) {
                        throw PgParsingException.unsupported("a JSON path that is not a constant");
                    }
                    steps.addAll(one.get());
                }
                return Optional.of(extract(args.get(0), steps, base.endsWith("_text")));
            }
            case "array_length":
                return Optional.of(new FunctionCallExpr("json_length", new ArrayList<>(args)));
            case "typeof":
                return Optional.of(typeOf(args.get(0)));
            case "array_elements":
                return Optional.of(elements(args.get(0), false));
            case "array_elements_text":
                return Optional.of(elements(args.get(0), true));
            case "object_keys":
                return Optional.of(new FunctionCallExpr("unnest", new ArrayList<>(List.of(new CastExpr(
                        new TypeDef(new ArrayType(StringType.STRING)), new FunctionCallExpr("json_keys",
                                new ArrayList<>(args)))))));
            case "each":
            case "each_text":
                return Optional.of(new FunctionCallExpr("json_each", new ArrayList<>(args)));
            case "build_array":
                return Optional.of(new FunctionCallExpr("json_array", new ArrayList<>(args)));
            default:
                return Optional.empty();
        }
    }

    /** The JSON functions that PG allows in FROM, handled as relations. */
    static boolean isRangeFunction(String name) {
        return name.matches("jsonb?_(to_record|to_recordset|each|each_text)") || isJsonSetFunction(name);
    }

    static boolean isElements(String name) {
        return ELEMENTS.contains(name);
    }

    static boolean isJsonSetFunction(String name) {
        return ELEMENTS.contains(name) || name.equals("json_object_keys") || name.equals("jsonb_object_keys")
                || name.equals("json_each") || name.equals("jsonb_each") || name.equals("json_each_text")
                || name.equals("jsonb_each_text");
    }

    /** {@code unnest(CAST(j AS ARRAY<JSON>))}, or ARRAY<STRING> for the _text forms. */
    static Expr elements(Expr json, boolean text) {
        return new FunctionCallExpr("unnest", new ArrayList<>(List.of(elementArray(json, text))));
    }

    static Expr elementArray(Expr json, boolean text) {
        return new CastExpr(new TypeDef(new ArrayType(text ? StringType.STRING : JsonType.JSON)), json);
    }

    /**
     * {@code json_typeof}, from the text of the value: the BE unquotes a JSON string, so a string whose text is itself
     * {@code null}, {@code true} or a number reads as that type.
     */
    private static Expr typeOf(Expr json) {
        Expr text = new CastExpr(new TypeDef(StringType.STRING), json.clone());
        Expr first = new FunctionCallExpr("substr", new ArrayList<>(List.of(text.clone(), new IntLiteral(1),
                new IntLiteral(1))));
        List<CaseWhenClause> whens = new ArrayList<>();
        whens.add(new CaseWhenClause(new StringLiteral("{"), new StringLiteral("object")));
        whens.add(new CaseWhenClause(new StringLiteral("["), new StringLiteral("array")));
        Expr scalar = new CaseExpr(text.clone(), new ArrayList<>(List.of(
                new CaseWhenClause(new StringLiteral("null"), new StringLiteral("null")),
                new CaseWhenClause(new StringLiteral("true"), new StringLiteral("boolean")),
                new CaseWhenClause(new StringLiteral("false"), new StringLiteral("boolean")))),
                new FunctionCallExpr("if", new ArrayList<>(List.of(new LikePredicate(LikePredicate.Operator.REGEXP,
                        text.clone(), new StringLiteral("^-?[0-9]")), new StringLiteral("number"),
                        new StringLiteral("string")))));
        Expr typed = new CaseExpr(first, whens, scalar);
        return new FunctionCallExpr("if", new ArrayList<>(List.of(new IsNullPredicate(json, false), new NullLiteral(),
                typed)));
    }

    /** {@code to_json(x)} of a scalar: the first element of {@code json_array(x)} keeps the value's JSON type. */
    static Expr toJson(Expr value) {
        return new FunctionCallExpr("if", new ArrayList<>(List.of(new IsNullPredicate(value.clone(), false),
                new NullLiteral(), jsonOf(value))));
    }

    private static Expr jsonOf(Expr value) {
        Expr array = new FunctionCallExpr("json_array", new ArrayList<>(List.of(value)));
        return new FunctionCallExpr("json_query", new ArrayList<>(List.of(array, new StringLiteral("$[0]"))));
    }

    /** The JSON text of a value, with quotes on a string and {@code null} for a NULL, through a one-key object. */
    static Expr jsonText(Expr value) {
        Expr object = new CastExpr(new TypeDef(StringType.STRING), new FunctionCallExpr("json_object",
                new ArrayList<>(List.of(new StringLiteral("k"), value))));
        Expr length = new FunctionCallExpr("length", new ArrayList<>(List.of(object.clone())));
        return new FunctionCallExpr("substr", new ArrayList<>(List.of(object, new IntLiteral(7), new ArithmeticExpr(
                ArithmeticExpr.Operator.SUBTRACT, length, new IntLiteral(7)))));
    }

    /** {@code "key":value} for one object member; a NULL value gives NULL (the member is absent) when asked. */
    static Expr pairText(Expr key, Expr value, boolean absentOnNull) {
        Expr pair = new FunctionCallExpr("concat", new ArrayList<>(List.of(jsonText(key), new StringLiteral(":"),
                jsonText(value))));
        return absentOnNull ? new FunctionCallExpr("if", new ArrayList<>(List.of(new IsNullPredicate(value.clone(), false),
                new NullLiteral(), pair))) : pair;
    }

    static Expr parse(Expr text) {
        return new FunctionCallExpr("parse_json", new ArrayList<>(List.of(text)));
    }

    static Expr concatAll(String open, Expr middle, String close) {
        return new FunctionCallExpr("concat", new ArrayList<>(List.of(new StringLiteral(open), middle,
                new StringLiteral(close))));
    }

    /** The non-NULL parts joined with commas; NULL parts drop out of an array_join. */
    static Expr joinNonNull(List<Expr> parts) {
        return new FunctionCallExpr("array_join", new ArrayList<>(List.of(new ArrayExpr(null, new ArrayList<>(parts)),
                new StringLiteral(","))));
    }

    /**
     * {@code json_agg(x ORDER BY y)} and {@code json_object_agg(k, v)}: the JSON text of each element is collected in
     * order and joined, because the BE cannot cast an ARRAY or MAP to JSON.
     */
    static Expr aggregate(String name, List<Expr> args, List<OrderByElement> order, Expr filter) {
        return aggregate(name, args, order, filter, false);
    }

    /** As above; {@code absentOnNull} drops the NULL values (SQL/JSON ABSENT ON NULL). */
    static Expr aggregate(String name, List<Expr> args, List<OrderByElement> order, Expr filter, boolean absentOnNull) {
        boolean object = name.endsWith("object_agg");
        Expr element = jsonText(args.get(0));
        if (object) {
            Expr key = jsonText(new CastExpr(new TypeDef(StringType.STRING), args.get(0)));
            element = new FunctionCallExpr("concat", new ArrayList<>(List.of(key, new StringLiteral(":"),
                    jsonText(args.get(1)))));
        }
        Expr keep = filter;
        if (absentOnNull) {
            Expr present = new IsNullPredicate(args.get(object ? 1 : 0).clone(), true);
            keep = keep == null ? present : new CompoundPredicate(CompoundPredicate.Operator.AND, keep, present);
        }
        if (keep != null) {
            element = new FunctionCallExpr("if", new ArrayList<>(List.of(keep, element, new NullLiteral())));
        }
        List<Expr> exprs = new ArrayList<>(List.of(element));
        for (OrderByElement o : order) {
            exprs.add(o.getExpr());
        }
        Expr collected = new FunctionCallExpr("array_agg", new FunctionParams(false, exprs, order));
        Expr joined = new FunctionCallExpr("array_join", new ArrayList<>(List.of(collected, new StringLiteral(","))));
        Expr text = new FunctionCallExpr("concat", new ArrayList<>(List.of(new StringLiteral(object ? "{" : "["), joined,
                new StringLiteral(object ? "}" : "]"))));
        return new FunctionCallExpr("parse_json", new ArrayList<>(List.of(text)));
    }

    // ------------------------------------------------------------------------------------------------ records

    static List<Field> fields(List<PgQuery.Node> definitions) {
        List<Field> fields = new ArrayList<>();
        for (PgQuery.Node n : definitions) {
            PgQuery.ColumnDef def = n.getColumnDef();
            Type mapped = PgTypeMapper.toType(def.getTypeName());
            Type stored = mapped;
            if (mapped.isDecimalV2() || mapped.isDecimalV3() || mapped.isDate() || mapped.isDatetime()) {
                stored = StringType.STRING;
            }
            fields.add(new Field(def.getColname(), mapped, stored));
        }
        return fields;
    }

    static StructType struct(List<Field> fields) {
        List<StructField> sf = new ArrayList<>();
        for (Field f : fields) {
            sf.add(new StructField(f.name(), f.stored()));
        }
        return new StructType(sf, true);
    }

    /** The field of a struct expression, cast to the type PG gives the column when it is stored as text. */
    static Expr fieldRead(Expr struct, Field f) {
        Expr read = new SubfieldExpr(struct, List.of(f.name()));
        return f.needsCast() ? new CastExpr(new TypeDef(f.mapped()), read) : read;
    }

    static Expr structSlot(String alias) {
        return new SlotRef(com.starrocks.sql.ast.QualifiedName.of(List.of(alias, RECORD_COLUMN)));
    }

    static boolean referencesColumns(Expr e) {
        if (e instanceof SlotRef) {
            return true;
        }
        for (Expr child : e.getChildren()) {
            if (referencesColumns(child)) {
                return true;
            }
        }
        return false;
    }

    static String lower(String s) {
        return s.toLowerCase(Locale.ROOT);
    }
}
