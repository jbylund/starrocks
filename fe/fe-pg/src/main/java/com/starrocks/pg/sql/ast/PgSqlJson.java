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
import com.starrocks.sql.ast.expression.BinaryPredicate;
import com.starrocks.sql.ast.expression.BinaryType;
import com.starrocks.sql.ast.expression.BoolLiteral;
import com.starrocks.sql.ast.expression.CastExpr;
import com.starrocks.sql.ast.expression.CompoundPredicate;
import com.starrocks.sql.ast.expression.Expr;
import com.starrocks.sql.ast.expression.FunctionCallExpr;
import com.starrocks.sql.ast.expression.InPredicate;
import com.starrocks.sql.ast.expression.IntLiteral;
import com.starrocks.sql.ast.expression.IsNullPredicate;
import com.starrocks.sql.ast.expression.LikePredicate;
import com.starrocks.sql.ast.expression.NullLiteral;
import com.starrocks.sql.ast.expression.StringLiteral;
import com.starrocks.sql.ast.expression.TypeDef;
import com.starrocks.type.StringType;
import com.starrocks.type.Type;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The SQL/JSON syntax of PostgreSQL 16 and 17: {@code JSON_OBJECT}, {@code JSON_ARRAY}, {@code JSON_OBJECTAGG},
 * {@code JSON_ARRAYAGG}, {@code IS JSON}, {@code JSON_EXISTS}, {@code JSON_VALUE} and {@code JSON_QUERY}. What cannot be
 * translated exactly is refused with 0A000.
 */
final class PgSqlJson {
    private final PgExprBuilder eb;

    PgSqlJson(PgExprBuilder eb) {
        this.eb = eb;
    }

    // ------------------------------------------------------------------------------------------------ constructors

    Expr objectConstructor(PgQuery.JsonObjectConstructor c) {
        if (c.getUnique()) {
            throw PgParsingException.unsupported("WITH UNIQUE KEYS");
        }
        List<Expr> pairs = new ArrayList<>();
        for (PgQuery.Node n : c.getExprsList()) {
            PgQuery.JsonKeyValue kv = n.getJsonKeyValue();
            Expr key = new CastExpr(new TypeDef(StringType.STRING), eb.build(kv.getKey()));
            pairs.add(key);
            pairs.add(value(kv.getValue()));
        }
        Expr result;
        if (!c.getAbsentOnNull() || pairs.isEmpty()) {
            result = new FunctionCallExpr("json_object", pairs);
        } else {
            // ABSENT ON NULL: a pair with a NULL value drops out, which json_object cannot do, so the text is built
            List<Expr> parts = new ArrayList<>();
            for (int i = 0; i < pairs.size(); i += 2) {
                parts.add(PgJson.pairText(pairs.get(i), pairs.get(i + 1), true));
            }
            result = PgJson.parse(PgJson.concatAll("{", PgJson.joinNonNull(parts), "}"));
        }
        return returning(result, c.getOutput());
    }

    Expr arrayConstructor(PgQuery.JsonArrayConstructor c) {
        List<Expr> items = new ArrayList<>();
        for (PgQuery.Node n : c.getExprsList()) {
            items.add(value(n.getJsonValueExpr()));
        }
        Expr result;
        if (!c.getAbsentOnNull() || items.isEmpty()) {
            result = new FunctionCallExpr("json_array", items);
        } else {
            List<Expr> parts = new ArrayList<>();
            for (Expr item : items) {
                parts.add(new FunctionCallExpr("if", new ArrayList<>(List.of(new IsNullPredicate(item.clone(), false),
                        new NullLiteral(), PgJson.jsonText(item)))));
            }
            result = PgJson.parse(PgJson.concatAll("[", PgJson.joinNonNull(parts), "]"));
        }
        return returning(result, c.getOutput());
    }

    Expr objectAgg(PgQuery.JsonObjectAgg a) {
        if (a.getUnique()) {
            throw PgParsingException.unsupported("WITH UNIQUE KEYS");
        }
        PgQuery.JsonAggConstructor c = a.getConstructor();
        refuseWindow(c);
        Expr key = eb.build(a.getArg().getKey());
        Expr value = value(a.getArg().getValue());
        return returning(PgJson.aggregate("json_object_agg", List.of(key, value), order(c), filter(c), a.getAbsentOnNull()),
                c.getOutput());
    }

