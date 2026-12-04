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
import com.starrocks.catalog.TableName;
import com.starrocks.pg.api.PgCatalogHints;
import com.starrocks.pg.api.PgCatalogProvider;
import com.starrocks.pg.api.PgServices;
import com.starrocks.pg.sql.proto.PgQuery;
import com.starrocks.sql.analyzer.RelationId;
import com.starrocks.sql.ast.CTERelation;
import com.starrocks.sql.ast.ExceptRelation;
import com.starrocks.sql.ast.GroupByClause;
import com.starrocks.sql.ast.IntersectRelation;
import com.starrocks.sql.ast.JoinOperator;
import com.starrocks.sql.ast.JoinRelation;
import com.starrocks.sql.ast.NormalizedTableFunctionRelation;
import com.starrocks.sql.ast.QualifiedName;
import com.starrocks.sql.ast.QueryRelation;
import com.starrocks.sql.ast.QueryStatement;
import com.starrocks.sql.ast.Relation;
import com.starrocks.sql.ast.SelectList;
import com.starrocks.sql.ast.SelectListItem;
import com.starrocks.sql.ast.SelectRelation;
import com.starrocks.sql.ast.SetOperationRelation;
import com.starrocks.sql.ast.SetQualifier;
import com.starrocks.sql.ast.SubqueryRelation;
import com.starrocks.sql.ast.TableFunctionRelation;
import com.starrocks.sql.ast.TableRelation;
import com.starrocks.sql.ast.UnionRelation;
import com.starrocks.sql.ast.ValuesRelation;
import com.starrocks.sql.ast.expression.Expr;
import com.starrocks.sql.ast.expression.FunctionCallExpr;
import com.starrocks.sql.ast.expression.IntLiteral;
import com.starrocks.sql.ast.expression.LimitElement;
import com.starrocks.sql.ast.expression.LiteralExpr;
import com.starrocks.sql.ast.expression.StringLiteral;
import com.starrocks.sql.parser.NodePosition;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Builds queries: SELECT, set operations, VALUES, CTEs, the FROM clause and name resolution for relations.
 *
 * <p>Name resolution (decision D6): PG database is the StarRocks catalog, PG schema the StarRocks database.
 * {@code pg_catalog.x}, {@code information_schema.x} and unqualified {@code pg_*} names go to the catalog
 * provider first, with the equality conjuncts of the WHERE clause as hints; if there is no provider or it returns
 * nothing, they are ordinary table references.
 */
final class PgQueryBuilder {
    private static final String PG_CATALOG = "pg_catalog";
    private static final String INFORMATION_SCHEMA = "information_schema";

    private final PgBuildState st;

    /** Literal equalities of the WHERE clause being built: qualifier (or null), column, value. */
    private List<Equality> equalities = List.of();
    /** Number of table references in the FROM clause being built; hints without a qualifier need exactly one. */
    private int fromTableCount;

    private record Equality(String qualifier, String column, Object value) {
    }

    PgQueryBuilder(PgBuildState st) {
        this.st = st;
    }

    // ------------------------------------------------------------------------------------------------ queries

    QueryStatement query(PgQuery.SelectStmt select) {
        QueryRelation relation = relation(select);
        nullsAsText(relation);
        return new QueryStatement(relation);
    }

    /** PG 10 and later: an output column of unknown type (a bare NULL) is text. */
    private static void nullsAsText(QueryRelation relation) {
        if (relation instanceof SelectRelation sel) {
            for (SelectListItem item : sel.getSelectList().getItems()) {
                if (item.getExpr() instanceof com.starrocks.sql.ast.expression.NullLiteral) {
                    item.setExpr(new com.starrocks.sql.ast.expression.CastExpr(
                            new com.starrocks.sql.ast.expression.TypeDef(com.starrocks.type.StringType.STRING), item.getExpr()));
                }
            }
        }
    }

    /** A full query relation: WITH, body, ORDER BY, LIMIT. */
    QueryRelation relation(PgQuery.SelectStmt s) {
        if (s.getLockingClauseCount() > 0) {
            throw PgParsingException.unsupported("SELECT ... FOR UPDATE/SHARE");
        }
        if (s.hasIntoClause()) {
            throw PgParsingException.unsupported("SELECT INTO");
        }
        List<CTERelation> ctes = s.hasWithClause() ? ctes(s.getWithClause()) : List.of();
        Map<String, PgQuery.WindowDef> windows = new HashMap<>();
        for (PgQuery.Node w : s.getWindowClauseList()) {
            windows.put(w.getWindowDef().getName(), w.getWindowDef());
        }
        Map<String, PgQuery.WindowDef> saved = st.exprs.swapNamedWindows(windows);
        QueryRelation rel;
        try {
            rel = body(s);
            rel.setOrderBy(st.exprs.sortClause(s.getSortClauseList()));
            rel.setLimit(limit(s));
        } finally {
            st.exprs.swapNamedWindows(saved);
        }
        if (s.hasWithClause()) {
            rel.setHasRecursiveCTE(s.getWithClause().getRecursive());
            ctes.forEach(rel::addCTERelation);
        }
        return rel;
    }

    private QueryRelation body(PgQuery.SelectStmt s) {
        if (s.getValuesListsCount() > 0) {
            return values(s);
        }
        if (s.getOp() == PgQuery.SetOperation.SETOP_UNION || s.getOp() == PgQuery.SetOperation.SETOP_INTERSECT
                || s.getOp() == PgQuery.SetOperation.SETOP_EXCEPT) {
            return setOperation(s);
        }
        return select(s);
    }

    private QueryRelation values(PgQuery.SelectStmt s) {
        List<List<Expr>> rows = new ArrayList<>();
        for (PgQuery.Node row : s.getValuesListsList()) {
            rows.add(st.exprs.buildAll(row.getList().getItemsList()));
        }
        List<String> names = new ArrayList<>();
        for (int i = 0; i < rows.get(0).size(); i++) {
            names.add("column" + (i + 1));
        }
        return new ValuesRelation(rows, names);
    }

    private QueryRelation setOperation(PgQuery.SelectStmt s) {
        QueryRelation left = relation(s.getLarg());
        QueryRelation right = relation(s.getRarg());
        SetQualifier qualifier = s.getAll() ? SetQualifier.ALL : SetQualifier.DISTINCT;
        QueryRelation combined;
        switch (s.getOp()) {
            case SETOP_UNION:
                combined = combine(UnionRelation.class, left, right, qualifier, UnionRelation::new);
                break;
            case SETOP_INTERSECT:
                combined = combine(IntersectRelation.class, left, right, qualifier, IntersectRelation::new);
                break;
            default:
                combined = combine(ExceptRelation.class, left, right, qualifier, ExceptRelation::new);
                break;
        }
        textNulls(combined);
        return combined;
    }

