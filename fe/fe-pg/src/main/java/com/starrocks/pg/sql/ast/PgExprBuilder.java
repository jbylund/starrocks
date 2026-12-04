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

import com.google.common.collect.Lists;
import com.starrocks.pg.api.PgCatalogProvider;
import com.starrocks.pg.api.PgServices;
import com.starrocks.pg.sql.proto.PgQuery;
import com.starrocks.sql.ast.OrderByElement;
import com.starrocks.sql.ast.QualifiedName;
import com.starrocks.sql.ast.QueryStatement;
import com.starrocks.sql.ast.UnitIdentifier;
import com.starrocks.sql.ast.expression.AnalyticExpr;
import com.starrocks.sql.ast.expression.AnalyticWindow;
import com.starrocks.sql.ast.expression.AnalyticWindowBoundary;
import com.starrocks.sql.ast.expression.ArithmeticExpr;
import com.starrocks.sql.ast.expression.ArrayExpr;
import com.starrocks.sql.ast.expression.BetweenPredicate;
import com.starrocks.sql.ast.expression.BinaryPredicate;
import com.starrocks.sql.ast.expression.BinaryType;
import com.starrocks.sql.ast.expression.BoolLiteral;
import com.starrocks.sql.ast.expression.CaseExpr;
import com.starrocks.sql.ast.expression.CaseWhenClause;
import com.starrocks.sql.ast.expression.CastExpr;
import com.starrocks.sql.ast.expression.CollectionElementExpr;
import com.starrocks.sql.ast.expression.CompoundPredicate;
import com.starrocks.sql.ast.expression.DecimalLiteral;
import com.starrocks.sql.ast.expression.DefaultValueExpr;
import com.starrocks.sql.ast.expression.ExistsPredicate;
import com.starrocks.sql.ast.expression.Expr;
import com.starrocks.sql.ast.expression.FloatLiteral;
import com.starrocks.sql.ast.expression.FunctionCallExpr;
import com.starrocks.sql.ast.expression.FunctionParams;
import com.starrocks.sql.ast.expression.GroupingFunctionCallExpr;
import com.starrocks.sql.ast.expression.InPredicate;
import com.starrocks.sql.ast.expression.InformationFunction;
import com.starrocks.sql.ast.expression.IntLiteral;
import com.starrocks.sql.ast.expression.IntervalLiteral;
import com.starrocks.sql.ast.expression.IsNullPredicate;
import com.starrocks.sql.ast.expression.LargeIntLiteral;
import com.starrocks.sql.ast.expression.LikePredicate;
import com.starrocks.sql.ast.expression.NullLiteral;
import com.starrocks.sql.ast.expression.Parameter;
import com.starrocks.sql.ast.expression.SlotRef;
import com.starrocks.sql.ast.expression.StringLiteral;
import com.starrocks.sql.ast.expression.SubfieldExpr;
import com.starrocks.sql.ast.expression.Subquery;
import com.starrocks.sql.ast.expression.TimestampArithmeticExpr;
import com.starrocks.sql.ast.expression.TypeDef;
import com.starrocks.sql.parser.SyntaxSugars;
import com.starrocks.type.IntegerType;
import com.starrocks.type.Type;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.starrocks.sql.ast.expression.AnalyticWindowBoundary.BoundaryType.CURRENT_ROW;
import static com.starrocks.sql.ast.expression.AnalyticWindowBoundary.BoundaryType.FOLLOWING;
import static com.starrocks.sql.ast.expression.AnalyticWindowBoundary.BoundaryType.PRECEDING;
import static com.starrocks.sql.ast.expression.AnalyticWindowBoundary.BoundaryType.UNBOUNDED_FOLLOWING;
import static com.starrocks.sql.ast.expression.AnalyticWindowBoundary.BoundaryType.UNBOUNDED_PRECEDING;

/**
 * Builds StarRocks expressions from PG expression nodes: literals, operators, predicates, casts, function calls
 * and windows. Function-name and operator mapping is in {@link PgFunctions}.
 */
final class PgExprBuilder {
    // PG frame option bits (nodes/parsenodes.h)
    private static final int FRAME_NONDEFAULT = 0x1;
    private static final int FRAME_RANGE = 0x2;
    private static final int FRAME_ROWS = 0x4;
    private static final int FRAME_BETWEEN = 0x10;
    private static final int FRAME_START_UNBOUNDED_PRECEDING = 0x20;
    private static final int FRAME_START_UNBOUNDED_FOLLOWING = 0x80;
    private static final int FRAME_END_UNBOUNDED_FOLLOWING = 0x100;
    private static final int FRAME_START_CURRENT_ROW = 0x200;
    private static final int FRAME_END_CURRENT_ROW = 0x400;
    private static final int FRAME_START_OFFSET_PRECEDING = 0x800;
    private static final int FRAME_END_OFFSET_PRECEDING = 0x1000;
    private static final int FRAME_START_OFFSET_FOLLOWING = 0x2000;
    private static final int FRAME_END_OFFSET_FOLLOWING = 0x4000;
    private static final int FRAME_EXCLUSION = 0x8000 | 0x10000 | 0x20000;

    // PG interval field masks: INTERVAL_MASK(MONTH=1, YEAR=2, DAY=3, HOUR=10, MINUTE=11, SECOND=12)
    private static final Map<Integer, String> INTERVAL_MASK_UNITS = Map.of(
            1 << 1, "MONTH", 1 << 2, "YEAR", 1 << 3, "DAY", 1 << 10, "HOUR", 1 << 11, "MINUTE", 1 << 12, "SECOND");

    private static final Pattern INTERVAL_TEXT = Pattern.compile(
            "^\\s*([+-]?\\d+(?:\\.\\d+)?)\\s*([a-zA-Z]+)\\s*$");
    private static final Pattern INTEGER_TEXT = Pattern.compile("^-?\\d+$");

    private final PgBuildState st;

    /** Named windows of the SELECT being built, from its WINDOW clause. */
    private Map<String, PgQuery.WindowDef> namedWindows = Map.of();

    private final PgSqlJson sqlJson = new PgSqlJson(this);

    PgExprBuilder(PgBuildState st) {
        this.st = st;
    }

    Map<String, PgQuery.WindowDef> swapNamedWindows(Map<String, PgQuery.WindowDef> windows) {
        Map<String, PgQuery.WindowDef> old = namedWindows;
        namedWindows = windows;
        return old;
    }

    // ------------------------------------------------------------------------------------------------ dispatch

    Expr build(PgQuery.Node node) {
        Expr e = buildNode(node);
        if (e instanceof BinaryPredicate || e instanceof InPredicate || e instanceof BetweenPredicate
                || e instanceof LikePredicate || e instanceof ArithmeticExpr) {
            for (Expr child : e.getChildren()) {
                if (child instanceof Parameter) {
                    st.parameterParents.add(e);
                    break;
                }
            }
        }
        return e;
    }

