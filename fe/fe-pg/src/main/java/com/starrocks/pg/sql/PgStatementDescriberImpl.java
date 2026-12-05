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

package com.starrocks.pg.sql;

import com.starrocks.catalog.Column;
import com.starrocks.pg.api.PgColumn;
import com.starrocks.pg.api.PgDescription;
import com.starrocks.pg.api.PgSession;
import com.starrocks.pg.api.PgSqlException;
import com.starrocks.pg.api.PgStatementDescriber;
import com.starrocks.pg.api.PgType;
import com.starrocks.pg.api.PgTypes;
import com.starrocks.pg.catalog.PgDeclaredTypes;
import com.starrocks.pg.compat.CompatAnalyzer;
import com.starrocks.pg.sql.ast.PgParsingException;
import com.starrocks.pg.sql.ast.PgStatementBuilders;
import com.starrocks.pg.sql.parse.PgParser;
import com.starrocks.sql.analyzer.SemanticException;
import com.starrocks.sql.ast.InsertStmt;
import com.starrocks.sql.ast.QueryRelation;
import com.starrocks.sql.ast.QueryStatement;
import com.starrocks.sql.ast.StatementBase;
import com.starrocks.sql.ast.ValuesRelation;
import com.starrocks.sql.ast.expression.CastExpr;
import com.starrocks.sql.ast.expression.Expr;
import com.starrocks.sql.ast.expression.Parameter;
import com.starrocks.type.Type;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Describe before execution: parses the statement afresh, builds the AST, analyzes it (never executes it) and reads
 * the result column types off the analyzed query. Parameter types are the declared ones, or are inferred from the
 * operand a {@code $n} is compared with, added to, or matched against; {@code unknown} when there is none.
 */
public final class PgStatementDescriberImpl implements PgStatementDescriber {
    @Override
    public PgDescription describe(String pgSql, int[] declaredTypes, PgSession session) throws PgSqlException {
        List<PgParser.Statement> parsed = PgParser.parse(pgSql);
        if (parsed.size() != 1) {
            throw new PgSqlException("42601", "cannot insert multiple commands into a prepared statement");
        }
        PgParser.Statement s = parsed.get(0);
        PgStatementBuilders.Built built;
        try {
            long sqlMode = session.context() == null ? 0 : session.context().getSessionVariable().getSqlMode();
            built = PgStatementBuilders.buildWithParameters(s.node(), s.text(), session, sqlMode);
        } catch (PgParsingException e) {
            throw new PgSqlException(e.sqlState(), e.getMessage().replaceFirst("^\\[pg:[0-9A-Z]{5}(@\\d+)?\\] ", ""),
                    e.position());
        }
        StatementBase stmt = built.statement();
        boolean query = stmt instanceof QueryStatement;
        boolean insert = stmt instanceof InsertStmt;
        if ((query || insert) && session.context() != null) {
            try {
                CompatAnalyzer.analyze(stmt, session.context());
            } catch (SemanticException e) {
                throw new PgSqlException(sqlState(e.getMessage()), e.getMessage());
            }
        }
        int count = Math.max(built.maxParam(), declaredTypes == null ? 0 : declaredTypes.length);
        List<PgType> parameterTypes = parameterTypes(built, count, declaredTypes, insertTargets(stmt));
        List<PgColumn> columns = null;
        if (query && ((QueryStatement) stmt).getQueryRelation().getScope() != null) {
            columns = columns(((QueryStatement) stmt).getQueryRelation());
        }
        return new PgDescription(parameterTypes, columns);
    }

    private static List<PgType> parameterTypes(PgStatementBuilders.Built built, int count, int[] declared,
                                               Map<Integer, Type> targets) {
        Map<Integer, Type> inferred = new HashMap<>(targets);
        for (Expr parent : built.parameterParents()) {
            Type other = null;
            for (Expr child : parent.getChildren()) {
                if (!(unwrap(child) instanceof Parameter)) {
                    Type t = unwrap(child).getType();
                    if (t != null && !t.isInvalid() && !t.isNull()) {
                        other = t;
                        break;
                    }
                }
            }
            if (other == null) {
                continue;
            }
            for (Expr child : parent.getChildren()) {
                if (unwrap(child) instanceof Parameter p) {
                    inferred.putIfAbsent(p.getSlotId(), other);
                }
            }
        }
        List<PgType> types = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            PgType type = PgTypes.UNKNOWN;
            if (declared != null && i < declared.length && declared[i] != 0) {
                PgType d = PgTypes.byOid(declared[i]);
                if (d != null) {
                    type = d;
                }
            } else if (inferred.containsKey(i)) {
                type = PgTypes.forStarRocks(inferred.get(i));
            }
            types.add(type);
        }
        return types;
    }

    /** For {@code INSERT ... VALUES ($1, $2)}: the type of the target column of each parameter. */
    private static Map<Integer, Type> insertTargets(StatementBase stmt) {
        Map<Integer, Type> result = new HashMap<>();
        if (!(stmt instanceof InsertStmt insert) || insert.getTargetTable() == null
                || !(insert.getQueryStatement().getQueryRelation() instanceof ValuesRelation values)) {
            return result;
        }
        List<Column> columns = new ArrayList<>();
        if (insert.getTargetColumnNames() != null) {
            for (String name : insert.getTargetColumnNames()) {
                Column column = insert.getTargetTable().getColumn(name);
                columns.add(column);
            }
        } else {
            columns.addAll(insert.getTargetTable().getBaseSchema());
        }
        for (List<Expr> row : values.getRows()) {
            for (int j = 0; j < row.size() && j < columns.size(); j++) {
                if (unwrap(row.get(j)) instanceof Parameter p && columns.get(j) != null) {
                    result.putIfAbsent(p.getSlotId(), columns.get(j).getType());
                }
            }
        }
        return result;
    }

    private static Expr unwrap(Expr e) {
        while (e instanceof CastExpr c && c.isImplicit() && !c.getChildren().isEmpty()) {
            e = c.getChild(0);
        }
        return e;
    }

    private static List<PgColumn> columns(QueryRelation relation) {
        List<String> names = relation.getColumnOutputNames();
        List<Expr> outputs = relation.getOutputExpression();
        List<PgColumn> columns = new ArrayList<>(names.size());
        for (int i = 0; i < names.size(); i++) {
            columns.add(PgColumn.of(names.get(i), PgDeclaredTypes.describe(outputs.get(i))));
        }
        return columns;
    }

    private static String sqlState(String message) {
        String m = message == null ? "" : message.toLowerCase();
        if (m.contains("unknown table") || m.contains("table") && m.contains("not exist")) {
            return "42P01";
        }
        if (m.contains("cannot be resolved") || m.contains("unknown column")) {
            return "42703";
        }
        return "42000";
    }
}