    /**
     * A column that is a bare NULL in every branch has no type; StarRocks makes it boolean and PG makes it text. When another
     * branch gives the column a type, the NULL takes that type, so only the all-NULL column is cast.
     */
    private static void textNulls(QueryRelation combined) {
        if (!(combined instanceof SetOperationRelation set)) {
            return;
        }
        List<SelectRelation> selects = new ArrayList<>();
        for (QueryRelation r : set.getRelations()) {
            if (!(r instanceof SelectRelation sel)) {
                return;
            }
            selects.add(sel);
        }
        int width = selects.get(0).getSelectList().getItems().size();
        for (int i = 0; i < width; i++) {
            boolean allNull = true;
            for (SelectRelation sel : selects) {
                List<SelectListItem> items = sel.getSelectList().getItems();
                allNull &= items.size() == width
                        && items.get(i).getExpr() instanceof com.starrocks.sql.ast.expression.NullLiteral;
            }
            if (allNull) {
                for (SelectRelation sel : selects) {
                    SelectListItem item = sel.getSelectList().getItems().get(i);
                    item.setExpr(new com.starrocks.sql.ast.expression.CastExpr(
                            new com.starrocks.sql.ast.expression.TypeDef(com.starrocks.type.StringType.STRING), item.getExpr()));
                }
            }
        }
    }

    private interface SetFactory<T extends SetOperationRelation> {
        T create(List<QueryRelation> relations, SetQualifier qualifier);
    }

    /** a UNION b UNION c is one n-ary relation, as the StarRocks parser builds it. */
    private static <T extends SetOperationRelation> QueryRelation combine(Class<T> type, QueryRelation left,
                                                                          QueryRelation right, SetQualifier q,
                                                                          SetFactory<T> factory) {
        if (type.isInstance(left) && ((SetOperationRelation) left).getQualifier() == q
                && left.getOrderBy().isEmpty() && left.getLimit() == null && left.getCteRelations().isEmpty()) {
            ((SetOperationRelation) left).addRelation(right);
            return left;
        }
        return factory.create(Lists.newArrayList(left, right), q);
    }

    private QueryRelation select(PgQuery.SelectStmt s) {
        boolean distinct = false;
        for (PgQuery.Node d : s.getDistinctClauseList()) {
            if (d.getNodeCase() != PgQuery.Node.NodeCase.NODE_NOT_SET) {
                throw PgParsingException.unsupported("DISTINCT ON");
            }
            distinct = true;
        }
        QueryRelation setReturning = bareTableFunction(s);
        if (setReturning != null) {
            return setReturning;
        }
        List<Equality> savedEqualities = equalities;
        int savedCount = fromTableCount;
        equalities = s.hasWhereClause() ? collectEqualities(s.getWhereClause()) : List.of();
        fromTableCount = countTables(s.getFromClauseList());
        Relation from;
        try {
            from = from(s.getFromClauseList());
        } finally {
            equalities = savedEqualities;
            fromTableCount = savedCount;
        }
        List<SelectListItem> items = new ArrayList<>();
        for (PgQuery.Node t : s.getTargetListList()) {
            items.add(selectItem(t.getResTarget()));
        }
        Expr where = s.hasWhereClause() ? st.exprs.build(s.getWhereClause()) : null;
        GroupByClause groupBy = groupBy(s);
        Expr having = s.hasHavingClause() ? st.exprs.build(s.getHavingClause()) : null;
        Expr[] positioned = positionLookup(from, where, items);
        if (positioned != null) {
            from = ((JoinRelation) from).getLeft();
            where = positioned[0];
        }
        return new PgSubqueryRewriter(st).rewrite(new SelectRelation(new SelectList(items, distinct), from, where, groupBy,
                having));
    }

    // ------------------------------------------------------------------------------------------------ select list

    /** {@code SELECT pg_partition_ancestors('1')}: one set-returning catalog function and no FROM is a FROM item. */
    private QueryRelation bareTableFunction(PgQuery.SelectStmt s) {
        if (s.getFromClauseCount() != 0 || s.getTargetListCount() != 1 || s.hasWhereClause()
                || s.getTargetList(0).getResTarget().getVal().getNodeCase() != PgQuery.Node.NodeCase.FUNC_CALL
                || PgServices.catalog().isEmpty()) {
            return null;
        }
        PgQuery.FuncCall call = s.getTargetList(0).getResTarget().getVal().getFuncCall();
        String name = PgFunctions.lastName(call);
        Optional<Relation> provided = PgServices.catalog().get().resolveTableFunction(name,
                st.exprs.buildAll(call.getArgsList()), st.session);
        if (provided.isEmpty()) {
            return null;
        }
        Relation relation = provided.get();
        if (relation instanceof QueryRelation qr) {
            relation = new SubqueryRelation(new QueryStatement(qr));
        }
        relation.setAlias(new TableName(null, name));
        return new SelectRelation(new SelectList(new ArrayList<>(List.of(new SelectListItem((TableName) null))), false),
                relation, null, null, null);
    }

    private SelectListItem selectItem(PgQuery.ResTarget t) {
        PgQuery.Node val = t.getVal();
        if (val.getNodeCase() == PgQuery.Node.NodeCase.COLUMN_REF) {
            List<PgQuery.Node> fields = val.getColumnRef().getFieldsList();
            if (fields.get(fields.size() - 1).getNodeCase() == PgQuery.Node.NodeCase.A_STAR) {
                if (fields.size() == 1) {
                    if (!st.records.isEmpty()) {
                        throw PgParsingException.unsupported("SELECT * next to a lateral JSON record");
                    }
                    return new SelectListItem((TableName) null);
                }
                List<String> parts = PgExprBuilder.names(fields.subList(0, fields.size() - 1));
                if (parts.size() == 1 && st.records.containsKey(parts.get(0).toLowerCase(Locale.ROOT))) {
                    throw PgParsingException.unsupported("SELECT " + parts.get(0) + ".* on a lateral JSON record");
                }
                return new SelectListItem(tableName(parts));
            }
        }
        Expr expr = st.exprs.build(val);
        String alias = t.getName();
        if (!alias.isEmpty() && val.getNodeCase() == PgQuery.Node.NodeCase.COLUMN_REF) {
            List<String> parts = PgExprBuilder.names(val.getColumnRef().getFieldsList());
            String column = parts.get(parts.size() - 1).toLowerCase(java.util.Locale.ROOT);
            if (PgExprBuilder.ZERO_BASED.contains(column) || st.zeroBased.contains(column)) {
                st.zeroBased.add(alias.toLowerCase(java.util.Locale.ROOT));
            }
        }
        if (alias.isEmpty() && (val.getNodeCase() != PgQuery.Node.NodeCase.COLUMN_REF
                || !(expr instanceof com.starrocks.sql.ast.expression.SlotRef slot)
                || !slot.getColumnName().equalsIgnoreCase(defaultColumnName(val)))) {
            alias = defaultColumnName(val);
        }
        if (alias.isEmpty() && val.getNodeCase() == PgQuery.Node.NodeCase.COLUMN_REF
                && val.getColumnRef().getFieldsCount() == 1 && st.scalarAliases.containsKey(
                PgExprBuilder.names(val.getColumnRef().getFieldsList()).get(0).toLowerCase(Locale.ROOT))) {
            alias = PgExprBuilder.names(val.getColumnRef().getFieldsList()).get(0);
        }
        return new SelectListItem(expr, alias.isEmpty() ? null : alias);
    }