    private Expr buildNode(PgQuery.Node node) {
        switch (node.getNodeCase()) {
            case A_CONST:
                return constant(node.getAConst());
            case COLUMN_REF:
                return columnRef(node.getColumnRef());
            case PARAM_REF:
                st.maxParam = Math.max(st.maxParam, node.getParamRef().getNumber());
                return new Parameter(node.getParamRef().getNumber() - 1);
            case A_EXPR:
                return aExpr(node.getAExpr());
            case BOOL_EXPR:
                return boolExpr(node.getBoolExpr());
            case NULL_TEST:
                return new IsNullPredicate(build(node.getNullTest().getArg()),
                        node.getNullTest().getNulltesttype() == PgQuery.NullTestType.IS_NOT_NULL);
            case BOOLEAN_TEST:
                return booleanTest(node.getBooleanTest());
            case FUNC_CALL:
                return funcCall(node.getFuncCall());
            case TYPE_CAST:
                return typeCast(node.getTypeCast());
            case SUB_LINK:
                return subLink(node.getSubLink());
            case CASE_EXPR:
                return caseExpr(node.getCaseExpr());
            case COALESCE_EXPR:
                return new FunctionCallExpr("coalesce", buildAll(node.getCoalesceExpr().getArgsList()));
            case MIN_MAX_EXPR:
                return new FunctionCallExpr(node.getMinMaxExpr().getOp() == PgQuery.MinMaxOp.IS_GREATEST
                        ? "greatest" : "least", buildAll(node.getMinMaxExpr().getArgsList()));
            case SQLVALUE_FUNCTION:
                return sqlValueFunction(node.getSqlvalueFunction());
            case A_ARRAY_EXPR:
                return new ArrayExpr(null, buildAll(node.getAArrayExpr().getElementsList()));
            case A_INDIRECTION:
                return indirection(node.getAIndirection());
            case COLLATE_CLAUSE:
                return build(node.getCollateClause().getArg());
            case SET_TO_DEFAULT:
                return new DefaultValueExpr(com.starrocks.sql.parser.NodePosition.ZERO);
            case GROUPING_FUNC:
                return new GroupingFunctionCallExpr("grouping", buildAll(node.getGroupingFunc().getArgsList()));
            case JSON_OBJECT_CONSTRUCTOR:
                return sqlJson.objectConstructor(node.getJsonObjectConstructor());
            case JSON_ARRAY_CONSTRUCTOR:
                return sqlJson.arrayConstructor(node.getJsonArrayConstructor());
            case JSON_OBJECT_AGG:
                return sqlJson.objectAgg(node.getJsonObjectAgg());
            case JSON_ARRAY_AGG:
                return sqlJson.arrayAgg(node.getJsonArrayAgg());
            case JSON_IS_PREDICATE:
                return sqlJson.isJson(node.getJsonIsPredicate(), false);
            case JSON_FUNC_EXPR:
                return sqlJson.funcExpr(node.getJsonFuncExpr());
            case JSON_PARSE_EXPR:
                return PgJson.parse(build(node.getJsonParseExpr().getExpr().getRawExpr()));
            case JSON_SCALAR_EXPR:
                return PgJson.toJson(build(node.getJsonScalarExpr().getExpr()));
            case ROW_EXPR:
                throw PgParsingException.unsupported("row constructors");
            case NAMED_ARG_EXPR:
                throw PgParsingException.unsupported("named function arguments");
            default:
                throw PgParsingException.unsupported("the expression " + PgStatementNames.of(node));
        }
    }

    List<Expr> buildAll(List<PgQuery.Node> nodes) {
        List<Expr> result = new ArrayList<>(nodes.size());
        for (PgQuery.Node n : nodes) {
            result.add(build(n));
        }
        return result;
    }

    // ------------------------------------------------------------------------------------------------ literals

    Expr constant(PgQuery.A_Const c) {
        if (c.getIsnull()) {
            return new NullLiteral();
        }
        switch (c.getValCase()) {
            case IVAL:
                return new IntLiteral(c.getIval().getIval(), IntegerType.INT);
            case FVAL:
                return numeric(c.getFval().getFval());
            case BOOLVAL:
                return new BoolLiteral(c.getBoolval().getBoolval());
            case SVAL:
                return new StringLiteral(c.getSval().getSval());
            default:
                throw PgParsingException.unsupported("bit string literals");
        }
    }

    /** PG hands every integer that does not fit int32, and every decimal, over as text. */
    static Expr numeric(String text) {
        if (INTEGER_TEXT.matcher(text).matches()) {
            BigInteger v = new BigInteger(text);
            if (v.bitLength() <= 63) {
                return new IntLiteral(v.longValue(), IntegerType.BIGINT);
            }
            if (v.bitLength() <= 127) {
                return new LargeIntLiteral(text);
            }
        }
        if (text.indexOf('e') >= 0 || text.indexOf('E') >= 0) {
            return new FloatLiteral(Double.parseDouble(text));
        }
        BigDecimal d = new BigDecimal(text);
        if (d.precision() > 38) {
            return new FloatLiteral(d.doubleValue());
        }
        return new DecimalLiteral(d);
    }

    // ------------------------------------------------------------------------------------------------ names

    /** The string values of a list of String nodes; an A_Star becomes {@code "*"}. */
    static List<String> names(List<PgQuery.Node> nodes) {
        List<String> result = new ArrayList<>(nodes.size());
        for (PgQuery.Node n : nodes) {
            result.add(n.getNodeCase() == PgQuery.Node.NodeCase.A_STAR ? "*" : n.getString().getSval());
        }
        return result;
    }

    private Expr columnRef(PgQuery.ColumnRef ref) {
        List<String> parts = names(ref.getFieldsList());
        if (parts.get(parts.size() - 1).equals("*")) {
            throw PgParsingException.unsupported("* inside an expression");
        }
        if (parts.size() == 3) {
            // schema.table.column against a catalog relation that was substituted and is known by its table name only
            String alias = st.catalogAliases.get((parts.get(0) + "." + parts.get(1)).toLowerCase(java.util.Locale.ROOT));
            if (alias != null) {
                parts = List.of(alias, parts.get(2));
            }
        }
        Expr record = recordColumn(parts);
        if (record != null) {
            return record;
        }
        return new SlotRef(QualifiedName.of(parts));
    }

    /** A column of a record relation ({@code jsonb_to_record(...) AS t(a int)}): a read of its struct. */
    private Expr recordColumn(List<String> parts) {
        if (parts.size() == 1 && st.scalarAliases.containsKey(parts.get(0).toLowerCase(Locale.ROOT))) {
            String alias = parts.get(0);
            return new SlotRef(QualifiedName.of(List.of(alias, st.scalarAliases.get(alias.toLowerCase(Locale.ROOT)))));
        }
        if (st.records.isEmpty() || parts.size() > 2) {
            return null;
        }
        String column = parts.get(parts.size() - 1);
        if (parts.size() == 2) {
            java.util.Map<String, Expr> fields = st.records.get(parts.get(0).toLowerCase(Locale.ROOT));
            Expr read = fields == null ? null : fields.get(column);
            return read == null ? null : read.clone();
        }
        for (java.util.Map<String, Expr> fields : st.records.values()) {
            if (fields.containsKey(column)) {
                return fields.get(column).clone();
            }
        }
        return null;
    }

