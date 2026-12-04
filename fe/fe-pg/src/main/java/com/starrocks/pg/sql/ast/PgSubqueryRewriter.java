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

package com.starrocks.pg.sql.ast;

import com.starrocks.catalog.TableName;
import com.starrocks.sql.ast.JoinOperator;
import com.starrocks.sql.ast.JoinRelation;
import com.starrocks.sql.ast.QueryRelation;
import com.starrocks.sql.ast.QueryStatement;
import com.starrocks.sql.ast.Relation;
import com.starrocks.sql.ast.SelectList;
import com.starrocks.sql.ast.SelectListItem;
import com.starrocks.sql.ast.SelectRelation;
import com.starrocks.sql.ast.SubqueryRelation;
import com.starrocks.sql.ast.TableRelation;
import com.starrocks.sql.ast.expression.AnalyticExpr;
import com.starrocks.sql.ast.expression.BinaryPredicate;
import com.starrocks.sql.ast.expression.BinaryType;
import com.starrocks.sql.ast.expression.CompoundPredicate;
import com.starrocks.sql.ast.expression.Expr;
import com.starrocks.sql.ast.expression.FunctionCallExpr;
import com.starrocks.sql.ast.expression.SlotRef;
import com.starrocks.sql.ast.expression.Subquery;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Rewrites the correlated scalar subqueries of a select list that the StarRocks analyzer refuses.
 *
 * <p>StarRocks accepts a correlated scalar subquery only when its correlated predicates are equalities between an
 * inner and an outer expression. PG queries, psql's column listing among them, also correlate through an
 * outer-only conjunct ({@code AND a.atthasdef}) or a comparison of an inner and an outer column
 * ({@code a.attcollation <> t.typcollation}). Such a subquery
 * {@code (SELECT e FROM R WHERE inner AND correlated)} becomes a left join of the select's FROM with the derived table
 * {@code (SELECT e AS __v, <inner columns of the correlated conjuncts> FROM R WHERE inner)} on the correlated
 * conjuncts, and the subquery is replaced by {@code __v}. A scalar subquery returns at most one row, so the join
 * produces the same rows; a subquery that would return several rows would fail in PG and repeats the outer row here.
 */
final class PgSubqueryRewriter {
    private final PgBuildState st;

    PgSubqueryRewriter(PgBuildState st) {
        this.st = st;
    }

    SelectRelation rewrite(SelectRelation select) {
        setReturningFunctions(select);
        if (select.getRelation() == null) {
            return select;
        }
        expandArrays(select);
        for (SelectListItem item : select.getSelectList().getItems()) {
            if (item.getExpr() != null) {
                item.setExpr(replace(item.getExpr(), e -> {
                    if (e instanceof Subquery sq) {
                        firstRow(sq);
                        return joined(select, sq);
                    }
                    return null;
                }));
            }
        }
        return select;
    }