    /**
     * {@code FROM generate_series(0, array_upper(arr, 1)) s, rel WHERE rel.col = arr[s]}, the psql 18 publication query, has
     * an outer reference in the arguments of its table function, which StarRocks does not take inside a subquery. When
     * {@code s} is used only to pick {@code arr[s]}, the position is dropped and the test becomes
     * {@code array_contains(arr, rel.col)}; the rows are the same, and aggregates over them lose the array order.
     *
     * <p>Only for catalog relations (pg_catalog and information_schema, whose array columns such as {@code indkey} and
     * {@code prattrs} hold distinct elements, so a value matches at one position at most), only when the arguments of the
     * function read an outer column (otherwise StarRocks runs the original), and only when the range covers the whole array:
     * {@code generate_series(0 | 1 | array_lower(arr, 1), array_upper(arr, 1))} on the same array.
     *
     * @return the new WHERE clause in a one-element array, or null when the pattern does not match
     */
    private Expr[] positionLookup(Relation from, Expr where, List<SelectListItem> items) {
        if (!(from instanceof JoinRelation join) || !(join.getRight() instanceof TableFunctionRelation function)
                || join.getLeft() instanceof TableFunctionRelation || where == null
                || !"generate_series".equalsIgnoreCase(function.getFunctionName().getFunction())
                || function.getColumnOutputNames() == null || function.getColumnOutputNames().size() != 1) {
            return null;
        }
        if (!allCatalog(join.getLeft()) || !readsOuterColumn(function, join.getLeft())) {
            return null;
        }
        String position = function.getColumnOutputNames().get(0);
        List<Expr> conjuncts = new ArrayList<>();
        splitAnd(where, conjuncts);
        int found = -1;
        for (int i = 0; i < conjuncts.size(); i++) {
            Expr c = conjuncts.get(i);
            if (c instanceof com.starrocks.sql.ast.expression.BinaryPredicate b
                    && b.getOp() == com.starrocks.sql.ast.expression.BinaryType.EQ
                    && b.getChild(1) instanceof com.starrocks.sql.ast.expression.CollectionElementExpr
                    && usesColumn(b.getChild(1).getChild(1), position) && !usesColumn(b.getChild(1).getChild(0), position)) {
                found = i;
            } else if (usesColumn(c, position)) {
                return null;
            }
        }
        if (found < 0) {
            return null;
        }
        for (SelectListItem item : items) {
            if (item.getExpr() != null && usesColumn(item.getExpr(), position)) {
                return null;
            }
        }
        com.starrocks.sql.ast.expression.BinaryPredicate lookup =
                (com.starrocks.sql.ast.expression.BinaryPredicate) conjuncts.get(found);
        Expr array = lookup.getChild(1).getChild(0);
        if (!coversArray(function.getFunctionParams().exprs(), array)) {
            return null;
        }
        if (array instanceof com.starrocks.sql.ast.expression.SlotRef bare && bare.getTblNameWithoutAnalyzed() == null) {
            // the function's argument names the same column with its table; the subquery has no such column
            Expr qualified = qualifiedColumn(function.getFunctionParams().exprs(), bare.getColumnName());
            if (qualified != null) {
                array = qualified;
            }
        }
        conjuncts.set(found, new FunctionCallExpr("array_contains", new ArrayList<>(List.of(array, lookup.getChild(0)))));
        Expr result = conjuncts.get(0);
        for (int i = 1; i < conjuncts.size(); i++) {
            result = new com.starrocks.sql.ast.expression.CompoundPredicate(
                    com.starrocks.sql.ast.expression.CompoundPredicate.Operator.AND, result, conjuncts.get(i));
        }
        return new Expr[] {result};
    }

    private boolean allCatalog(Relation r) {
        if (r instanceof JoinRelation j) {
            return allCatalog(j.getLeft()) && allCatalog(j.getRight());
        }
        return st.catalogRelations.contains(r);
    }

    /** True when an argument names a column of a table that is not in {@code inner}: an outer reference. */
    private static boolean readsOuterColumn(TableFunctionRelation function, Relation inner) {
        java.util.Set<String> names = new java.util.HashSet<>();
        PgSubqueryRewriter.names(inner, names);
        for (Expr e : function.getFunctionParams().exprs()) {
            if (outerReference(e, names)) {
                return true;
            }
        }
        return false;
    }

    private static boolean outerReference(Expr e, java.util.Set<String> inner) {
        if (e instanceof com.starrocks.sql.ast.expression.SlotRef slot && slot.getTblNameWithoutAnalyzed() != null
                && !inner.contains(slot.getTblNameWithoutAnalyzed().getTbl().toLowerCase(Locale.ROOT))) {
            return true;
        }
        for (Expr child : e.getChildren()) {
            if (outerReference(child, inner)) {
                return true;
            }
        }
        return false;
    }

    /** {@code generate_series(0 | 1 | array_lower(a, 1), array_upper(a, 1))}: every position of the array is visited. */
    private static boolean coversArray(List<Expr> args, Expr array) {
        if (args.size() != 2) {
            return false;
        }
        Expr low = args.get(0);
        boolean lowOk = low instanceof IntLiteral i && (i.getValue() == 0 || i.getValue() == 1)
                || low instanceof FunctionCallExpr f && f.getFunctionName().equalsIgnoreCase("array_lower")
                && sameArray(f.getChild(0), array);
        return lowOk && args.get(1) instanceof FunctionCallExpr high && high.getFunctionName().equalsIgnoreCase("array_upper")
                && sameArray(high.getChild(0), array);
    }

    /** The same column, ignoring casts and the table qualifier (the subscript names the column bare). */
    private static boolean sameArray(Expr a, Expr b) {
        return columnOf(a) != null && columnOf(a).equalsIgnoreCase(columnOf(b));
    }

    private static String columnOf(Expr e) {
        while (e instanceof com.starrocks.sql.ast.expression.CastExpr) {
            e = e.getChild(0);
        }
        return e instanceof com.starrocks.sql.ast.expression.SlotRef slot ? slot.getColumnName() : null;
    }

    private static Expr qualifiedColumn(List<Expr> exprs, String column) {
        for (Expr e : exprs) {
            if (e instanceof com.starrocks.sql.ast.expression.SlotRef slot && slot.getTblNameWithoutAnalyzed() != null
                    && slot.getColumnName().equalsIgnoreCase(column)) {
                return slot.clone();
            }
            Expr inner = qualifiedColumn(e.getChildren(), column);
            if (inner != null) {
                return inner;
            }
        }
        return null;
    }