    // ------------------------------------------------------------------------------------------------ operators

    private Expr boolExpr(PgQuery.BoolExpr e) {
        List<Expr> args = buildAll(e.getArgsList());
        switch (e.getBoolop()) {
            case NOT_EXPR:
                return new CompoundPredicate(CompoundPredicate.Operator.NOT, args.get(0), null);
            case AND_EXPR:
                return fold(CompoundPredicate.Operator.AND, args);
            default:
                return fold(CompoundPredicate.Operator.OR, args);
        }
    }

    private static Expr fold(CompoundPredicate.Operator op, List<Expr> args) {
        Expr result = args.get(0);
        for (int i = 1; i < args.size(); i++) {
            result = new CompoundPredicate(op, result, args.get(i));
        }
        return result;
    }

    private static Expr not(Expr e) {
        return new CompoundPredicate(CompoundPredicate.Operator.NOT, e, null);
    }

    private Expr booleanTest(PgQuery.BooleanTest t) {
        Expr arg = build(t.getArg());
        switch (t.getBooltesttype()) {
            case IS_TRUE:
                return new FunctionCallExpr("coalesce", List.of(arg, new BoolLiteral(false)));
            case IS_NOT_TRUE:
                return not(new FunctionCallExpr("coalesce", List.of(arg, new BoolLiteral(false))));
            case IS_FALSE:
                return not(new FunctionCallExpr("coalesce", List.of(arg, new BoolLiteral(true))));
            case IS_NOT_FALSE:
                return new FunctionCallExpr("coalesce", List.of(arg, new BoolLiteral(true)));
            case IS_UNKNOWN:
                return new IsNullPredicate(arg, false);
            default:
                return new IsNullPredicate(arg, true);
        }
    }

    private Expr aExpr(PgQuery.A_Expr e) {
        switch (e.getKind()) {
            case AEXPR_OP:
                return operator(e);
            case AEXPR_OP_ANY:
            case AEXPR_OP_ALL:
                return quantified(e);
            case AEXPR_DISTINCT:
                return not(new BinaryPredicate(BinaryType.EQ_FOR_NULL, build(e.getLexpr()), build(e.getRexpr())));
            case AEXPR_NOT_DISTINCT:
                return new BinaryPredicate(BinaryType.EQ_FOR_NULL, build(e.getLexpr()), build(e.getRexpr()));
            case AEXPR_NULLIF:
                return new FunctionCallExpr("nullif", List.of(build(e.getLexpr()), build(e.getRexpr())));
            case AEXPR_IN: {
                boolean notIn = operatorName(e).equals("<>");
                Expr left = build(e.getLexpr());
                return new InPredicate(left, buildAll(e.getRexpr().getList().getItemsList()), notIn);
            }
            case AEXPR_LIKE: {
                Expr like = new LikePredicate(LikePredicate.Operator.LIKE, build(e.getLexpr()), likePattern(e.getRexpr()));
                return operatorName(e).equals("!~~") ? not(like) : like;
            }
            case AEXPR_ILIKE: {
                // the same rewrite StarRocks applies to ilike(a, b): compare the lower-cased operands
                Expr ilike = new LikePredicate(LikePredicate.Operator.LIKE, lower(build(e.getLexpr())),
                        lower(likePattern(e.getRexpr())));
                return operatorName(e).equals("!~~*") ? not(ilike) : ilike;
            }
            case AEXPR_BETWEEN:
            case AEXPR_NOT_BETWEEN:
                return between(e, e.getKind() == PgQuery.A_Expr_Kind.AEXPR_NOT_BETWEEN, false);
            case AEXPR_BETWEEN_SYM:
            case AEXPR_NOT_BETWEEN_SYM:
                return between(e, e.getKind() == PgQuery.A_Expr_Kind.AEXPR_NOT_BETWEEN_SYM, true);
            default:
                throw PgParsingException.unsupported("SIMILAR TO");
        }
    }

    /** {@code LIKE x ESCAPE y} arrives as {@code like_escape(x, y)}; StarRocks has no ESCAPE clause. */
    private Expr likePattern(PgQuery.Node rexpr) {
        if (rexpr.getNodeCase() == PgQuery.Node.NodeCase.FUNC_CALL
                && PgFunctions.lastName(rexpr.getFuncCall()).equals("like_escape")) {
            PgQuery.FuncCall call = rexpr.getFuncCall();
            Expr pattern = build(call.getArgs(0));
            Expr escape = build(call.getArgs(1));
            return likeEscape(pattern, escape);
        }
        return build(rexpr);
    }

    /**
     * StarRocks escapes with a backslash and has no ESCAPE clause. With the escape character {@code c}, {@code cX} is a
     * literal {@code X} and a backslash is an ordinary character in PG; the pattern is rewritten to the backslash form.
     */
    private static Expr likeEscape(Expr pattern, Expr escape) {
        if (!(escape instanceof StringLiteral esc) || esc.getValue().length() > 1) {
            throw PgParsingException.unsupported("LIKE ... ESCAPE with an escape that is not a single character");
        }
        String c = esc.getValue();
        if (c.equals("\\")) {
            return pattern;
        }
        if (c.isEmpty()) {
            // no escape character: every backslash is an ordinary character
            return new FunctionCallExpr("replace", List.of(pattern, new StringLiteral("\\"), new StringLiteral("\\\\")));
        }
        if (pattern instanceof StringLiteral p) {
            StringBuilder out = new StringBuilder();
            String text = p.getValue();
            for (int i = 0; i < text.length(); i++) {
                char ch = text.charAt(i);
                if (text.startsWith(c, i)) {
                    if (i + 1 < text.length()) {
                        i++;
                        char literal = text.charAt(i);
                        if (literal == '%' || literal == '_' || literal == '\\') {
                            out.append('\\');
                        }
                        out.append(literal);
                    }
                } else if (ch == '\\') {
                    out.append("\\\\");
                } else {
                    out.append(ch);
                }
            }
            return new StringLiteral(out.toString());
        }
        // not a constant: double the backslashes, mark escaped escapes, turn the escape into a backslash
        Expr doubled = new FunctionCallExpr("replace", List.of(pattern, new StringLiteral("\\"), new StringLiteral("\\\\")));
        Expr marked = new FunctionCallExpr("replace", List.of(doubled, new StringLiteral(c + c), new StringLiteral("\u0001")));
        Expr escaped = new FunctionCallExpr("replace", List.of(marked, new StringLiteral(c), new StringLiteral("\\")));
        Expr literal = c.equals("%") || c.equals("_") ? new StringLiteral("\\" + c) : new StringLiteral(c);
        return new FunctionCallExpr("replace", List.of(escaped, new StringLiteral("\u0001"), literal));
    }

    private static final Pattern INTERVAL_PART = Pattern.compile("([+-]?\\d+(?:\\.\\d+)?)\\s*([a-zA-Z]+)");