    Expr arrayAgg(PgQuery.JsonArrayAgg a) {
        PgQuery.JsonAggConstructor c = a.getConstructor();
        refuseWindow(c);
        Expr value = value(a.getArg());
        return returning(PgJson.aggregate("json_agg", List.of(value), order(c), filter(c), a.getAbsentOnNull()),
                c.getOutput());
    }

    private void refuseWindow(PgQuery.JsonAggConstructor c) {
        if (c.hasOver()) {
            throw PgParsingException.unsupported("a window over JSON_OBJECTAGG or JSON_ARRAYAGG");
        }
    }

    private List<OrderByElement> order(PgQuery.JsonAggConstructor c) {
        return eb.sortClause(c.getAggOrderList());
    }

    private Expr filter(PgQuery.JsonAggConstructor c) {
        return c.hasAggFilter() ? eb.build(c.getAggFilter()) : null;
    }

    /** A value operand; {@code FORMAT JSON} parses text as JSON. */
    private Expr value(PgQuery.JsonValueExpr v) {
        Expr e = eb.build(v.getRawExpr());
        if (v.hasFormat() && v.getFormat().getFormatType() == PgQuery.JsonFormatType.JS_FORMAT_JSON) {
            return new FunctionCallExpr("parse_json", new ArrayList<>(List.of(e)));
        }
        return e;
    }

    /** RETURNING: JSON, JSONB or nothing is JSON; text types give the JSON text; others are refused. */
    private Expr returning(Expr json, PgQuery.JsonOutput output) {
        if (output == null || !output.hasTypeName()) {
            return json;
        }
        Type type = PgTypeMapper.toType(output.getTypeName());
        if (type.isJsonType()) {
            return json;
        }
        if (type.isStringType()) {
            return new CastExpr(new TypeDef(type), json);
        }
        throw PgParsingException.unsupported("RETURNING " + PgTypeMapper.name(output.getTypeName()));
    }

    // ------------------------------------------------------------------------------------------------ IS JSON

    /**
     * {@code x IS [NOT] JSON [VALUE | OBJECT | ARRAY | SCALAR]}, on the text of x: StarRocks gives NULL for text that is not
     * JSON only when it starts with a brace or bracket, so a scalar is checked by its grammar.
     */
    Expr isJson(PgQuery.JsonIsPredicate p, boolean negate) {
        if (p.getUniqueKeys()) {
            throw PgParsingException.unsupported("IS JSON ... WITH UNIQUE KEYS");
        }
        Expr operand = eb.build(p.getExpr());
        Expr text = new FunctionCallExpr("trim", new ArrayList<>(List.of(new CastExpr(new TypeDef(StringType.STRING),
                operand))));
        Expr object = container(text, "{");
        Expr array = container(text, "[");
        Expr number = new LikePredicate(LikePredicate.Operator.REGEXP, text.clone(), new StringLiteral(
                "^-?(0|[1-9][0-9]*)([.][0-9]+)?([eE][+-]?[0-9]+)?$|^(true|false|null)$"));
        Expr string = new LikePredicate(LikePredicate.Operator.REGEXP, text.clone(), new StringLiteral(
                "^\"([^\"\\\\]|\\\\.)*\"$"));
        Expr scalar = new CompoundPredicate(CompoundPredicate.Operator.OR, number, string);
        Expr result;
        switch (p.getItemType()) {
            case JS_TYPE_OBJECT:
                result = object;
                break;
            case JS_TYPE_ARRAY:
                result = array;
                break;
            case JS_TYPE_SCALAR:
                result = scalar;
                break;
            default:
                result = new CompoundPredicate(CompoundPredicate.Operator.OR, new CompoundPredicate(
                        CompoundPredicate.Operator.OR, object, array), scalar);
        }
        Expr guarded = new FunctionCallExpr("if", new ArrayList<>(List.of(new IsNullPredicate(text.clone(), false),
                new NullLiteral(), result)));
        return negate ? new CompoundPredicate(CompoundPredicate.Operator.NOT, guarded, null) : guarded;
    }