    private static void splitAnd(Expr e, List<Expr> out) {
        if (e instanceof com.starrocks.sql.ast.expression.CompoundPredicate c
                && c.getOp() == com.starrocks.sql.ast.expression.CompoundPredicate.Operator.AND) {
            splitAnd(c.getChild(0), out);
            splitAnd(c.getChild(1), out);
        } else {
            out.add(e);
        }
    }

    private static boolean usesColumn(Expr e, String column) {
        if (e instanceof com.starrocks.sql.ast.expression.SlotRef slot && slot.getTblNameWithoutAnalyzed() == null
                && slot.getColumnName().equalsIgnoreCase(column)) {
            return true;
        }
        for (Expr child : e.getChildren()) {
            if (usesColumn(child, column)) {
                return true;
            }
        }
        return false;
    }

    private static TableName tableName(List<String> parts) {
        switch (parts.size()) {
            case 1:
                return new TableName(null, parts.get(0));
            case 2:
                return new TableName(parts.get(0), parts.get(1));
            default:
                return new TableName(parts.get(0), parts.get(1), parts.get(2));
        }
    }

    /** The name PG gives an output column that has no alias (FigureColname). */
    static String defaultColumnName(PgQuery.Node n) {
        switch (n.getNodeCase()) {
            case COLUMN_REF: {
                List<String> parts = PgExprBuilder.names(n.getColumnRef().getFieldsList());
                return parts.get(parts.size() - 1);
            }
            case FUNC_CALL:
                return PgFunctions.lastName(n.getFuncCall());
            case TYPE_CAST:
                // FigureColnameInternal: the operand's name counts only when it is a real name, not a type name
                return namedStrongly(n.getTypeCast().getArg()) ? defaultColumnName(n.getTypeCast().getArg())
                        : PgTypeMapper.name(n.getTypeCast().getTypeName());
            case A_INDIRECTION: {
                List<PgQuery.Node> steps = n.getAIndirection().getIndirectionList();
                PgQuery.Node last = steps.get(steps.size() - 1);
                return last.getNodeCase() == PgQuery.Node.NodeCase.STRING ? last.getString().getSval()
                        : defaultColumnName(n.getAIndirection().getArg());
            }
            case CASE_EXPR: {
                // FigureColnameInternal: a CASE takes the name of its ELSE result when that has one
                PgQuery.CaseExpr c = n.getCaseExpr();
                return c.hasDefresult() && namedStrongly(c.getDefresult()) ? defaultColumnName(c.getDefresult()) : "case";
            }
            case COALESCE_EXPR:
                return "coalesce";
            case JSON_OBJECT_CONSTRUCTOR:
                return "json_object";
            case JSON_ARRAY_CONSTRUCTOR:
                return "json_array";
            case JSON_OBJECT_AGG:
                return "json_objectagg";
            case JSON_ARRAY_AGG:
                return "json_arrayagg";
            case JSON_PARSE_EXPR:
                return "json";
            case JSON_SCALAR_EXPR:
                return "json_scalar";
            case JSON_FUNC_EXPR:
                return n.getJsonFuncExpr().getOp() == PgQuery.JsonExprOp.JSON_EXISTS_OP ? "json_exists"
                        : n.getJsonFuncExpr().getOp() == PgQuery.JsonExprOp.JSON_VALUE_OP ? "json_value" : "json_query";
            case MIN_MAX_EXPR:
                return n.getMinMaxExpr().getOp() == PgQuery.MinMaxOp.IS_GREATEST ? "greatest" : "least";
            case A_ARRAY_EXPR:
                return "array";
            case ROW_EXPR:
                return "row";
            case GROUPING_FUNC:
                return "grouping";
            case COLLATE_CLAUSE:
                return defaultColumnName(n.getCollateClause().getArg());
            case A_EXPR:
                if (n.getAExpr().getKind() == PgQuery.A_Expr_Kind.AEXPR_NULLIF) {
                    return "nullif";
                }
                return "?column?";
            case SUB_LINK:
                switch (n.getSubLink().getSubLinkType()) {
                    case EXISTS_SUBLINK:
                        return "exists";
                    case ARRAY_SUBLINK:
                        return "array";
                    case EXPR_SUBLINK: {
                        PgQuery.SelectStmt sub = n.getSubLink().getSubselect().getSelectStmt();
                        if (sub.getTargetListCount() == 1) {
                            PgQuery.ResTarget rt = sub.getTargetList(0).getResTarget();
                            return rt.getName().isEmpty() ? defaultColumnName(rt.getVal()) : rt.getName();
                        }
                        return "?column?";
                    }
                    default:
                        return "?column?";
                }
            case SQLVALUE_FUNCTION:
                return sqlValueName(n.getSqlvalueFunction().getOp());
            default:
                return "?column?";
        }
    }

    /** True when FigureColname finds a real name (strength 2) for the node, not nothing and not just a type name or "case". */
    private static boolean namedStrongly(PgQuery.Node n) {
        switch (n.getNodeCase()) {
            case TYPE_CAST:
                return namedStrongly(n.getTypeCast().getArg());
            case CASE_EXPR:
                return n.getCaseExpr().hasDefresult() && namedStrongly(n.getCaseExpr().getDefresult());
            case COLLATE_CLAUSE:
                return namedStrongly(n.getCollateClause().getArg());
            default:
                return !defaultColumnName(n).equals("?column?");
        }
    }

    private static String sqlValueName(PgQuery.SQLValueFunctionOp op) {
        switch (op) {
            case SVFOP_CURRENT_DATE:
                return "current_date";
            case SVFOP_CURRENT_TIME:
            case SVFOP_CURRENT_TIME_N:
                return "current_time";
            case SVFOP_CURRENT_TIMESTAMP:
            case SVFOP_CURRENT_TIMESTAMP_N:
                return "current_timestamp";
            case SVFOP_LOCALTIME:
            case SVFOP_LOCALTIME_N:
                return "localtime";
            case SVFOP_LOCALTIMESTAMP:
            case SVFOP_LOCALTIMESTAMP_N:
                return "localtimestamp";
            case SVFOP_CURRENT_ROLE:
                return "current_role";
            case SVFOP_CURRENT_USER:
                return "current_user";
            case SVFOP_USER:
                return "user";
            case SVFOP_SESSION_USER:
                return "session_user";
            case SVFOP_CURRENT_CATALOG:
                return "current_catalog";
            default:
                return "current_schema";
        }
    }

    // ------------------------------------------------------------------------------------------------ GROUP BY