    /**
     * A correlated {@code (SELECT v FROM R WHERE p ORDER BY o LIMIT 1)}: StarRocks does not take a limit in a correlated
     * subquery, so the first row is an aggregate: {@code any_value(v)} without ORDER BY, and with one key that sorts NULLs
     * last (ASC, or DESC NULLS LAST) {@code IF(count(o) > 0, min_by(v, o), any_value(v))} ({@code max_by} for DESC): when
     * every key is NULL, PG returns some row's value. A key that sorts NULLs first (DESC, or ASC NULLS FIRST) is not
     * rewritten, because min_by and max_by skip NULL keys; the subquery then fails as it did. An uncorrelated subquery is
     * left alone: StarRocks runs it as it is.
     */
    private static void firstRow(Subquery sq) {
        if (!(sq.getQueryStatement().getQueryRelation() instanceof SelectRelation r) || r.getLimit() == null
                || r.getLimit().getLimit() != 1 || r.getLimit().getOffset() != 0 || r.getOrderBy().size() > 1
                || r.getRelation() == null || r.getSelectList().getItems().size() != 1 || r.getSelectList().isDistinct()
                || r.getGroupBy() != null && !r.getGroupBy().isEmpty() || r.hasGroupByClause() || r.getHaving() != null) {
            return;
        }
        SelectListItem item = r.getSelectList().getItems().get(0);
        if (item.isStar() || item.getExpr() == null || hasAggregate(item.getExpr())) {
            return;
        }
        Set<String> innerNames = new HashSet<>();
        names(r.getRelation(), innerNames);
        boolean correlated = kind(item.getExpr(), innerNames) != INNER
                || r.getPredicate() != null && kind(r.getPredicate(), innerNames) != INNER;
        if (!correlated) {
            return;
        }
        Expr first;
        if (r.getOrderBy().isEmpty()) {
            first = new FunctionCallExpr("any_value", List.of(item.getExpr()));
        } else {
            com.starrocks.sql.ast.OrderByElement o = r.getOrderBy().get(0);
            boolean nullsFirst = o.getNullsFirstParam() != null ? o.getNullsFirstParam() : !o.getIsAsc();
            Expr key = o.getExpr();
            if (nullsFirst || kind(key, innerNames) != INNER && !(key instanceof com.starrocks.sql.ast.expression.IntLiteral)) {
                return;
            }
            if (key instanceof com.starrocks.sql.ast.expression.IntLiteral i && i.getValue() == 1) {
                key = item.getExpr().clone();
            }
            Expr best = new FunctionCallExpr(o.getIsAsc() ? "min_by" : "max_by", List.of(item.getExpr(), key));
            Expr anyRow = new FunctionCallExpr("any_value", List.of(item.getExpr().clone()));
            Expr someKey = new BinaryPredicate(BinaryType.GT, new FunctionCallExpr("count", List.of(key.clone())),
                    new com.starrocks.sql.ast.expression.IntLiteral(0));
            first = new FunctionCallExpr("if", List.of(someKey, best, anyRow));
        }
        item.setExpr(first);
        r.setOrderBy(new ArrayList<>());
        r.setLimit(null);
    }

    private static boolean hasAggregate(Expr e) {
        boolean[] found = {false};
        replace(e, x -> {
            if (x instanceof AnalyticExpr
                    || x instanceof FunctionCallExpr f && PgFunctions.isAggregateName(f.getFunctionName())) {
                found[0] = true;
            }
            return null;
        });
        return found[0];
    }

    /**
     * {@code information_schema._pg_expandarray(arr)} in a select list returns one {@code (x, n)} row per element, which
     * is how pgJDBC reads the columns of a key. Each distinct array becomes a lateral
     * {@code unnest(arr, array_generate(1, array_length(arr)))}; {@code (f(arr)).n} is its column {@code n} and a bare
     * {@code f(arr)} is {@code named_struct('x', x, 'n', n)}.
     */
    private void expandArrays(SelectRelation select) {
        Map<String, String> aliases = new LinkedHashMap<>();
        for (SelectListItem item : select.getSelectList().getItems()) {
            if (item.getExpr() == null) {
                continue;
            }
            item.setExpr(replace(item.getExpr(), e -> {
                if (e instanceof com.starrocks.sql.ast.expression.SubfieldExpr sub && isExpandArray(sub.getChild(0))) {
                    return new SlotRef(com.starrocks.sql.ast.QualifiedName.of(
                            List.of(lateral(select, (FunctionCallExpr) sub.getChild(0), aliases),
                                    sub.getFieldNames().get(0))));
                }
                if (isExpandArray(e)) {
                    String alias = lateral(select, (FunctionCallExpr) e, aliases);
                    return new FunctionCallExpr("named_struct", List.of(
                            new com.starrocks.sql.ast.expression.StringLiteral("x"),
                            new SlotRef(com.starrocks.sql.ast.QualifiedName.of(List.of(alias, "x"))),
                            new com.starrocks.sql.ast.expression.StringLiteral("n"),
                            new SlotRef(com.starrocks.sql.ast.QualifiedName.of(List.of(alias, "n")))));
                }
                return null;
            }));
        }
    }

