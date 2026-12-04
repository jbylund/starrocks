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

package com.starrocks.pg.wire;

import com.starrocks.pg.api.PgColumn;
import com.starrocks.pg.api.PgDescription;
import com.starrocks.pg.api.PgSession;
import com.starrocks.pg.api.PgSqlException;
import com.starrocks.pg.api.PgStatementDescriber;
import com.starrocks.pg.api.PgType;
import com.starrocks.pg.api.PgTypes;
import com.starrocks.pg.catalog.PgDeclaredTypes;
import com.starrocks.pg.compat.CompatAnalyzer;
import com.starrocks.pg.compat.CompatSql;
import com.starrocks.qe.ConnectContext;
import com.starrocks.sql.ast.QueryStatement;
import com.starrocks.sql.ast.StatementBase;
import com.starrocks.sql.ast.expression.Expr;

import java.util.ArrayList;
import java.util.List;

/**
 * The describer WS2 uses until WS3's lands: every {@code $n} becomes a typed NULL, the text is parsed with the
 * stock StarRocks parser and analyzed (a fresh AST that is thrown away), and the output expression types become the
 * result columns. Parameter types are the declared ones, or {@code unknown}. Statements that are not queries have
 * no result columns, so {@code SHOW} and {@code EXPLAIN} describe as NoData with this fallback.
 */
public final class FallbackDescriber implements PgStatementDescriber {
    private final PgLiteralFormatter.Style style;

    public FallbackDescriber(PgLiteralFormatter.Style style) {
        this.style = style;
    }

    @Override
    public PgDescription describe(String pgSql, int[] declaredTypes, PgSession session) throws PgSqlException {
        int count = Math.max(PgSqlScanner.countParams(pgSql), declaredTypes.length);
        List<PgType> params = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int oid = i < declaredTypes.length ? declaredTypes[i] : 0;
            PgType t = oid == 0 ? null : PgTypes.byOid(oid);
            params.add(t == null ? PgTypes.UNKNOWN : t);
        }
        ConnectContext ctx = session.context();
        if (ctx == null) {
            return new PgDescription(params, null);
        }
        String text = PgSqlScanner.replaceParams(pgSql, n -> {
            int oid = n - 1 < declaredTypes.length ? declaredTypes[n - 1] : 0;
            return PgLiteralFormatter.nullLiteral(oid, PgLiteralFormatter.Style.STARROCKS);
        });
        try {
            List<StatementBase> stmts = CompatSql.parseStarRocks(text, ctx.getSessionVariable());
            if (stmts.isEmpty()) {
                return new PgDescription(params, null);
            }
            StatementBase stmt = stmts.get(0);
            if (!(stmt instanceof QueryStatement)) {
                return new PgDescription(params, null);
            }
            CompatAnalyzer.analyze(stmt, ctx);
            QueryStatement query = (QueryStatement) stmt;
            List<String> names = query.getQueryRelation().getColumnOutputNames();
            List<Expr> exprs = query.getQueryRelation().getOutputExpression();
            List<PgColumn> columns = new ArrayList<>(exprs.size());
            for (int i = 0; i < exprs.size(); i++) {
                com.starrocks.type.Type type = exprs.get(i).getType();
                columns.add(new PgColumn(names.get(i), PgDeclaredTypes.describe(exprs.get(i)), PgTypes.typmod(type), 0,
                        (short) 0));
            }
            return new PgDescription(params, columns);
        } catch (RuntimeException e) {
            PgError err = PgError.fromMysqlError(0, null, e.getMessage() == null ? e.toString() : e.getMessage());
            throw new PgSqlException(err.sqlState(), err.message(), err.position(), e);
        }
    }
}