    private GroupByClause groupBy(PgQuery.SelectStmt s) {
        if (s.getGroupClauseCount() == 0) {
            return null;
        }
        if (s.getGroupDistinct()) {
            throw PgParsingException.unsupported("GROUP BY DISTINCT");
        }
        boolean anySets = s.getGroupClauseList().stream()
                .anyMatch(n -> n.getNodeCase() == PgQuery.Node.NodeCase.GROUPING_SET);
        if (!anySets) {
            ArrayList<Expr> exprs = new ArrayList<>(st.exprs.buildAll(s.getGroupClauseList()));
            return new GroupByClause(exprs, GroupByClause.GroupingType.GROUP_BY);
        }
        if (s.getGroupClauseCount() > 1) {
            throw PgParsingException.unsupported("combining GROUP BY ROLLUP/CUBE/GROUPING SETS with other items");
        }
        PgQuery.GroupingSet gs = s.getGroupClause(0).getGroupingSet();
        switch (gs.getKind()) {
            case GROUPING_SET_ROLLUP:
                return new GroupByClause(new ArrayList<>(groupingItems(gs)), GroupByClause.GroupingType.ROLLUP);
            case GROUPING_SET_CUBE:
                return new GroupByClause(new ArrayList<>(groupingItems(gs)), GroupByClause.GroupingType.CUBE);
            case GROUPING_SET_SETS: {
                List<ArrayList<Expr>> sets = new ArrayList<>();
                for (PgQuery.Node n : gs.getContentList()) {
                    if (n.getNodeCase() != PgQuery.Node.NodeCase.GROUPING_SET) {
                        sets.add(new ArrayList<>(List.of(st.exprs.build(n))));
                    } else {
                        sets.add(new ArrayList<>(groupingItems(n.getGroupingSet())));
                    }
                }
                return new GroupByClause(sets, GroupByClause.GroupingType.GROUPING_SETS);
            }
            default:
                throw PgParsingException.unsupported("this GROUP BY form");
        }
    }

    private List<Expr> groupingItems(PgQuery.GroupingSet gs) {
        List<Expr> items = new ArrayList<>();
        for (PgQuery.Node n : gs.getContentList()) {
            if (n.getNodeCase() == PgQuery.Node.NodeCase.LIST) {
                throw PgParsingException.unsupported("composite elements in ROLLUP/CUBE");
            }
            items.add(st.exprs.build(n));
        }
        return items;
    }

    // ------------------------------------------------------------------------------------------------ LIMIT

    /**
     * LIMIT and OFFSET. {@code LIMIT ALL} and {@code LIMIT NULL} are no limit; an OFFSET without a LIMIT gets the
     * maximum limit, because StarRocks does not accept it alone.
     */
    LimitElement limit(PgQuery.SelectStmt s) {
        if (s.getLimitOption() == PgQuery.LimitOption.LIMIT_OPTION_WITH_TIES) {
            throw PgParsingException.unsupported("FETCH FIRST ... WITH TIES");
        }
        Expr limit = s.hasLimitCount() ? st.exprs.build(s.getLimitCount()) : null;
        Expr offset = s.hasLimitOffset() ? st.exprs.build(s.getLimitOffset()) : null;
        if (limit instanceof com.starrocks.sql.ast.expression.NullLiteral) {
            limit = null;
        }
        if (offset instanceof com.starrocks.sql.ast.expression.NullLiteral) {
            offset = null;
        }
        limit = foldCast(limit);
        offset = foldCast(offset);
        if (limit == null && offset == null) {
            return null;
        }
        if ((limit == null || limit instanceof LiteralExpr) && (offset == null || offset instanceof LiteralExpr)) {
            long lim = limit == null ? Long.MAX_VALUE / 2 : ((LiteralExpr) limit).getLongValue();
            long off = offset == null ? 0 : ((LiteralExpr) offset).getLongValue();
            return new LimitElement(off, lim);
        }
        return new LimitElement(offset == null ? new IntLiteral(0) : offset,
                limit == null ? new IntLiteral(Long.MAX_VALUE / 2) : limit, NodePosition.ZERO);
    }

    /**
     * {@code LIMIT '5'::int4}, which is how a bound parameter arrives, is {@code LIMIT 5}. A {@code $n} left in the text
     * (Describe) is a placeholder row count: only the statement's shape matters there.
     */
    private static Expr foldCast(Expr e) {
        if (e instanceof com.starrocks.sql.ast.expression.CastExpr c) {
            Expr inner = c.getChild(0);
            if (inner instanceof StringLiteral s) {
                try {
                    return new IntLiteral(Long.parseLong(s.getValue().trim()));
                } catch (NumberFormatException ex) {
                    return e;
                }
            }
            if (inner instanceof IntLiteral) {
                return inner;
            }
            if (inner instanceof com.starrocks.sql.ast.expression.Parameter) {
                return new IntLiteral(1);
            }
        }
        if (e instanceof com.starrocks.sql.ast.expression.Parameter) {
            return new IntLiteral(1);
        }
        return e;
    }

    // ------------------------------------------------------------------------------------------------ CTEs

    List<CTERelation> ctes(PgQuery.WithClause with) {
        List<CTERelation> result = new ArrayList<>();
        for (PgQuery.Node n : with.getCtesList()) {
            PgQuery.CommonTableExpr cte = n.getCommonTableExpr();
            if (cte.getCtequery().getNodeCase() != PgQuery.Node.NodeCase.SELECT_STMT) {
                throw PgParsingException.unsupported("data-modifying statements in WITH");
            }
            if (cte.hasSearchClause() || cte.hasCycleClause()) {
                throw PgParsingException.unsupported("SEARCH/CYCLE in WITH");
            }
            QueryRelation rel = relation(cte.getCtequery().getSelectStmt());
            CTERelation.CTEMaterializationHint hint = CTERelation.CTEMaterializationHint.NONE;
            if (cte.getCtematerialized() == PgQuery.CTEMaterialize.CTEMaterializeAlways) {
                hint = CTERelation.CTEMaterializationHint.MATERIALIZED;
            } else if (cte.getCtematerialized() == PgQuery.CTEMaterialize.CTEMaterializeNever) {
                hint = CTERelation.CTEMaterializationHint.NOT_MATERIALIZED;
            }
            List<String> columns = cte.getAliascolnamesCount() == 0 ? null
                    : PgExprBuilder.names(cte.getAliascolnamesList());
            result.add(new CTERelation(RelationId.of(rel).hashCode(), cte.getCtename(), columns,
                    new QueryStatement(rel), false, true, rel.getPos(), hint));
        }
        return result;
    }

    // ------------------------------------------------------------------------------------------------ FROM