    /** The single-unit parts of a constant interval such as {@code '1 day 2 hours'}, or null for any other operand. */
    private static List<Expr> compoundInterval(PgQuery.Node node) {
        if (node.getNodeCase() != PgQuery.Node.NodeCase.TYPE_CAST || !PgTypeMapper.isInterval(node.getTypeCast().getTypeName())
                || node.getTypeCast().getTypeName().getTypmodsCount() > 0
                || node.getTypeCast().getArg().getNodeCase() != PgQuery.Node.NodeCase.A_CONST
                || !node.getTypeCast().getArg().getAConst().hasSval()) {
            return null;
        }
        String text = node.getTypeCast().getArg().getAConst().getSval().getSval();
        if (INTERVAL_TEXT.matcher(text).matches()) {
            return null;
        }
        String rest = INTERVAL_PART.matcher(text).replaceAll("").trim();
        if (!rest.isEmpty()) {
            return null;
        }
        List<Expr> parts = new ArrayList<>();
        Matcher m = INTERVAL_PART.matcher(text);
        while (m.find()) {
            if (new java.math.BigDecimal(m.group(1)).signum() != 0) {
                parts.add(intervalLiteral(m.group(1), normalizeUnit(m.group(2))));
            }
        }
        return parts.isEmpty() ? null : parts;
    }

    private Expr between(PgQuery.A_Expr e, boolean not, boolean symmetric) {
        List<PgQuery.Node> bounds = e.getRexpr().getList().getItemsList();
        Expr value = build(e.getLexpr());
        Expr lo = build(bounds.get(0));
        Expr hi = build(bounds.get(1));
        if (!symmetric) {
            return new BetweenPredicate(value, lo, hi, not);
        }
        Expr either = new CompoundPredicate(CompoundPredicate.Operator.OR,
                new BetweenPredicate(value, lo, hi, false),
                new BetweenPredicate(value.clone(), hi.clone(), lo.clone(), false));
        return not ? not(either) : either;
    }

    /** The operator text of an A_Expr, without a schema: {@code OPERATOR(pg_catalog.~)} is {@code ~}. */
    static String operatorName(PgQuery.A_Expr e) {
        List<String> parts = names(e.getNameList());
        return parts.get(parts.size() - 1);
    }

    private Expr operator(PgQuery.A_Expr e) {
        String op = operatorName(e);
        if (!e.hasLexpr()) {
            return unary(op, build(e.getRexpr()));
        }
        Expr left = build(e.getLexpr());
        if ((op.equals("+") || op.equals("-")) && compoundInterval(e.getRexpr()) != null) {
            // a datetime plus an interval of several units is the datetime plus each unit in turn
            ArithmeticExpr.Operator arith = op.equals("+") ? ArithmeticExpr.Operator.ADD : ArithmeticExpr.Operator.SUBTRACT;
            Expr result = left;
            for (Expr part : compoundInterval(e.getRexpr())) {
                result = arithmetic(arith, result, part);
            }
            return result;
        }
        Expr right = build(e.getRexpr());
        switch (op) {
            case "+":
                return arithmetic(ArithmeticExpr.Operator.ADD, left, right);
            case "-":
                return arithmetic(ArithmeticExpr.Operator.SUBTRACT, left, right);
            case "*":
                return arithmetic(ArithmeticExpr.Operator.MULTIPLY, left, right);
            case "%":
                return arithmetic(ArithmeticExpr.Operator.MOD, left, right);
            case "/":
                return divide(left, right);
            case "^":
                return new FunctionCallExpr("pow", List.of(left, right));
            case "&":
                return new ArithmeticExpr(ArithmeticExpr.Operator.BITAND, left, right);
            case "|":
                return new ArithmeticExpr(ArithmeticExpr.Operator.BITOR, left, right);
            case "#":
                return new ArithmeticExpr(ArithmeticExpr.Operator.BITXOR, left, right);
            case "<<":
                return new FunctionCallExpr("bit_shift_left", List.of(left, right));
            case ">>":
                return new FunctionCallExpr("bit_shift_right", List.of(left, right));
            case "||":
                if (isArrayNode(e.getLexpr()) || isArrayNode(e.getRexpr())) {
                    // array || array is array_cat in PG, where a NULL operand counts as an empty array
                    return new FunctionCallExpr("if", List.of(new IsNullPredicate(left.clone(), false), right,
                            new FunctionCallExpr("if", List.of(new IsNullPredicate(right.clone(), false), left,
                                    new FunctionCallExpr("array_concat", List.of(left.clone(), right.clone()))))));
                }
                return new FunctionCallExpr("concat", List.of(left, right));
            case "=":
                return comparison(BinaryType.EQ, left, right);
            case "<>":
            case "!=":
                return comparison(BinaryType.NE, left, right);
            case "<":
                return comparison(BinaryType.LT, left, right);
            case "<=":
                return comparison(BinaryType.LE, left, right);
            case ">":
                return comparison(BinaryType.GT, left, right);
            case ">=":
                return comparison(BinaryType.GE, left, right);
            case "~~":
                return new LikePredicate(LikePredicate.Operator.LIKE, left, right);
            case "!~~":
                return not(new LikePredicate(LikePredicate.Operator.LIKE, left, right));
            case "~":
                return new LikePredicate(LikePredicate.Operator.REGEXP, left, right);
            case "!~":
                return not(new LikePredicate(LikePredicate.Operator.REGEXP, left, right));
            case "~*":
                return new LikePredicate(LikePredicate.Operator.REGEXP, lower(left), lower(right));
            case "!~*":
                return not(new LikePredicate(LikePredicate.Operator.REGEXP, lower(left), lower(right)));
            case "@>":
            case "<@":
                return containment(op.equals("@>") ? left : right, op.equals("@>") ? right : left);
            case "#>":
            case "#>>":
            case "?":
            case "?|":
            case "?&":
                return PgJson.operator(op, left, right).orElseThrow();
            case "&&":
                return new FunctionCallExpr("arrays_overlap", List.of(left, right));
            case "->":
                return jsonAccess(false, left, right);
            case "->>":
                return jsonAccess(true, left, right);
            default:
                throw PgParsingException.unsupported("the operator " + op);
        }
    }

    private static Expr lower(Expr e) {
        return new FunctionCallExpr("lower", List.of(e));
    }

    private static Expr jsonAccess(boolean text, Expr json, Expr key) {
        Optional<List<PgJson.Step>> step = PgJson.singleStep(key);
        if (step.isEmpty()) {
            throw PgParsingException.unsupported("a JSON path that is not a constant");
        }
        return PgJson.extract(json, step.get(), text);
    }

    /** {@code @>}: array containment, or JSON containment once the type pass has found a JSON operand. */
    private Expr containment(Expr container, Expr candidate) {
        int index = st.containments.size();
        FunctionCallExpr contains = new FunctionCallExpr("array_contains_all", new ArrayList<>(List.of(container,
                candidate)));
        st.containments.add(contains);
        if (st.jsonContains.contains(index) || PgJson.isJson(container, candidate)) {
            return PgJson.contains(container, candidate);
        }
        return contains;
    }