    private static final Set<String> SET_RETURNING = Set.of("generate_series", "unnest", "generate_subscripts");

    /**
     * A set-returning function in a select list ({@code SELECT generate_series(1, 5)}) becomes a lateral table function in
     * FROM, and its place in the select list the column of that function.
     */
    private void setReturningFunctions(SelectRelation select) {
        Map<String, String> aliases = new LinkedHashMap<>();
        for (SelectListItem item : select.getSelectList().getItems()) {
            if (item.getExpr() == null) {
                continue;
            }
            item.setExpr(replace(item.getExpr(), e -> {
                if (!(e instanceof FunctionCallExpr f) || !SET_RETURNING.contains(f.getFunctionName().toLowerCase(Locale.ROOT))) {
                    return null;
                }
                String name = f.getFunctionName().toLowerCase(Locale.ROOT);
                String alias = "__pg_f" + (++st.subqueryCount);
                FunctionCallExpr call = new FunctionCallExpr(name, new ArrayList<>(f.getChildren()));
                if (name.equals("generate_subscripts")) {
                    // the subscripts of the array: 1 .. array_length(arr), whatever the dimension argument
                    call = new FunctionCallExpr("generate_series", List.of(new com.starrocks.sql.ast.expression.IntLiteral(1),
                            new FunctionCallExpr("array_length", List.of(f.getChild(0)))));
                }
                com.starrocks.sql.ast.TableFunctionRelation relation = new com.starrocks.sql.ast.TableFunctionRelation(call);
                relation.setAlias(new TableName(null, alias));
                relation.setColumnOutputNames(List.of(name));
                Relation from = select.getRelation();
                select.setRelation(new JoinRelation(JoinOperator.CROSS_JOIN, from, relation, null, true));
                aliases.put(alias, name);
                return new SlotRef(com.starrocks.sql.ast.QualifiedName.of(List.of(alias, name)));
            }));
        }
    }

    private static boolean isExpandArray(Expr e) {
        return e instanceof FunctionCallExpr f && "_pg_expandarray".equalsIgnoreCase(f.getFunctionName());
    }

    private String lateral(SelectRelation select, FunctionCallExpr call, Map<String, String> aliases) {
        String key = call.getChild(0).toString();
        String existing = aliases.get(key);
        if (existing != null) {
            return existing;
        }
        String alias = "__pg_x" + (++st.subqueryCount);
        Expr array = call.getChild(0);
        Expr indexes = new FunctionCallExpr("array_generate", List.of(new com.starrocks.sql.ast.expression.IntLiteral(1),
                new FunctionCallExpr("array_length", List.of(array.clone()))));
        com.starrocks.sql.ast.TableFunctionRelation unnest = new com.starrocks.sql.ast.TableFunctionRelation(
                new FunctionCallExpr("unnest", List.of(array.clone(), indexes)));
        unnest.setAlias(new TableName(null, alias));
        unnest.setColumnOutputNames(List.of("x", "n"));
        select.setRelation(new JoinRelation(JoinOperator.CROSS_JOIN, select.getRelation(), unnest, null, true));
        aliases.put(key, alias);
        return alias;
    }

    private static Expr replace(Expr e, Function<Expr, Expr> f) {
        Expr replacement = f.apply(e);
        if (replacement != null) {
            return replacement;
        }
        for (int i = 0; i < e.getChildren().size(); i++) {
            Expr child = e.getChild(i);
            Expr changed = replace(child, f);
            if (changed != child) {
                e.setChild(i, changed);
            }
        }
        return e;
    }