    /** The relations of a FROM list; an empty list is a one-row relation. Comma-separated items are cross joins. */
    Relation from(List<PgQuery.Node> items) {
        if (items.isEmpty()) {
            return ValuesRelation.newDualRelation();
        }
        List<Relation> relations = new ArrayList<>();
        for (PgQuery.Node item : items) {
            relations.add(relation(item));
        }
        if (relations.size() > 1 && relations.get(0) instanceof TableFunctionRelation) {
            // StarRocks refuses a table function on the left of a join; it cannot refer to the items after it, so it
            // moves behind the first item that is not a table function (a cross join, so the rows are the same)
            for (int i = 1; i < relations.size(); i++) {
                if (!(relations.get(i) instanceof TableFunctionRelation)) {
                    Relation function = relations.remove(0);
                    PgQuery.Node node = items.get(0);
                    relations.add(i, function);
                    items = new ArrayList<>(items);
                    items.remove(0);
                    items.add(i, node);
                    break;
                }
            }
        }
        Relation result = relations.get(0);
        for (int i = 1; i < relations.size(); i++) {
            result = new JoinRelation(null, result, relations.get(i), null, lateral(items.get(i), relations.get(i)));
        }
        return normalizeStandaloneFunction(result);
    }

    /** Relations that are derived tables of a JSON function whose argument has no outer reference: never lateral. */
    private final java.util.Set<Relation> standaloneJson = java.util.Collections.newSetFromMap(
            new java.util.IdentityHashMap<>());

    private boolean lateral(PgQuery.Node n, Relation relation) {
        return relation instanceof TableFunctionRelation || isLateral(n) && !standaloneJson.contains(relation);
    }

    private static boolean isLateral(PgQuery.Node n) {
        return (n.getNodeCase() == PgQuery.Node.NodeCase.RANGE_SUBSELECT && n.getRangeSubselect().getLateral())
                || (n.getNodeCase() == PgQuery.Node.NodeCase.RANGE_FUNCTION && n.getRangeFunction().getLateral());
    }

    /** One item of a FROM list, as a relation of its own (UPDATE ... FROM and DELETE ... USING keep them apart). */
    Relation fromItem(PgQuery.Node n) {
        return normalizeStandaloneFunction(relation(n));
    }

    private Relation relation(PgQuery.Node n) {
        switch (n.getNodeCase()) {
            case RANGE_VAR:
                return tableRelation(n.getRangeVar());
            case JOIN_EXPR:
                return join(n.getJoinExpr());
            case RANGE_SUBSELECT:
                return subselect(n.getRangeSubselect());
            case RANGE_FUNCTION:
                return rangeFunction(n.getRangeFunction());
            default:
                throw PgParsingException.unsupported("the FROM item " + PgStatementNames.of(n));
        }
    }

    private Relation join(PgQuery.JoinExpr j) {
        if (j.getIsNatural()) {
            throw PgParsingException.unsupported("NATURAL JOIN");
        }
        Relation left = normalizeStandaloneFunction(relation(j.getLarg()));
        Relation right = relation(j.getRarg());
        JoinOperator op;
        switch (j.getJointype()) {
            case JOIN_LEFT:
                op = JoinOperator.LEFT_OUTER_JOIN;
                break;
            case JOIN_RIGHT:
                op = JoinOperator.RIGHT_OUTER_JOIN;
                break;
            case JOIN_FULL:
                op = JoinOperator.FULL_OUTER_JOIN;
                break;
            default:
                op = j.hasQuals() || j.getUsingClauseCount() > 0 ? JoinOperator.INNER_JOIN : JoinOperator.CROSS_JOIN;
        }
        Expr on = j.hasQuals() ? st.exprs.build(j.getQuals()) : null;
        JoinRelation join = new JoinRelation(op, left, right, on, lateral(j.getRarg(), right));
        if (j.getUsingClauseCount() > 0) {
            join.setUsingColNames(PgExprBuilder.names(j.getUsingClauseList()));
        }
        if (j.hasAlias()) {
            join.setAlias(new TableName(null, j.getAlias().getAliasname()));
        }
        return join;
    }

    private Relation subselect(PgQuery.RangeSubselect r) {
        if (r.getSubquery().getNodeCase() != PgQuery.Node.NodeCase.SELECT_STMT) {
            throw PgParsingException.unsupported("this subquery");
        }
        QueryRelation rel = relation(r.getSubquery().getSelectStmt());
        nullsAsText(rel);
        SubqueryRelation sub = new SubqueryRelation(new QueryStatement(rel));
        if (r.hasAlias() && !r.getAlias().getAliasname().isEmpty()) {
            sub.setAlias(new TableName(null, r.getAlias().getAliasname()));
        } else {
            sub.setAlias(new TableName(null, null));
        }
        if (r.hasAlias() && r.getAlias().getColnamesCount() > 0) {
            List<String> columns = PgExprBuilder.names(r.getAlias().getColnamesList());
            sub.setColumnOutputNames(columns);
            if (rel instanceof ValuesRelation) {
                // otherwise the optimizer loses the names of a values relation
                rel.setColumnOutputNames(columns);
            }
        }
        return sub;
    }

    private Relation rangeFunction(PgQuery.RangeFunction r) {
        if (r.getIsRowsfrom() || r.getFunctionsCount() != 1) {
            throw PgParsingException.unsupported("ROWS FROM");
        }
        PgQuery.Node call = r.getFunctions(0).getList().getItems(0);
        if (call.getNodeCase() != PgQuery.Node.NodeCase.FUNC_CALL) {
            throw PgParsingException.unsupported("this function in FROM");
        }
        String functionName = PgFunctions.lastName(call.getFuncCall());
        List<String> aliasColumns = r.hasAlias() && r.getAlias().getColnamesCount() > 0
                ? PgExprBuilder.names(r.getAlias().getColnamesList()) : null;
        String aliasName = r.hasAlias() && !r.getAlias().getAliasname().isEmpty() ? r.getAlias().getAliasname()
                : functionName;
        if (PgJson.isRangeFunction(functionName)) {
            return jsonRangeFunction(r, call.getFuncCall(), functionName, aliasName, aliasColumns);
        }
        if (functionName.equals("_pg_expandarray") || r.getOrdinality() && functionName.equals("unnest")) {
            // an array with the position of each element: unnest(arr, array_generate(1, array_length(arr)))
            if (call.getFuncCall().getArgsCount() != 1) {
                throw PgParsingException.unsupported("WITH ORDINALITY on " + functionName + "()");
            }
            Expr array = st.exprs.build(call.getFuncCall().getArgs(0));
            TableFunctionRelation positioned = new TableFunctionRelation(new FunctionCallExpr("unnest", List.of(array,
                    new FunctionCallExpr("array_generate", List.of(new IntLiteral(1),
                            new FunctionCallExpr("array_length", List.of(array.clone())))))));
            positioned.setAlias(new TableName(null, aliasName));
            positioned.setColumnOutputNames(aliasColumns != null ? aliasColumns
                    : functionName.equals("_pg_expandarray") ? List.of("x", "n") : List.of("unnest", "ordinality"));
            return positioned;
        }
        List<Expr> arguments = st.exprs.buildAll(call.getFuncCall().getArgsList());
        Optional<PgCatalogProvider> provider = PgServices.catalog();
        if (provider.isPresent()) {
            // WITH ORDINALITY asks for the function's relation with the position column, named "<function>$ordinality"
            Optional<Relation> provided = provider.get().resolveTableFunction(
                    r.getOrdinality() ? functionName + "$ordinality" : functionName, arguments, st.session);
            if (provided.isPresent()) {
                Relation relation = provided.get();
                if (relation instanceof QueryRelation qr) {
                    relation = new SubqueryRelation(new QueryStatement(qr));
                }
                relation.setAlias(new TableName(null, aliasName));
                if (aliasColumns != null) {
                    relation.setColumnOutputNames(aliasColumns);
                }
                return relation;
            }
        }
        if (r.getOrdinality()) {
            throw PgParsingException.unsupported("WITH ORDINALITY on " + functionName + "()");
        }
        Expr fn = st.exprs.build(call);
        if (!(fn instanceof FunctionCallExpr)) {
            throw PgParsingException.unsupported("this function in FROM");
        }
        TableFunctionRelation rel = new TableFunctionRelation((FunctionCallExpr) fn);
        if (r.hasAlias()) {
            rel.setAlias(new TableName(null, r.getAlias().getAliasname()));
            if (r.getAlias().getColnamesCount() > 0) {
                rel.setColumnOutputNames(PgExprBuilder.names(r.getAlias().getColnamesList()));
            } else if (functionName.equals("unnest") || functionName.equals("generate_series")) {
                // a function returning a scalar: its alias names the column too, as in PG
                rel.setColumnOutputNames(List.of(r.getAlias().getAliasname()));
            }
        } else {
            rel.setAlias(new TableName(null, PgFunctions.lastName(call.getFuncCall())));
        }
        return rel;
    }