    private Expr unary(String op, Expr operand) {
        switch (op) {
            case "-":
                if (operand instanceof IntLiteral i && i.getValue() != Long.MIN_VALUE) {
                    return new IntLiteral(-i.getValue(), i.getType());
                }
                return new ArithmeticExpr(ArithmeticExpr.Operator.MULTIPLY, new IntLiteral(-1, IntegerType.INT), operand);
            case "+":
                return operand;
            case "~":
                return new ArithmeticExpr(ArithmeticExpr.Operator.BITNOT, operand, null);
            case "@":
                return new FunctionCallExpr("abs", List.of(operand));
            case "|/":
                return new FunctionCallExpr("sqrt", List.of(operand));
            case "||/":
                return new FunctionCallExpr("cbrt", List.of(operand));
            default:
                throw PgParsingException.unsupported("the prefix operator " + op);
        }
    }

    /** {@code +}, {@code -}, {@code *} and {@code %}; {@code INTERVAL} operands become timestamp arithmetic. */
    private Expr arithmetic(ArithmeticExpr.Operator op, Expr left, Expr right) {
        if (left instanceof IntervalLiteral interval) {
            if (op == ArithmeticExpr.Operator.MULTIPLY) {
                return new IntervalLiteral(new ArithmeticExpr(op, interval.getValue(), right), interval.getUnitIdentifier());
            }
            if (op == ArithmeticExpr.Operator.ADD) {
                return new TimestampArithmeticExpr(op, right, interval.getValue(),
                        interval.getUnitIdentifier().getDescription(), true);
            }
            throw PgParsingException.unsupported("subtracting from an interval");
        }
        if (right instanceof IntervalLiteral interval) {
            if (op == ArithmeticExpr.Operator.MULTIPLY) {
                return new IntervalLiteral(new ArithmeticExpr(op, left, interval.getValue()), interval.getUnitIdentifier());
            }
            if (op == ArithmeticExpr.Operator.ADD || op == ArithmeticExpr.Operator.SUBTRACT) {
                return new TimestampArithmeticExpr(op, left, interval.getValue(),
                        interval.getUnitIdentifier().getDescription(), false);
            }
            throw PgParsingException.unsupported("this arithmetic on an interval");
        }
        if (op == ArithmeticExpr.Operator.SUBTRACT && !isNumericLiteral(left) && !isNumericLiteral(right)) {
            // two dates: PG gives the difference in days as an integer; the type pass tells which subtractions they are
            int index = st.subtractions.size();
            ArithmeticExpr difference = new ArithmeticExpr(op, left, right);
            st.subtractions.add(difference);
            if (st.dateDiffs.contains(index)) {
                return new CastExpr(new TypeDef(IntegerType.INT), new FunctionCallExpr("datediff",
                        new ArrayList<>(List.of(left.clone(), right.clone()))));
            }
            return difference;
        }
        return new ArithmeticExpr(op, left, right);
    }

    private static boolean isNumericLiteral(Expr e) {
        return e instanceof IntLiteral || e instanceof DecimalLiteral || e instanceof FloatLiteral
                || e instanceof LargeIntLiteral;
    }

    /** Registers the division with the rewrite state; see {@link PgStatementBuilders}. */
    Expr divide(Expr left, Expr right) {
        if (left instanceof IntervalLiteral || right instanceof IntervalLiteral) {
            throw PgParsingException.unsupported("dividing by or into an interval");
        }
        ArithmeticExpr.Operator op = st.divideOperator();
        if (isIntegerConstant(left) && isIntegerConstant(right)) {
            op = ArithmeticExpr.Operator.INT_DIVIDE;
        }
        ArithmeticExpr e = new ArithmeticExpr(op, left, right);
        st.divisions.add(e);
        return e;
    }

    /** An integer literal, or integer division of such; known to be integer without analysis. */
    private static boolean isIntegerConstant(Expr e) {
        return e instanceof IntLiteral || e instanceof ArithmeticExpr a
                && a.getOp() == ArithmeticExpr.Operator.INT_DIVIDE && isIntegerConstant(a.getChild(0))
                && isIntegerConstant(a.getChild(1));
    }

    /** {@code x = ANY (array)} and {@code x <> ALL (array)}. */
    private Expr quantified(PgQuery.A_Expr e) {
        String op = operatorName(e);
        boolean any = e.getKind() == PgQuery.A_Expr_Kind.AEXPR_OP_ANY;
        PgQuery.Node arrayNode = e.getRexpr();
        Expr left = build(e.getLexpr());
        boolean equality = op.equals("=");
        boolean inequality = op.equals("<>") || op.equals("!=");
        if (!((any && equality) || (!any && inequality))) {
            throw PgParsingException.unsupported("the quantified comparison " + op + (any ? " ANY" : " ALL"));
        }
        if (arrayNode.getNodeCase() == PgQuery.Node.NodeCase.A_ARRAY_EXPR
                && arrayNode.getAArrayExpr().getElementsCount() > 0) {
            return new InPredicate(left, buildAll(arrayNode.getAArrayExpr().getElementsList()), !any);
        }
        if (arrayNode.getNodeCase() == PgQuery.Node.NodeCase.A_CONST && arrayNode.getAConst().hasSval()) {
            List<Expr> items = arrayItems(arrayNode.getAConst().getSval().getSval());
            if (items != null && !items.isEmpty()) {
                return new InPredicate(left, items, !any);
            }
        }
        Expr contains = new FunctionCallExpr("array_contains", List.of(build(arrayNode), left));
        return any ? contains : not(contains);
    }

    private Expr subLink(PgQuery.SubLink s) {
        QueryStatement query = st.queries.query(s.getSubselect().getSelectStmt());
        switch (s.getSubLinkType()) {
            case EXISTS_SUBLINK:
                return new ExistsPredicate(new Subquery(query), false);
            case EXPR_SUBLINK: {
                Expr joined = PgSubqueryRewriter.scalarMembership(st.queries.query(s.getSubselect().getSelectStmt()),
                        () -> st.queries.query(s.getSubselect().getSelectStmt()));
                return joined != null ? joined : new Subquery(query);
            }
            case ANY_SUBLINK: {
                String op = s.getOperNameCount() == 0 ? "=" : names(s.getOperNameList()).get(s.getOperNameCount() - 1);
                if (!op.equals("=")) {
                    throw PgParsingException.unsupported("the comparison " + op + " ANY (subquery)");
                }
                return new InPredicate(build(s.getTestexpr()), new Subquery(query), false);
            }
            case ALL_SUBLINK: {
                String op = names(s.getOperNameList()).get(s.getOperNameCount() - 1);
                if (!op.equals("<>") && !op.equals("!=")) {
                    throw PgParsingException.unsupported("the comparison " + op + " ALL (subquery)");
                }
                return new InPredicate(build(s.getTestexpr()), new Subquery(query), true);
            }
            case ARRAY_SUBLINK: {
                Expr array = PgSubqueryRewriter.membershipArray(st.queries.query(s.getSubselect().getSelectStmt()),
                        () -> st.queries.query(s.getSubselect().getSelectStmt()));
                if (array == null) {
                    array = PgSubqueryRewriter.arraySubquery(query);
                }
                if (array == null) {
                    throw PgParsingException.unsupported("ARRAY(subquery) of this query");
                }
                return array;
            }
            default:
                throw PgParsingException.unsupported("this subquery form");
        }
    }