    /** The replacement for the subquery, or null to leave it alone. */
    private Expr joined(SelectRelation outer, Subquery sq) {
        QueryRelation q = sq.getQueryStatement().getQueryRelation();
        if (!(q instanceof SelectRelation inner) || !simple(inner)) {
            return null;
        }
        Set<String> innerNames = new HashSet<>();
        names(inner.getRelation(), innerNames);
        List<Expr> innerOnly = new ArrayList<>();
        List<Expr> correlated = new ArrayList<>();
        boolean needsRewrite = false;
        for (Expr conjunct : conjuncts(inner.getPredicate())) {
            int kind = kind(conjunct, innerNames);
            if (kind == INNER) {
                innerOnly.add(conjunct);
            } else {
                correlated.add(conjunct);
                needsRewrite |= !isCorrelatedEquality(conjunct, innerNames);
            }
        }
        Expr value = inner.getSelectList().getItems().get(0).getExpr();
        boolean mixedValue = kind(value, innerNames) != INNER;
        if (!needsRewrite || mixedValue && hasSubquery(value)) {
            return null;
        }
        int number = ++st.subqueryCount;
        String alias = "__pg_sq" + number;

        // the inner columns that the correlated conjuncts use become columns of the derived table
        Map<String, Expr> exposed = new LinkedHashMap<>();
        List<Expr> on = new ArrayList<>();
        Function<Expr, Expr> expose = e -> {
            if (e instanceof SlotRef ref && isInner(ref, innerNames)) {
                String key = ref.getQualifiedName().toString().toLowerCase(Locale.ROOT);
                exposed.putIfAbsent(key, ref);
                int index = new ArrayList<>(exposed.keySet()).indexOf(key);
                return new SlotRef(com.starrocks.sql.ast.QualifiedName.of(List.of(alias, "__c" + index)));
            }
            return null;
        };
        for (Expr conjunct : correlated) {
            on.add(replace(conjunct, expose));
        }
        // a value that also reads outer columns is computed outside, from the exposed inner columns; the marker column
        // keeps "no matching row" a NULL, as it is for the scalar subquery
        Expr outerValue = mixedValue ? replace(value.clone(), expose) : null;
        List<SelectListItem> items = new ArrayList<>();
        items.add(new SelectListItem(mixedValue ? new com.starrocks.sql.ast.expression.IntLiteral(1) : value, "__v"));
        int index = 0;
        for (Expr ref : exposed.values()) {
            items.add(new SelectListItem(ref, "__c" + index++));
        }
        SelectRelation derived = new SelectRelation(new SelectList(items, false), inner.getRelation(), and(innerOnly), null,
                null);
        SubqueryRelation sub = new SubqueryRelation(new QueryStatement(derived));
        sub.setAlias(new TableName(null, alias));
        outer.setRelation(new JoinRelation(JoinOperator.LEFT_OUTER_JOIN, outer.getRelation(), sub, and(on), false));
        SlotRef result = new SlotRef(com.starrocks.sql.ast.QualifiedName.of(List.of(alias, "__v")));
        if (!mixedValue) {
            return result;
        }
        return new com.starrocks.sql.ast.expression.CaseExpr(null, List.of(new com.starrocks.sql.ast.expression.CaseWhenClause(
                new com.starrocks.sql.ast.expression.IsNullPredicate(result, true), outerValue)), null);
    }