    /**
     * The JSON set-returning functions in FROM. A record function reads its fields from one struct cast; a relation
     * whose argument has no column reference is a derived table with the fields as columns, and one that has is a lateral
     * unnest whose columns are reads of the unnested value (recorded in {@code st.records}).
     */
    private Relation jsonRangeFunction(PgQuery.RangeFunction r, PgQuery.FuncCall call, String functionName, String aliasName,
                                       List<String> aliasColumns) {
        List<Expr> args = st.exprs.buildAll(call.getArgsList());
        args.set(0, PgJson.json(args.get(0)));
        boolean ordinality = r.getOrdinality();
        String slot = PgJson.RECORD_COLUMN;
        Expr unnest;
        Map<String, Expr> columns = new LinkedHashMap<>();
        Expr source = PgJson.structSlot(aliasName);
        if (functionName.endsWith("_to_record") || functionName.endsWith("_to_recordset")) {
            if (r.getColdeflistCount() == 0) {
                throw PgParsingException.unsupported(functionName + "() without a column definition list");
            }
            List<PgJson.Field> fields = PgJson.fields(r.getColdeflistList());
            Expr cast = new com.starrocks.sql.ast.expression.CastExpr(new com.starrocks.sql.ast.expression.TypeDef(
                    functionName.endsWith("_to_record") ? PgJson.struct(fields)
                            : new com.starrocks.type.ArrayType(PgJson.struct(fields))), args.get(0));
            unnest = new FunctionCallExpr("unnest", new ArrayList<>(List.of(functionName.endsWith("_to_record")
                    ? new com.starrocks.sql.ast.expression.ArrayExpr(null, new ArrayList<>(List.of(cast))) : cast)));
            for (PgJson.Field f : fields) {
                columns.put(f.name(), PgJson.fieldRead(source, f));
            }
        } else if (functionName.endsWith("_each") || functionName.endsWith("_each_text")) {
            Expr keys = new com.starrocks.sql.ast.expression.CastExpr(new com.starrocks.sql.ast.expression.TypeDef(
                    new com.starrocks.type.ArrayType(com.starrocks.type.StringType.STRING)),
                    new FunctionCallExpr("json_keys", new ArrayList<>(List.of(args.get(0)))));
            unnest = new FunctionCallExpr("unnest", new ArrayList<>(List.of(keys)));
            Expr path = new FunctionCallExpr("concat", new ArrayList<>(List.of(new StringLiteral("$.\""), source.clone(),
                    new StringLiteral("\""))));
            boolean text = functionName.endsWith("_text");
            columns.put("key", source.clone());
            columns.put("value", new FunctionCallExpr(text ? "get_json_string" : "json_query",
                    new ArrayList<>(List.of(args.get(0).clone(), path))));
        } else {
            boolean text = functionName.endsWith("_text");
            Expr array = functionName.contains("object_keys")
                    ? new com.starrocks.sql.ast.expression.CastExpr(new com.starrocks.sql.ast.expression.TypeDef(
                            new com.starrocks.type.ArrayType(com.starrocks.type.StringType.STRING)),
                            new FunctionCallExpr("json_keys", new ArrayList<>(List.of(args.get(0)))))
                    : PgJson.elementArray(args.get(0), text);
            if (ordinality) {
                unnest = new FunctionCallExpr("unnest", new ArrayList<>(List.of(array, new FunctionCallExpr(
                        "array_generate", new ArrayList<>(List.of(new IntLiteral(1), new FunctionCallExpr("array_length",
                                new ArrayList<>(List.of(array.clone())))))))));
                columns.put(functionName.contains("object_keys") ? functionName : "value", null);
                columns.put("ordinality", null);
            } else {
                unnest = new FunctionCallExpr("unnest", new ArrayList<>(List.of(array)));
                columns.put(functionName.contains("object_keys") ? functionName : "value", null);
            }
        }
        boolean direct = columns.containsValue(null);
        TableFunctionRelation rel = new TableFunctionRelation((FunctionCallExpr) unnest);
        rel.setAlias(new TableName(null, aliasName));
        List<String> names = new ArrayList<>(columns.keySet());
        if (aliasColumns != null && !direct) {
            for (int i = 0; i < aliasColumns.size() && i < names.size(); i++) {
                Expr read = columns.remove(names.get(i));
                columns.put(aliasColumns.get(i), read);
            }
        }
        if (direct) {
            // the unnested values are the columns themselves; a single column takes the alias as its name, as in PG
            List<String> out = aliasColumns != null ? aliasColumns : names;
            if (aliasColumns == null && functionName.contains("object_keys") && r.hasAlias()
                    && !r.getAlias().getAliasname().isEmpty()) {
                out = List.of(r.getAlias().getAliasname());   // a function without an OUT column takes the alias as its name
            }
            rel.setColumnOutputNames(out);
            if (out.size() == 1) {
                // PG lets the table alias stand for the single column: SELECT e FROM jsonb_array_elements(x) AS e
                st.scalarAliases.put(aliasName.toLowerCase(Locale.ROOT), out.get(0));
            }
            return rel;
        }
        rel.setColumnOutputNames(List.of(slot));
        if (PgJson.referencesColumns(args.get(0))) {
            st.records.put(aliasName.toLowerCase(Locale.ROOT), columns);
            return rel;
        }
        List<SelectListItem> items = new ArrayList<>();
        for (Map.Entry<String, Expr> e : columns.entrySet()) {
            items.add(new SelectListItem(e.getValue(), e.getKey()));
        }
        SelectRelation select = new SelectRelation(new SelectList(items, false), normalizeStandaloneFunction(rel), null,
                null, null);
        SubqueryRelation sub = new SubqueryRelation(new QueryStatement(select));
        sub.setAlias(new TableName(null, aliasName));
        standaloneJson.add(sub);
        return sub;
    }