    private Expr caseExpr(PgQuery.CaseExpr c) {
        List<CaseWhenClause> whens = new ArrayList<>();
        for (PgQuery.Node w : c.getArgsList()) {
            whens.add(new CaseWhenClause(build(w.getCaseWhen().getExpr()), build(w.getCaseWhen().getResult())));
        }
        return new CaseExpr(c.hasArg() ? build(c.getArg()) : null, whens,
                c.hasDefresult() ? build(c.getDefresult()) : null);
    }

    /**
     * int2vector and oidvector columns are subscripted from 0 in PG and arrays from 1 here, and PG gives NULL for a subscript
     * outside the array where StarRocks raises an error.
     */
    private Expr subscript(PgQuery.Node arg, Expr index) {
        if (index instanceof IntLiteral lit && lit.getLongValue() >= 1 && !isVector(arg)) {
            return index;
        }
        Expr shifted = isVector(arg) ? new ArithmeticExpr(ArithmeticExpr.Operator.ADD, index, new IntLiteral(1)) : index;
        return new FunctionCallExpr("if", List.of(new BinaryPredicate(BinaryType.GE, shifted.clone(), new IntLiteral(1)),
                shifted, new NullLiteral()));
    }

    private boolean isVector(PgQuery.Node arg) {
        if (arg.getNodeCase() != PgQuery.Node.NodeCase.COLUMN_REF) {
            return false;
        }
        List<String> parts = names(arg.getColumnRef().getFieldsList());
        return ZERO_BASED.contains(parts.get(parts.size() - 1).toLowerCase(java.util.Locale.ROOT))
                || st.zeroBased.contains(parts.get(parts.size() - 1).toLowerCase(java.util.Locale.ROOT));
    }

    /** The columns of the catalog that are int2vector or oidvector. */
    static final java.util.Set<String> ZERO_BASED = java.util.Set.of("indkey", "indoption", "indclass", "indcollation",
            "proargtypes");

    private Expr indirection(PgQuery.A_Indirection ind) {
        Expr base = build(ind.getArg());
        for (PgQuery.Node step : ind.getIndirectionList()) {
            switch (step.getNodeCase()) {
                case A_INDICES: {
                    PgQuery.A_Indices idx = step.getAIndices();
                    if (idx.getIsSlice()) {
                        throw PgParsingException.unsupported("array slices");
                    }
                    base = new CollectionElementExpr(base, subscript(ind.getArg(), build(idx.getUidx())), true);
                    break;
                }
                case STRING:
                    base = new SubfieldExpr(base, List.of(step.getString().getSval()));
                    break;
                default:
                    throw PgParsingException.unsupported("this field selection");
            }
        }
        return base;
    }

    // ------------------------------------------------------------------------------------------------ casts

    private Expr typeCast(PgQuery.TypeCast tc) {
        PgQuery.TypeName tn = tc.getTypeName();
        if (PgTypeMapper.isInterval(tn)) {
            return interval(tc);
        }
        String typeName = PgTypeMapper.name(tn);
        if (PgTypeMapper.isRegType(typeName) && tn.getArrayBoundsCount() == 0) {
            return regCast(typeName, build(tc.getArg()));
        }
        // reg-type value to text: the catalog provider renders the name
        if (isTextType(typeName) && tc.getArg().getNodeCase() == PgQuery.Node.NodeCase.TYPE_CAST) {
            PgQuery.TypeCast inner = tc.getArg().getTypeCast();
            String innerName = PgTypeMapper.name(inner.getTypeName());
            if (PgTypeMapper.isRegType(innerName) && inner.getTypeName().getArrayBoundsCount() == 0) {
                return providerFunction(innerName + "_name", List.of(build(inner.getArg())))
                        .orElseThrow(() -> PgParsingException.unsupported("casting " + innerName + " to text"));
            }
        }
        Type target = PgTypeMapper.toType(tn);
        if (tc.getArg().getNodeCase() == PgQuery.Node.NodeCase.A_CONST && tc.getArg().getAConst().hasSval()
                && target.isArrayType()) {
            Expr array = arrayLiteral(tc.getArg().getAConst().getSval().getSval(), (com.starrocks.type.ArrayType) target);
            if (array != null) {
                return array;
            }
        }
        if (target.isBoolean() && tc.getArg().getNodeCase() == PgQuery.Node.NodeCase.A_CONST
                && tc.getArg().getAConst().hasSval()) {
            return new BoolLiteral(pgBoolean(tc.getArg().getAConst().getSval().getSval()));
        }
        Expr arg = build(tc.getArg());
        if (target.isFixedPointType() && !(arg instanceof StringLiteral) && !(arg instanceof IntLiteral)) {
            // PG rounds a fractional value when it casts to an integer, StarRocks truncates; the type pass decides
            int index = st.intCasts.size();
            CastExpr cast = new CastExpr(new TypeDef(target), arg);
            st.intCasts.add(cast);
            if (st.roundCasts.contains(index)) {
                cast = new CastExpr(new TypeDef(target), new FunctionCallExpr("round", List.of(arg)));
                st.intCasts.set(index, cast);
            }
            return cast;
        }
        return new CastExpr(new TypeDef(target), arg);
    }

    /** PG's boolean input: any unambiguous prefix of true, false, yes, no, on, off, and 1 and 0. */
    private static boolean pgBoolean(String text) {
        String t = text.trim().toLowerCase(java.util.Locale.ROOT);
        if (!t.isEmpty()) {
            if ("true".startsWith(t) || "yes".startsWith(t) || t.equals("1") || (t.length() >= 2 && "on".startsWith(t))) {
                return true;
            }
            if ("false".startsWith(t) || "no".startsWith(t) || t.equals("0") || (t.length() >= 2 && "off".startsWith(t))) {
                return false;
            }
        }
        throw PgParsingException.of("22P02", "invalid input syntax for type boolean: \"" + text + "\"");
    }

    private static boolean isTextType(String name) {
        return name.equals("text") || name.equals("varchar") || name.equals("name") || name.equals("bpchar");
    }

    /** Whether the node is certainly an array (ARRAY[...], ARRAY(subquery) or a cast to an array type). */
    private static boolean isArrayNode(PgQuery.Node n) {
        switch (n.getNodeCase()) {
            case A_ARRAY_EXPR:
                return true;
            case SUB_LINK:
                return n.getSubLink().getSubLinkType() == PgQuery.SubLinkType.ARRAY_SUBLINK;
            case TYPE_CAST:
                return n.getTypeCast().getTypeName().getArrayBoundsCount() > 0;
            default:
                return false;
        }
    }