    private static boolean hasSubquery(Expr e) {
        if (e instanceof Subquery) {
            return true;
        }
        for (Expr child : e.getChildren()) {
            if (hasSubquery(child)) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@code ARRAY(SELECT e FROM R WHERE p ORDER BY o)} as {@code (SELECT array_agg(e ORDER BY o) FROM R WHERE p)}; null
     * when the query is not a plain select. An empty result is NULL here and an empty array in PG.
     */
    static Expr arraySubquery(QueryStatement query) {
        if (query.getQueryRelation() instanceof SelectRelation u && simple(u, false) && tableFunction(u.getRelation()) != null) {
            return unnestArray(u);
        }
        if (!(query.getQueryRelation() instanceof SelectRelation r) || !simple(r, true)
                || tableFunction(r.getRelation()) != null) {
            return null;
        }
        SelectListItem item = r.getSelectList().getItems().get(0);
        Expr value = item.getExpr();
        List<com.starrocks.sql.ast.OrderByElement> order = new ArrayList<>();
        List<Expr> args = new ArrayList<>();
        args.add(value);
        for (com.starrocks.sql.ast.OrderByElement o : r.getOrderBy()) {
            Expr key = o.getExpr();
            if (key instanceof com.starrocks.sql.ast.expression.IntLiteral i && i.getValue() == 1) {
                key = value;
            } else if (key instanceof SlotRef ref && ref.getQualifiedName().getParts().size() == 1
                    && ref.getQualifiedName().getParts().get(0).equalsIgnoreCase(item.getAlias())) {
                key = value;
            }
            order.add(new com.starrocks.sql.ast.OrderByElement(key, o.getIsAsc(), o.getNullsFirstParam()));
            args.add(key);
        }
        r.setOrderBy(new ArrayList<>());
        FunctionCallExpr agg = new FunctionCallExpr("array_agg",
                new com.starrocks.sql.ast.expression.FunctionParams(false, args, order));
        r.getSelectList().setItems(new ArrayList<>(List.of(new SelectListItem(agg, item.getAlias()))));
        return new Subquery(new QueryStatement(r));
    }

    /**
     * {@code (SELECT string_agg(v, sep) FROM R WHERE k = ANY(outer_array) AND p)}, where the array is an outer column that
     * StarRocks cannot use in a subquery predicate. One subquery aggregates the pairs {@code (k, v)} of R into a single array
     * of structs, so each key stays with its value whatever the order of the rows; the pairs whose key is in the outer array
     * are kept, and their values are joined. A result of nothing, or of only empty strings, is NULL, as string_agg gives for
     * no rows. The order of the values is the order of R, not of the array.
     *
     * <p>Only for a FROM clause of catalog relations ({@code catalog} says so): these are the relations that fe-pg builds,
     * whose rows StarRocks cannot see an array column of the outer row in; a user table keeps its original query.
     *
     * @return the replacement, or null when the query has another shape
     */
    static Expr scalarMembership(QueryStatement first, java.util.function.Predicate<Relation> catalog) {
        int at = membershipIndex(first, true);
        if (at < 0) {
            return null;
        }
        SelectRelation select = (SelectRelation) first.getQueryRelation();
        if (!allMatch(select.getRelation(), catalog) || select.getSelectList().getItems().size() != 1
                || !(select.getSelectList().getItems().get(0).getExpr() instanceof FunctionCallExpr agg)
                || !agg.getFunctionName().equals("group_concat") || agg.getChildren().size() != 2
                || agg.getParams().isDistinct() || agg.getParams().getOrderByElements() != null
                && !agg.getParams().getOrderByElements().isEmpty() || select.getGroupByClause() != null) {
            return null;
        }
        Expr membership = conjuncts(select.getPredicate()).get(at);
        Expr outerArray = membership.getChild(0);
        Expr key = membership.getChild(1);
        Expr value = agg.getChild(0);
        Expr separator = agg.getChild(1);
        select.getSelectList().setItems(new ArrayList<>(List.of(new SelectListItem(new FunctionCallExpr("array_agg",
                new ArrayList<>(List.of(new FunctionCallExpr("named_struct", new ArrayList<>(List.of(
                        new com.starrocks.sql.ast.expression.StringLiteral("k"), key.clone(),
                        new com.starrocks.sql.ast.expression.StringLiteral("v"), value.clone())))))), "__p"))));
        withoutConjunct(select, at);
        Expr kept = new FunctionCallExpr("array_filter", new ArrayList<>(List.of(new Subquery(first),
                new com.starrocks.sql.ast.expression.LambdaFunctionExpr(List.of(new FunctionCallExpr("array_contains",
                        List.of(outerArray.clone(), new com.starrocks.sql.ast.expression.SubfieldExpr(
                                new SlotRef(com.starrocks.sql.ast.QualifiedName.of(List.of("__pg_p"))), List.of("k")))),
                        new com.starrocks.sql.ast.expression.LambdaArgument("__pg_p"))))));
        Expr values = new FunctionCallExpr("array_map", new ArrayList<>(List.of(
                new com.starrocks.sql.ast.expression.LambdaFunctionExpr(List.of(new com.starrocks.sql.ast.expression.SubfieldExpr(
                        new SlotRef(com.starrocks.sql.ast.QualifiedName.of(List.of("__pg_p"))), List.of("v")),
                        new com.starrocks.sql.ast.expression.LambdaArgument("__pg_p"))), kept)));
        return new FunctionCallExpr("nullif", new ArrayList<>(List.of(new FunctionCallExpr("array_join", new ArrayList<>(
                List.of(values, separator.clone()))), new com.starrocks.sql.ast.expression.StringLiteral(""))));
    }

    private static boolean allMatch(Relation r, java.util.function.Predicate<Relation> catalog) {
        if (r instanceof JoinRelation j) {
            return allMatch(j.getLeft(), catalog) && allMatch(j.getRight(), catalog);
        }
        return catalog.test(r);
    }

    /**
     * {@code ARRAY(SELECT v FROM R WHERE k = ANY(outer_array) AND p ORDER BY o)}, where the array is an outer column that
     * StarRocks cannot use in a subquery predicate: the values and the keys of R are aggregated once, and the values whose key
     * is in the outer array are kept with {@code array_filter}. The query is built twice, once for each aggregate; null when
     * the subquery has no such membership test.
     */
    static Expr membershipArray(QueryStatement first, java.util.function.Supplier<QueryStatement> again) {
        int at = membershipIndex(first);
        if (at < 0 || membershipIndex(again.get()) != at) {
            return null;
        }
        QueryStatement second = again.get();
        SelectRelation keysSelect = (SelectRelation) first.getQueryRelation();
        Expr membership = conjuncts(keysSelect.getPredicate()).get(at);
        Expr outerArray = membership.getChild(0);
        Expr key = membership.getChild(1);
        SelectListItem item = keysSelect.getSelectList().getItems().get(0);
        // ORDER BY 1 and ORDER BY <alias> mean the value; keep them so when the select item becomes the key
        List<com.starrocks.sql.ast.OrderByElement> order = new ArrayList<>();
        for (com.starrocks.sql.ast.OrderByElement o : keysSelect.getOrderBy()) {
            Expr k = o.getExpr();
            if (k instanceof com.starrocks.sql.ast.expression.IntLiteral i && i.getValue() == 1
                    || k instanceof SlotRef ref && ref.getQualifiedName().getParts().size() == 1
                    && ref.getQualifiedName().getParts().get(0).equalsIgnoreCase(item.getAlias())) {
                k = item.getExpr().clone();
            }
            order.add(new com.starrocks.sql.ast.OrderByElement(k, o.getIsAsc(), o.getNullsFirstParam()));
        }
        keysSelect.setOrderBy(order);
        item.setExpr(key.clone());
        withoutConjunct(keysSelect, at);
        withoutConjunct((SelectRelation) second.getQueryRelation(), at);
        Expr keys = arraySubquery(first);
        Expr values = arraySubquery(second);
        if (keys == null || values == null) {
            return null;
        }
        Expr lambda = new com.starrocks.sql.ast.expression.LambdaFunctionExpr(List.of(
                new FunctionCallExpr("array_contains", List.of(outerArray.clone(),
                        new SlotRef(com.starrocks.sql.ast.QualifiedName.of(List.of("__pg_k"))))),
                new com.starrocks.sql.ast.expression.LambdaArgument("__pg_k")));
        return new FunctionCallExpr("array_filter", List.of(values, new FunctionCallExpr("array_map", List.of(lambda, keys))));
    }

    /**
     * {@code ARRAY(SELECT f(x) FROM unnest(arr) x WHERE p(x))}, where the array may be an outer column, becomes
     * {@code array_map(x -> f(x), array_filter(arr, array_map(x -> p(x), arr)))}: a table function that reads the outer row
     * cannot be used in a StarRocks subquery. Null when the query has another shape.
     */
    private static Expr unnestArray(SelectRelation r) {
        com.starrocks.sql.ast.TableFunctionRelation rel = tableFunction(r.getRelation());
        if (!rel.getFunctionName().getFunction().equalsIgnoreCase("unnest") || rel.getFunctionParams().exprs().size() != 1
                || rel.getAlias() == null || !r.getOrderBy().isEmpty()) {
            return null;
        }
        String arg = rel.getColumnOutputNames() != null && rel.getColumnOutputNames().size() == 1
                ? rel.getColumnOutputNames().get(0) : rel.getAlias().getTbl();
        Expr array = rel.getFunctionParams().exprs().get(0);
        Expr body = r.getSelectList().getItems().get(0).getExpr();
        Expr source = array.clone();
        if (r.getPredicate() != null) {
            Expr keep = new FunctionCallExpr("array_map", List.of(lambda(arg, r.getPredicate()), array.clone()));
            source = new FunctionCallExpr("array_filter", List.of(source, keep));
        }
        return new FunctionCallExpr("array_map", List.of(lambda(arg, body), source));
    }

    /** A table function that is the whole FROM clause, which StarRocks wraps in a lateral join with a dual row. */
    private static com.starrocks.sql.ast.TableFunctionRelation tableFunction(Relation r) {
        if (r instanceof com.starrocks.sql.ast.TableFunctionRelation f) {
            return f;
        }
        if (r instanceof com.starrocks.sql.ast.NormalizedTableFunctionRelation n
                && n.getRight() instanceof com.starrocks.sql.ast.TableFunctionRelation f) {
            return f;
        }
        return null;
    }

    private static Expr lambda(String argument, Expr body) {
        return new com.starrocks.sql.ast.expression.LambdaFunctionExpr(List.of(body,
                new com.starrocks.sql.ast.expression.LambdaArgument(argument)));
    }

    private static void withoutConjunct(SelectRelation r, int at) {
        List<Expr> parts = conjuncts(r.getPredicate());
        parts.remove(at);
        r.setPredicate(and(parts));
    }

    /** The index of the one conjunct {@code array_contains(outer array, inner key)}, or -1. */
    private static int membershipIndex(QueryStatement q) {
        return membershipIndex(q, false);
    }

    private static int membershipIndex(QueryStatement q, boolean aggregate) {
        if (!(q.getQueryRelation() instanceof SelectRelation r) || !aggregate && !simple(r, true)
                || aggregate && (r.getSelectList().getItems().size() != 1 || r.getSelectList().isDistinct()
                || r.hasGroupByClause() || r.getHaving() != null || r.getLimit() != null || r.getRelation() == null)
                || tableFunction(r.getRelation()) != null) {
            return -1;
        }
        Set<String> innerNames = new HashSet<>();
        names(r.getRelation(), innerNames);
        List<Expr> parts = conjuncts(r.getPredicate());
        int found = -1;
        for (int i = 0; i < parts.size(); i++) {
            Expr c = parts.get(i);
            int kind = kind(c, innerNames);
            if (kind == INNER) {
                continue;
            }
            if (c instanceof FunctionCallExpr f && f.getFunctionName().equals("array_contains") && found < 0
                    && kind(f.getChild(0), innerNames) == OUTER && kind(f.getChild(1), innerNames) == INNER) {
                found = i;
            } else if (!aggregate || !isCorrelatedEquality(c, innerNames)) {
                return -1;
            }
        }
        return found;
    }

    private static boolean simple(SelectRelation r) {
        return simple(r, false);
    }

    /** One plain select item, no aggregation, grouping or limit (and no ordering unless allowed). */
    private static boolean simple(SelectRelation r, boolean allowOrder) {
        if (r.getSelectList().getItems().size() != 1 || r.getSelectList().isDistinct() || r.getGroupBy() != null
                && !r.getGroupBy().isEmpty() || r.hasGroupByClause() || r.getHaving() != null
                || r.getLimit() != null || !allowOrder && !r.getOrderBy().isEmpty() || r.getRelation() == null) {
            return false;
        }
        SelectListItem item = r.getSelectList().getItems().get(0);
        if (item.isStar() || item.getExpr() == null) {
            return false;
        }
        boolean[] unsafe = {false};
        replace(item.getExpr(), e -> {
            if (e instanceof AnalyticExpr || e instanceof Subquery && !allowOrder
                    || e instanceof FunctionCallExpr f && PgFunctions.isAggregateName(f.getFunctionName())) {
                unsafe[0] = true;
            }
            return null;
        });
        return !unsafe[0];
    }

    private static final int INNER = 0;
    private static final int OUTER = 1;
    private static final int MIXED_OR_OUTER = 2;

    /** Whether the expression uses only inner columns, only outer columns or both (constants count as inner). */
    private static int kind(Expr e, Set<String> innerNames) {
        boolean[] seen = new boolean[2];
        replace(e, x -> {
            if (x instanceof SlotRef ref) {
                seen[isInner(ref, innerNames) ? 0 : 1] = true;
            }
            return null;
        });
        if (seen[1] && seen[0]) {
            return MIXED_OR_OUTER;
        }
        return seen[1] ? OUTER : INNER;
    }

    private static boolean isInner(SlotRef ref, Set<String> innerNames) {
        List<String> parts = ref.getQualifiedName().getParts();
        // an unqualified column is resolved against the subquery first
        return parts.size() < 2 || innerNames.contains(parts.get(parts.size() - 2).toLowerCase(Locale.ROOT));
    }

    private static boolean isCorrelatedEquality(Expr e, Set<String> innerNames) {
        if (!(e instanceof BinaryPredicate p) || p.getOp() != BinaryType.EQ) {
            return false;
        }
        int left = kind(p.getChild(0), innerNames);
        int right = kind(p.getChild(1), innerNames);
        boolean leftConstant = !hasSlot(p.getChild(0));
        boolean rightConstant = !hasSlot(p.getChild(1));
        return !leftConstant && !rightConstant && left != MIXED_OR_OUTER && right != MIXED_OR_OUTER && left != right;
    }

    private static boolean hasSlot(Expr e) {
        boolean[] found = {false};
        replace(e, x -> {
            found[0] |= x instanceof SlotRef;
            return null;
        });
        return found[0];
    }

    static void names(Relation r, Set<String> out) {
        if (r instanceof JoinRelation j) {
            names(j.getLeft(), out);
            names(j.getRight(), out);
            return;
        }
        TableName name = r.getAlias() != null && r.getAlias().getTbl() != null ? r.getAlias()
                : r instanceof TableRelation t ? t.getName() : r.getAlias();
        if (name != null && name.getTbl() != null) {
            out.add(name.getTbl().toLowerCase(Locale.ROOT));
        }
    }

    private static List<Expr> conjuncts(Expr predicate) {
        List<Expr> result = new ArrayList<>();
        if (predicate != null) {
            split(predicate, result);
        }
        return result;
    }

    private static void split(Expr e, List<Expr> out) {
        if (e instanceof CompoundPredicate c && c.getOp() == CompoundPredicate.Operator.AND) {
            split(c.getChild(0), out);
            split(c.getChild(1), out);
        } else {
            out.add(e);
        }
    }

    private static Expr and(List<Expr> parts) {
        Expr result = null;
        for (Expr p : parts) {
            result = result == null ? p : new CompoundPredicate(CompoundPredicate.Operator.AND, result, p);
        }
        return result;
    }
}
