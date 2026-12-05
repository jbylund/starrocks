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

import com.starrocks.pg.api.PgSession;
import com.starrocks.pg.compat.CompatAnalyzer;
import com.starrocks.pg.sql.proto.PgQuery;
import com.starrocks.qe.ConnectContext;
import com.starrocks.sql.ast.StatementBase;
import com.starrocks.sql.ast.expression.ArithmeticExpr;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Builds a PG statement as a StarRocks AST, with PG's integer division.
 *
 * <p>PG's {@code int / int} is integer division and StarRocks' {@code /} is not, and only types tell them apart.
 * So the statement is built, an analyzed copy shows which {@code /} have two integer operands, and the statement is
 * built again with those as {@code DIV}. This repeats because {@code (a / b) / c} only shows its second division
 * once the first is integer. The builder is deterministic, so the n-th division of one build is the n-th of the next.
 * When there is no session to analyze in, or analysis fails, the divisions stay as they are.
 */
public final class PgStatementBuilders {
    private static final int MAX_ROUNDS = 6;

    private PgStatementBuilders() {
    }

    /**
     * @param node        the parsed statement
     * @param text        the statement text
     * @param session     the session view
     * @param sqlMode     the {@code sql_mode} of the session
     */
    public static StatementBase build(PgQuery.Node node, String text, PgSession session, long sqlMode) {
        return buildWithParameters(node, text, session, sqlMode).statement();
    }

    /** A built statement, with what Describe needs to infer parameter types. */
    public record Built(StatementBase statement, int maxParam, List<com.starrocks.sql.ast.expression.Expr> parameterParents) {
    }

    public static Built buildWithParameters(PgQuery.Node node, String text, PgSession session, long sqlMode) {
        Set<Integer> intDivide = new HashSet<>();
        Set<Integer> roundCasts = new HashSet<>();
        Map<Integer, com.starrocks.type.Type> arrayTypes = new HashMap<>();
        Set<Integer> jsonContains = new HashSet<>();
        Set<Integer> dateDiffs = new HashSet<>();
        PgBuildState state = new PgBuildState(session, sqlMode, intDivide, roundCasts);
        StatementBase statement = state.statements.build(node, text);
        Built first = new Built(statement, state.maxParam, state.parameterParents);
        ConnectContext ctx = session.context();
        if (!state.hasDivision() || ctx == null || analyzable(statement) == null) {
            return first;
        }
        for (int round = 0; round < MAX_ROUNDS; round++) {
            PgBuildState probe = new PgBuildState(session, sqlMode, new HashSet<>(intDivide), new HashSet<>(roundCasts));
            probe.arrayTypes.putAll(arrayTypes);
            probe.jsonContains.addAll(jsonContains);
            probe.dateDiffs.addAll(dateDiffs);
            StatementBase copy = probe.statements.build(node, text);
            boolean failed = false;
            try {
                CompatAnalyzer.analyze(analyzable(copy), ctx);
            } catch (RuntimeException e) {
                failed = true;   // a comparison with an array literal fails analysis; the operand types are still known
            }
            boolean changed = false;
            for (int i = 0; i < probe.arrayCompares.size(); i++) {
                PgBuildState.ArrayCompare c = probe.arrayCompares.get(i);
                com.starrocks.sql.ast.expression.Expr other = c.literalRight() ? c.predicate().getChild(0)
                        : c.predicate().getChild(1);
                if (!arrayTypes.containsKey(i) && other.getType() != null && other.getType().isArrayType()) {
                    arrayTypes.put(i, other.getType());
                    changed = true;
                }
            }
            for (int i = 0; i < probe.containments.size(); i++) {
                com.starrocks.sql.ast.expression.FunctionCallExpr c = probe.containments.get(i);
                if (!jsonContains.contains(i) && (isJson(c.getChild(0)) || isJson(c.getChild(1)))) {
                    jsonContains.add(i);
                    changed = true;
                }
            }
            for (int i = 0; i < probe.subtractions.size(); i++) {
                ArithmeticExpr d = probe.subtractions.get(i);
                if (!dateDiffs.contains(i) && d.getChildren().size() == 2 && isDate(d.getChild(0)) && isDate(d.getChild(1))) {
                    dateDiffs.add(i);
                    changed = true;
                }
            }
            if (failed && !changed) {
                break;
            }
            List<ArithmeticExpr> divisions = probe.divisions;
            for (int i = 0; i < divisions.size(); i++) {
                ArithmeticExpr d = divisions.get(i);
                if (!intDivide.contains(i) && d.getChildren().size() == 2
                        && isInteger(d.getChild(0)) && isInteger(d.getChild(1))) {
                    intDivide.add(i);
                    changed = true;
                }
            }
            for (int i = 0; i < probe.intCasts.size(); i++) {
                com.starrocks.sql.ast.expression.Expr operand = probe.intCasts.get(i).getChild(0);
                if (!roundCasts.contains(i) && operand.getType() != null
                        && (operand.getType().isDecimalV2() || operand.getType().isDecimalV3()
                        || operand.getType().isFloatingPointType())) {
                    roundCasts.add(i);
                    changed = true;
                }
            }
            if (!changed) {
                break;
            }
        }
        if (intDivide.isEmpty() && roundCasts.isEmpty() && arrayTypes.isEmpty() && jsonContains.isEmpty()
                && dateDiffs.isEmpty()) {
            return first;
        }
        PgBuildState last = new PgBuildState(session, sqlMode, intDivide, roundCasts);
        last.arrayTypes.putAll(arrayTypes);
        last.jsonContains.addAll(jsonContains);
        last.dateDiffs.addAll(dateDiffs);
        StatementBase rebuilt = last.statements.build(node, text);
        return new Built(rebuilt, last.maxParam, last.parameterParents);
    }

    private static boolean isJson(com.starrocks.sql.ast.expression.Expr e) {
        return e.getType() != null && e.getType().isJsonType();
    }

    private static boolean isDate(com.starrocks.sql.ast.expression.Expr e) {
        return e.getType() != null && e.getType().isDate();
    }

    /** The part of a statement to analyze for types: a view or CREATE TABLE AS is analyzed through its query. */
    private static StatementBase analyzable(StatementBase statement) {
        if (statement instanceof com.starrocks.sql.ast.CreateViewStmt view) {
            return view.getQueryStatement();
        }
        if (statement instanceof com.starrocks.sql.ast.CreateTableAsSelectStmt ctas) {
            return ctas.getQueryStatement();
        }
        if (statement instanceof com.starrocks.sql.ast.QueryStatement || statement instanceof com.starrocks.sql.ast.InsertStmt
                || statement instanceof com.starrocks.sql.ast.UpdateStmt
                || statement instanceof com.starrocks.sql.ast.DeleteStmt) {
            return statement;
        }
        return null;
    }

    private static boolean isInteger(com.starrocks.sql.ast.expression.Expr e) {
        return e.getType() != null && e.getType().isIntegerType();
    }
}