    /** StarRocks takes a table function only on the right of a lateral join; a lone one gets a one-row input. */
    private static Relation normalizeStandaloneFunction(Relation relation) {
        if (relation instanceof TableFunctionRelation fn) {
            NormalizedTableFunctionRelation normalized = new NormalizedTableFunctionRelation(fn);
            normalized.setAlias(fn.getResolveTableName());
            return normalized;
        }
        return relation;
    }

    // ------------------------------------------------------------------------------------------------ names

    private Relation tableRelation(PgQuery.RangeVar rv) {
        String catalog = rv.getCatalogname();
        String schema = rv.getSchemaname();
        String name = rv.getRelname();
        String alias = rv.hasAlias() ? rv.getAlias().getAliasname() : null;
        List<String> aliasColumns = rv.hasAlias() && rv.getAlias().getColnamesCount() > 0
                ? PgExprBuilder.names(rv.getAlias().getColnamesList()) : null;

        boolean qualifiedCatalog = schema.equalsIgnoreCase(PG_CATALOG) || schema.equalsIgnoreCase(INFORMATION_SCHEMA);
        boolean unqualifiedCatalog = schema.isEmpty() && catalog.isEmpty() && name.startsWith("pg_");
        if (qualifiedCatalog || unqualifiedCatalog) {
            Optional<Relation> resolved = providerRelation(qualifiedCatalog ? schema.toLowerCase(Locale.ROOT) : PG_CATALOG,
                    name, alias == null ? name : alias);
            if (resolved.isPresent()) {
                Relation r = resolved.get();
                if (r instanceof QueryRelation qr) {
                    r = new SubqueryRelation(new QueryStatement(qr));
                }
                if (alias == null) {
                    st.catalogAliases.put((schema.isEmpty() ? PG_CATALOG : schema).toLowerCase(Locale.ROOT) + "."
                            + name.toLowerCase(Locale.ROOT), name);
                }
                r.setAlias(new TableName(null, alias == null ? name : alias));
                if (aliasColumns != null) {
                    r.setColumnOutputNames(aliasColumns);
                }
                st.catalogRelations.add(r);
                return r;
            }
        }
        TableName tableName;
        if (!catalog.isEmpty()) {
            tableName = new TableName(catalog, schema, name);
        } else if (!schema.isEmpty()) {
            tableName = new TableName(null, schema, name);
        } else {
            tableName = new TableName(null, null, name);
        }
        TableRelation table = new TableRelation(tableName);
        if (alias != null) {
            table.setAlias(new TableName(null, alias));
            if (aliasColumns != null) {
                table.setColumnOutputNames(aliasColumns);
            }
        }
        return table;
    }

    private Optional<Relation> providerRelation(String schema, String name, String relationAlias) {
        Optional<PgCatalogProvider> provider = PgServices.catalog();
        if (provider.isEmpty()) {
            return Optional.empty();
        }
        return provider.get().resolveRelation(QualifiedName.of(List.of(schema, name)), st.session,
                hintsFor(relationAlias, name));
    }

    // ------------------------------------------------------------------------------------------------ hints

    private PgCatalogHints hintsFor(String relationAlias, String relationName) {
        Map<String, Object> hints = new LinkedHashMap<>();
        for (Equality e : equalities) {
            boolean applies = e.qualifier() == null
                    ? fromTableCount == 1
                    : e.qualifier().equals(relationAlias) || e.qualifier().equals(relationName);
            if (applies) {
                hints.putIfAbsent(e.column(), e.value());
            }
        }
        return PgCatalogHints.of(hints);
    }

    private static int countTables(List<PgQuery.Node> items) {
        int count = 0;
        for (PgQuery.Node n : items) {
            switch (n.getNodeCase()) {
                case JOIN_EXPR:
                    count += countTables(List.of(n.getJoinExpr().getLarg(), n.getJoinExpr().getRarg()));
                    break;
                default:
                    count++;
            }
        }
        return count;
    }

    /** The {@code column = literal} conjuncts of a WHERE clause. */
    private static List<Equality> collectEqualities(PgQuery.Node where) {
        List<Equality> result = new ArrayList<>();
        collect(where, result);
        return result;
    }

    private static void collect(PgQuery.Node n, List<Equality> out) {
        if (n.getNodeCase() == PgQuery.Node.NodeCase.BOOL_EXPR && n.getBoolExpr().getBoolop() == PgQuery.BoolExprType.AND_EXPR) {
            n.getBoolExpr().getArgsList().forEach(a -> collect(a, out));
            return;
        }
        if (n.getNodeCase() != PgQuery.Node.NodeCase.A_EXPR) {
            return;
        }
        PgQuery.A_Expr e = n.getAExpr();
        if (e.getKind() != PgQuery.A_Expr_Kind.AEXPR_OP || !PgExprBuilder.operatorName(e).equals("=")) {
            return;
        }
        PgQuery.Node column = e.getLexpr();
        PgQuery.Node constant = e.getRexpr();
        if (column.getNodeCase() != PgQuery.Node.NodeCase.COLUMN_REF) {
            PgQuery.Node t = column;
            column = constant;
            constant = t;
        }
        if (column.getNodeCase() != PgQuery.Node.NodeCase.COLUMN_REF || constant.getNodeCase() != PgQuery.Node.NodeCase.A_CONST
                || constant.getAConst().getIsnull()) {
            return;
        }
        List<String> parts = PgExprBuilder.names(column.getColumnRef().getFieldsList());
        if (parts.get(parts.size() - 1).equals("*")) {
            return;
        }
        Object value = literalValue(constant.getAConst());
        if (value == null) {
            return;
        }
        out.add(new Equality(parts.size() > 1 ? parts.get(parts.size() - 2) : null,
                parts.get(parts.size() - 1).toLowerCase(Locale.ROOT), value));
    }

    private static Object literalValue(PgQuery.A_Const c) {
        switch (c.getValCase()) {
            case IVAL:
                return (long) c.getIval().getIval();
            case FVAL:
                String f = c.getFval().getFval();
                try {
                    return f.matches("-?\\d+") ? (Object) Long.parseLong(f) : (Object) Double.parseDouble(f);
                } catch (NumberFormatException e) {
                    return null;
                }
            case BOOLVAL:
                return c.getBoolval().getBoolval();
            case SVAL:
                return c.getSval().getSval();
            default:
                return null;
        }
    }
}
