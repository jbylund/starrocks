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

import com.starrocks.pg.api.PgSession;
import com.starrocks.sql.ast.expression.ArithmeticExpr;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * State shared by the builders of one statement build: the session view, the sql mode, and the bookkeeping of
 * the integer-division rewrite.
 *
 * <p>The builder walks the tree in a fixed order, so the n-th {@code /} of one round is the n-th {@code /} of the
 * next round. {@link #intDivide} holds the indexes that earlier rounds found to have two integer operands; those
 * are built as {@code DIV}.
 */
final class PgBuildState {
    final PgSession session;
    final long sqlMode;
    /** Indexes of the {@code /} operators to build as integer division. */
    final Set<Integer> intDivide;
    /** Indexes of the casts to an integer type whose operand is fractional: they round, as in PG. */
    final Set<Integer> roundCasts;
    /** Every such cast built in this round, in build order. */
    final List<com.starrocks.sql.ast.expression.CastExpr> intCasts = new ArrayList<>();
    /** Every {@code /} built in this round, in build order. */
    final List<ArithmeticExpr> divisions = new ArrayList<>();
    /** Expressions with a {@code $n} among their direct operands, for parameter type inference. */
    final List<com.starrocks.sql.ast.expression.Expr> parameterParents = new ArrayList<>();
    /** Catalog relations substituted without an alias: {@code schema.name} (lower case) to the name they are known by. */
    final java.util.Map<String, String> catalogAliases = new java.util.HashMap<>();
    /** A comparison of an expression with a PG array literal in string form, in build order. */
    record ArrayCompare(com.starrocks.sql.ast.expression.BinaryPredicate predicate, boolean literalRight) {
    }

    /** Every such comparison built in this round. */
    final List<ArrayCompare> arrayCompares = new ArrayList<>();
    /** The array type the type pass found for the other operand of a comparison, by index in {@link #arrayCompares}. */
    final java.util.Map<Integer, com.starrocks.type.Type> arrayTypes = new java.util.HashMap<>();
    /** Aliases (lower case) of int2vector and oidvector columns, which PG subscripts from 0. */
    final java.util.Set<String> zeroBased = new HashSet<>();
    /** The {@code @>} and {@code <@} built in this round, in build order: array containment until the types say JSON. */
    final List<com.starrocks.sql.ast.expression.FunctionCallExpr> containments = new ArrayList<>();
    /** Indexes of the containments whose operands are JSON. */
    final Set<Integer> jsonContains = new HashSet<>();
    /** The subtractions of two non-literal operands built in this round, in build order. */
    final List<ArithmeticExpr> subtractions = new ArrayList<>();
    /** Indexes of the subtractions of two dates: PG gives their difference in days as an integer. */
    final Set<Integer> dateDiffs = new HashSet<>();
    /** Record relations: alias (lower case) to the column name and the expression that reads it, in column order. */
    final java.util.Map<String, java.util.Map<String, com.starrocks.sql.ast.expression.Expr>> records =
            new java.util.LinkedHashMap<>();
    /** The relations built from the catalog provider (pg_catalog and information_schema), by identity. */
    final java.util.Set<com.starrocks.sql.ast.Relation> catalogRelations = java.util.Collections.newSetFromMap(
            new java.util.IdentityHashMap<>());
    /** Table aliases of single-column functions, which PG also lets stand for the column: alias to column name. */
    final java.util.Map<String, String> scalarAliases = new java.util.HashMap<>();
    /** Counts the derived tables that the correlated-subquery rewrite adds. */
    int subqueryCount;
    /** The highest {@code $n} seen. */
    int maxParam;

    final PgExprBuilder exprs;
    final PgQueryBuilder queries;
    final PgStatementBuilder statements;

    PgBuildState(PgSession session, long sqlMode, Set<Integer> intDivide, Set<Integer> roundCasts) {
        this.session = session;
        this.sqlMode = sqlMode;
        this.intDivide = intDivide == null ? new HashSet<>() : intDivide;
        this.roundCasts = roundCasts == null ? new HashSet<>() : roundCasts;
        this.exprs = new PgExprBuilder(this);
        this.queries = new PgQueryBuilder(this);
        this.statements = new PgStatementBuilder(this);
    }

    /** Registers a {@code /} and returns the operator to use for it. */
    ArithmeticExpr.Operator divideOperator() {
        int index = divisions.size();
        return intDivide.contains(index) ? ArithmeticExpr.Operator.INT_DIVIDE : ArithmeticExpr.Operator.DIVIDE;
    }

    boolean hasDivision() {
        return !divisions.isEmpty() || !intCasts.isEmpty() || !arrayCompares.isEmpty() || !containments.isEmpty()
                || !subtractions.isEmpty();
    }
}