    private static Expr container(Expr text, String open) {
        Expr starts = new LikePredicate(LikePredicate.Operator.LIKE, text.clone(), new StringLiteral(open + "%"));
        Expr parses = new IsNullPredicate(new FunctionCallExpr("parse_json", new ArrayList<>(List.of(text.clone()))), true);
        return new CompoundPredicate(CompoundPredicate.Operator.AND, starts, parses);
    }

    // ------------------------------------------------------------------------------------------------ JSON_EXISTS etc.

    Expr funcExpr(PgQuery.JsonFuncExpr f) {
        if (f.getPassingCount() > 0) {
            throw PgParsingException.unsupported("PASSING in SQL/JSON functions");
        }
        if (!(eb.build(f.getPathspec()) instanceof StringLiteral pathLiteral)) {
            throw PgParsingException.unsupported("a SQL/JSON path that is not a constant");
        }
        String path = SqlJsonPath.translate(pathLiteral.getValue());
        Expr context = PgJson.json(eb.build(f.getContextItem().getRawExpr()));
        switch (f.getOp()) {
            case JSON_EXISTS_OP:
                return exists(f, context, path);
            case JSON_VALUE_OP:
                return jsonValue(f, context, path);
            case JSON_QUERY_OP:
                return jsonQuery(f, context, path);
            default:
                throw PgParsingException.unsupported("JSON_TABLE");
        }
    }

    private Expr exists(PgQuery.JsonFuncExpr f, Expr context, String path) {
        Expr result = new FunctionCallExpr("json_exists", new ArrayList<>(List.of(context, new StringLiteral(path))));
        if (path.contains("[*]")) {
            // json_exists is true for a wildcard over an empty array; PG wants at least one item
            result = new BinaryPredicate(BinaryType.GT, new FunctionCallExpr("json_length", new ArrayList<>(List.of(
                    new FunctionCallExpr("json_query", new ArrayList<>(List.of(context.clone(), new StringLiteral(path))))))),
                    new IntLiteral(0));
        }
        if (f.hasOnError()) {
            switch (f.getOnError().getBtype()) {
                case JSON_BEHAVIOR_FALSE:
                case JSON_BEHAVIOR_TYPE_UNDEFINED:
                    break;
                default:
                    throw PgParsingException.unsupported("JSON_EXISTS with this ON ERROR");
            }
        }
        return result;
    }

    private Expr jsonValue(PgQuery.JsonFuncExpr f, Expr context, String path) {
        Expr found = new FunctionCallExpr("json_query", new ArrayList<>(List.of(context, new StringLiteral(path))));
        Expr container = new InPredicate(new FunctionCallExpr("left", new ArrayList<>(List.of(
                new FunctionCallExpr("json_string", new ArrayList<>(List.of(found.clone()))), new IntLiteral(1)))),
                new ArrayList<>(List.of(new StringLiteral("{"), new StringLiteral("["))), false);
        Expr missing = new CompoundPredicate(CompoundPredicate.Operator.NOT, new FunctionCallExpr("json_exists",
                new ArrayList<>(List.of(context.clone(), new StringLiteral(path)))), null);
        Expr onEmpty = behavior(f.getOnEmpty(), "ON EMPTY");
        Expr onError = behavior(f.getOnError(), "ON ERROR");
        Expr scalar = new FunctionCallExpr("get_json_string", new ArrayList<>(List.of(context.clone(),
                new StringLiteral(path))));
        Expr result = new FunctionCallExpr("if", new ArrayList<>(List.of(missing, onEmpty, new FunctionCallExpr("if",
                new ArrayList<>(List.of(container, onError, scalar))))));
        if (f.hasOutput() && f.getOutput().hasTypeName()) {
            Type type = PgTypeMapper.toType(f.getOutput().getTypeName());
            if (type.isStringType()) {
                result = booleanText(result);
            }
            return new CastExpr(new TypeDef(type), result);
        }
        return booleanText(result);
    }