    /**
     * A comparison with a PG array literal in string form, such as {@code indkey = '{0}'}. The literal reads as an array of
     * the other operand's element type; the type pass finds that type and the next round builds the array.
     */
    private Expr comparison(BinaryType type, Expr left, Expr right) {
        boolean literalRight = right instanceof StringLiteral r && arrayItems(r.getValue()) != null;
        boolean literalLeft = left instanceof StringLiteral l && arrayItems(l.getValue()) != null;
        if (literalRight == literalLeft) {
            return new BinaryPredicate(type, left, right);
        }
        int index = st.arrayCompares.size();
        com.starrocks.type.Type known = st.arrayTypes.get(index);
        if (known instanceof com.starrocks.type.ArrayType array) {
            if (literalRight) {
                right = arrayLiteral(((StringLiteral) right).getValue(), array);
            } else {
                left = arrayLiteral(((StringLiteral) left).getValue(), array);
            }
        }
        BinaryPredicate predicate = new BinaryPredicate(type, left, right);
        st.arrayCompares.add(new PgBuildState.ArrayCompare(predicate, literalRight));
        return predicate;
    }

    /** {@code '{1,2,3}'::int[]} becomes {@code CAST(ARRAY[1,2,3] AS ARRAY<INT>)}; null when the text is not simple. */
    private static Expr arrayLiteral(String text, com.starrocks.type.ArrayType target) {
        List<Expr> items = arrayItems(text);
        if (items == null) {
            return null;
        }
        return new CastExpr(new TypeDef(target), new ArrayExpr(null, items));
    }

    /** The elements of a simple PG array literal such as {@code {1,2,3}} as string literals; null when it is not simple. */
    private static List<Expr> arrayItems(String text) {
        String t = text.trim();
        if (!t.startsWith("{") || !t.endsWith("}") || t.indexOf('{', 1) >= 0 || t.contains("\"") || t.contains("\\")) {
            return null;
        }
        String inner = t.substring(1, t.length() - 1).trim();
        List<Expr> items = new ArrayList<>();
        if (!inner.isEmpty()) {
            for (String piece : inner.split(",", -1)) {
                String p = piece.trim();
                items.add(p.equalsIgnoreCase("null") ? new NullLiteral() : new StringLiteral(p));
            }
        }
        return items;
    }

    private Expr regCast(String regType, Expr argument) {
        return providerFunction(regType, List.of(argument)).orElseThrow(() ->
                PgParsingException.unsupported("a cast to " + regType + " without the PG catalog"));
    }

    private Expr interval(PgQuery.TypeCast tc) {
        PgQuery.TypeName tn = tc.getTypeName();
        if (tc.getArg().getNodeCase() != PgQuery.Node.NodeCase.A_CONST || !tc.getArg().getAConst().hasSval()) {
            throw PgParsingException.unsupported("an interval that is not a string constant");
        }
        String value = tc.getArg().getAConst().getSval().getSval();
        if (tn.getTypmodsCount() > 0) {
            PgQuery.Node mask = tn.getTypmods(0);
            if (mask.getNodeCase() == PgQuery.Node.NodeCase.A_CONST && mask.getAConst().hasIval()) {
                String unit = INTERVAL_MASK_UNITS.get(mask.getAConst().getIval().getIval());
                if (unit != null) {
                    return intervalLiteral(value.trim(), unit);
                }
            }
        }
        Matcher m = INTERVAL_TEXT.matcher(value);
        if (!m.matches()) {
            throw PgParsingException.unsupported("the interval '" + value + "' (only a single unit is supported)");
        }
        return intervalLiteral(m.group(1), normalizeUnit(m.group(2)));
    }

    private static Expr intervalLiteral(String amount, String unit) {
        Expr value = INTEGER_TEXT.matcher(amount).matches() ? new IntLiteral(Long.parseLong(amount)) : numeric(amount);
        return new IntervalLiteral(value, new UnitIdentifier(unit));
    }

    private static String normalizeUnit(String text) {
        String u = text.toLowerCase(Locale.ROOT);
        if (u.endsWith("s") && u.length() > 1) {
            u = u.substring(0, u.length() - 1);
        }
        switch (u) {
            case "year":
            case "yr":
            case "y":
                return "YEAR";
            case "month":
            case "mon":
                return "MONTH";
            case "week":
            case "w":
                return "WEEK";
            case "day":
            case "d":
                return "DAY";
            case "hour":
            case "hr":
            case "h":
                return "HOUR";
            case "minute":
            case "min":
            case "m":
                return "MINUTE";
            case "second":
            case "sec":
                return "SECOND";
            case "millisecond":
            case "msec":
            case "ms":
                return "MILLISECOND";
            case "microsecond":
            case "usec":
            case "us":
                return "MICROSECOND";
            default:
                throw PgParsingException.unsupported("the interval unit " + text);
        }
    }

    // ------------------------------------------------------------------------------------------------ catalog

    /** Asks the catalog provider (WS4) to resolve a session function; empty when there is none or it declines. */
    Optional<Expr> providerFunction(String name, List<Expr> args) {
        Optional<PgCatalogProvider> provider = PgServices.catalog();
        if (provider.isEmpty()) {
            return Optional.empty();
        }
        return provider.get().resolveFunction(name, args, st.session).map(PgExprBuilder::explicitCasts);
    }

    /**
     * A cast the provider built from a {@code Type} has no {@code TypeDef}, and the StarRocks analyzer compares an explicit
     * cast with it by dereferencing the missing {@code TypeDef}. Every cast of this tree becomes an explicit one.
     */
    private static Expr explicitCasts(Expr e) {
        for (int i = 0; i < e.getChildren().size(); i++) {
            Expr child = e.getChild(i);
            Expr changed = explicitCasts(child);
            if (changed != child) {
                e.setChild(i, changed);
            }
        }
        if (e instanceof CastExpr cast && cast.getTargetTypeDef() == null) {
            return new CastExpr(new TypeDef(cast.getType()), cast.getChild(0));
        }
        return e;
    }

    private Expr sqlValueFunction(PgQuery.SQLValueFunction f) {
        switch (f.getOp()) {
            case SVFOP_CURRENT_DATE:
                return new FunctionCallExpr("curdate", new ArrayList<>());
            case SVFOP_CURRENT_TIME:
            case SVFOP_CURRENT_TIME_N:
            case SVFOP_LOCALTIME:
            case SVFOP_LOCALTIME_N:
                return new FunctionCallExpr("curtime", new ArrayList<>());
            case SVFOP_CURRENT_TIMESTAMP:
            case SVFOP_CURRENT_TIMESTAMP_N:
            case SVFOP_LOCALTIMESTAMP:
            case SVFOP_LOCALTIMESTAMP_N:
                return new FunctionCallExpr("now", new ArrayList<>());
            case SVFOP_CURRENT_CATALOG:
                return providerFunction("current_database", List.of()).orElseGet(() -> new InformationFunction("CATALOG"));
            case SVFOP_CURRENT_SCHEMA:
                return providerFunction("current_schema", List.of()).orElseGet(() -> new InformationFunction("SCHEMA"));
            case SVFOP_SESSION_USER:
                return providerFunction("session_user", List.of()).orElseGet(() -> new InformationFunction("USER"));
            default:
                return providerFunction("current_user", List.of())
                        .orElseGet(() -> new InformationFunction("CURRENT_USER"));
        }
    }

    // ------------------------------------------------------------------------------------------------ functions

    private Expr funcCall(PgQuery.FuncCall f) {
        Expr call = PgFunctions.build(this, st, f);
        if (f.hasOver()) {
            return window(call, f.getOver());
        }
        return call;
    }

    /** Wraps the call in OVER (...); the call must be a plain function call. */
    Expr window(Expr call, PgQuery.WindowDef over) {
        if (!(call instanceof FunctionCallExpr fn)) {
            throw PgParsingException.unsupported("a window over this function");
        }
        PgQuery.WindowDef def = resolveWindow(over);
        fn.setIsAnalyticFnCall(true);
        List<Expr> partition = buildAll(def.getPartitionClauseList());
        List<OrderByElement> order = new ArrayList<>();
        for (PgQuery.Node s : def.getOrderClauseList()) {
            order.add(sortBy(s.getSortBy()));
        }
        return new AnalyticExpr(fn, partition, order, frame(def), null);
    }

    private PgQuery.WindowDef resolveWindow(PgQuery.WindowDef over) {
        if (!over.getName().isEmpty()) {
            return lookupWindow(over.getName());
        }
        if (!over.getRefname().isEmpty()) {
            PgQuery.WindowDef base = lookupWindow(over.getRefname());
            PgQuery.WindowDef.Builder merged = base.toBuilder();
            if (over.getPartitionClauseCount() > 0) {
                merged.clearPartitionClause().addAllPartitionClause(over.getPartitionClauseList());
            }
            if (over.getOrderClauseCount() > 0) {
                merged.clearOrderClause().addAllOrderClause(over.getOrderClauseList());
            }
            if ((over.getFrameOptions() & FRAME_NONDEFAULT) != 0) {
                merged.setFrameOptions(over.getFrameOptions()).setStartOffset(over.getStartOffset())
                        .setEndOffset(over.getEndOffset());
            }
            return merged.build();
        }
        return over;
    }

    private PgQuery.WindowDef lookupWindow(String name) {
        PgQuery.WindowDef def = namedWindows.get(name);
        if (def == null) {
            throw PgParsingException.of("42704", "window \"" + name + "\" does not exist");
        }
        return def;
    }

    private AnalyticWindow frame(PgQuery.WindowDef def) {
        int fo = def.getFrameOptions();
        if ((fo & FRAME_NONDEFAULT) == 0) {
            return null;
        }
        if ((fo & FRAME_EXCLUSION) != 0) {
            throw PgParsingException.unsupported("window frame EXCLUDE");
        }
        AnalyticWindow.Type type;
        if ((fo & FRAME_RANGE) != 0) {
            type = AnalyticWindow.Type.RANGE;
        } else if ((fo & FRAME_ROWS) != 0) {
            type = AnalyticWindow.Type.ROWS;
        } else {
            throw PgParsingException.unsupported("GROUPS window frames");
        }
        AnalyticWindowBoundary start;
        if ((fo & FRAME_START_UNBOUNDED_PRECEDING) != 0) {
            start = new AnalyticWindowBoundary(UNBOUNDED_PRECEDING, null);
        } else if ((fo & FRAME_START_UNBOUNDED_FOLLOWING) != 0) {
            start = new AnalyticWindowBoundary(UNBOUNDED_FOLLOWING, null);
        } else if ((fo & FRAME_START_CURRENT_ROW) != 0) {
            start = new AnalyticWindowBoundary(CURRENT_ROW, null);
        } else if ((fo & FRAME_START_OFFSET_PRECEDING) != 0) {
            start = new AnalyticWindowBoundary(PRECEDING, build(def.getStartOffset()));
        } else if ((fo & FRAME_START_OFFSET_FOLLOWING) != 0) {
            start = new AnalyticWindowBoundary(FOLLOWING, build(def.getStartOffset()));
        } else {
            throw PgParsingException.unsupported("this window frame start");
        }
        if ((fo & FRAME_BETWEEN) == 0) {
            return new AnalyticWindow(type, start);
        }
        AnalyticWindowBoundary end;
        if ((fo & FRAME_END_UNBOUNDED_FOLLOWING) != 0) {
            end = new AnalyticWindowBoundary(UNBOUNDED_FOLLOWING, null);
        } else if ((fo & FRAME_END_CURRENT_ROW) != 0) {
            end = new AnalyticWindowBoundary(CURRENT_ROW, null);
        } else if ((fo & FRAME_END_OFFSET_PRECEDING) != 0) {
            end = new AnalyticWindowBoundary(PRECEDING, build(def.getEndOffset()));
        } else if ((fo & FRAME_END_OFFSET_FOLLOWING) != 0) {
            end = new AnalyticWindowBoundary(FOLLOWING, build(def.getEndOffset()));
        } else {
            throw PgParsingException.unsupported("this window frame end");
        }
        return new AnalyticWindow(type, start, end);
    }

    // ------------------------------------------------------------------------------------------------ ORDER BY

    /**
     * One ORDER BY item. PG sorts NULLs as larger than any value: last for ASC, first for DESC. StarRocks sorts
     * them as smaller, so every item without an explicit NULLS clause gets one.
     */
    OrderByElement sortBy(PgQuery.SortBy s) {
        boolean asc;
        switch (s.getSortbyDir()) {
            case SORTBY_DESC:
                asc = false;
                break;
            case SORTBY_USING:
                throw PgParsingException.unsupported("ORDER BY ... USING");
            default:
                asc = true;
        }
        boolean nullsFirst;
        switch (s.getSortbyNulls()) {
            case SORTBY_NULLS_FIRST:
                nullsFirst = true;
                break;
            case SORTBY_NULLS_LAST:
                nullsFirst = false;
                break;
            default:
                nullsFirst = !asc;
        }
        return new OrderByElement(build(s.getNode()), asc, nullsFirst);
    }

    List<OrderByElement> sortClause(List<PgQuery.Node> nodes) {
        List<OrderByElement> result = new ArrayList<>(nodes.size());
        for (PgQuery.Node n : nodes) {
            result.add(sortBy(n.getSortBy()));
        }
        return result;
    }

    // ------------------------------------------------------------------------------------------------ helpers

    /** Applies StarRocks' syntax-sugar rewrites to a function call, as the StarRocks parser does. */
    static FunctionCallExpr sugar(FunctionCallExpr call) {
        return SyntaxSugars.parse(call);
    }

    static List<Expr> list(Expr... exprs) {
        return Lists.newArrayList(exprs);
    }

    static FunctionParams params(boolean distinct, List<Expr> args, List<OrderByElement> order) {
        return new FunctionParams(distinct, args, order);
    }
}