    /** PG gives a JSON boolean as text in its boolean output form, {@code t} and {@code f}. */
    private static Expr booleanText(Expr text) {
        Expr isTrue = new com.starrocks.sql.ast.expression.BinaryPredicate(
                com.starrocks.sql.ast.expression.BinaryType.EQ, text.clone(), new StringLiteral("true"));
        Expr isFalse = new com.starrocks.sql.ast.expression.BinaryPredicate(
                com.starrocks.sql.ast.expression.BinaryType.EQ, text.clone(), new StringLiteral("false"));
        return new FunctionCallExpr("if", new ArrayList<>(List.of(isTrue, new StringLiteral("t"),
                new FunctionCallExpr("if", new ArrayList<>(List.of(isFalse, new StringLiteral("f"), text))))));
    }

    /** NULL (the default) or DEFAULT expr; ERROR cannot be raised from a function and is refused. */
    private Expr behavior(PgQuery.JsonBehavior b, String where) {
        if (b == null || b.getBtype() == PgQuery.JsonBehaviorType.JSON_BEHAVIOR_TYPE_UNDEFINED
                || b.getBtype() == PgQuery.JsonBehaviorType.JSON_BEHAVIOR_NULL) {
            return new NullLiteral();
        }
        if (b.getBtype() == PgQuery.JsonBehaviorType.JSON_BEHAVIOR_DEFAULT) {
            return new CastExpr(new TypeDef(StringType.STRING), eb.build(b.getExpr()));
        }
        throw PgParsingException.unsupported(b.getBtype().name().replace("JSON_BEHAVIOR_", "") + " " + where);
    }

    private Expr jsonQuery(PgQuery.JsonFuncExpr f, Expr context, String path) {
        boolean wildcard = path.contains("[*]");
        PgQuery.JsonWrapper wrapper = f.getWrapper();
        boolean unconditional = wrapper == PgQuery.JsonWrapper.JSW_UNCONDITIONAL;
        if (wrapper == PgQuery.JsonWrapper.JSW_CONDITIONAL || unconditional && !wildcard
                || !unconditional && wildcard) {
            throw PgParsingException.unsupported("JSON_QUERY with this WRAPPER and path");
        }
        Expr result = new FunctionCallExpr("json_query", new ArrayList<>(List.of(context, new StringLiteral(path))));
        boolean omit = f.getQuotes() == PgQuery.JsonQuotes.JS_QUOTES_OMIT;
        if (f.hasOnEmpty() && f.getOnEmpty().getBtype() != PgQuery.JsonBehaviorType.JSON_BEHAVIOR_NULL
                && f.getOnEmpty().getBtype() != PgQuery.JsonBehaviorType.JSON_BEHAVIOR_TYPE_UNDEFINED) {
            Expr missing = new CompoundPredicate(CompoundPredicate.Operator.NOT, new FunctionCallExpr("json_exists",
                    new ArrayList<>(List.of(context.clone(), new StringLiteral(path)))), null);
            Expr replacement;
            switch (f.getOnEmpty().getBtype()) {
                case JSON_BEHAVIOR_EMPTY_ARRAY:
                case JSON_BEHAVIOR_EMPTY:
                    replacement = new FunctionCallExpr("parse_json", new ArrayList<>(List.of(new StringLiteral("[]"))));
                    break;
                case JSON_BEHAVIOR_EMPTY_OBJECT:
                    replacement = new FunctionCallExpr("parse_json", new ArrayList<>(List.of(new StringLiteral("{}"))));
                    break;
                default:
                    throw PgParsingException.unsupported("JSON_QUERY with this ON EMPTY");
            }
            result = new FunctionCallExpr("if", new ArrayList<>(List.of(missing, replacement, result)));
        }
        if (f.hasOutput() && f.getOutput().hasTypeName()) {
            Type type = PgTypeMapper.toType(f.getOutput().getTypeName());
            if (type.isJsonType()) {
                return result;
            }
            if (type.isStringType() && omit) {
                return new CastExpr(new TypeDef(type), result);
            }
            throw PgParsingException.unsupported("JSON_QUERY RETURNING " + PgTypeMapper.name(f.getOutput().getTypeName())
                    + (omit ? "" : " without OMIT QUOTES"));
        }
        if (omit) {
            throw PgParsingException.unsupported("OMIT QUOTES on a JSON result");
        }
        return result;
    }

    static String lower(String s) {
        return s.toLowerCase(Locale.ROOT);
    }

    static Expr falseLiteral() {
        return new BoolLiteral(false);
    }
}
