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

import com.starrocks.pg.api.PgSession;
import com.starrocks.pg.api.PgSqlException;
import com.starrocks.pg.compat.CompatSql;
import com.starrocks.pg.sql.ast.PgParsingException;
import com.starrocks.pg.sql.ast.PgStatementBuilders;
import com.starrocks.pg.sql.parse.PgParser;
import com.starrocks.pg.sql.proto.PgQuery;
import com.starrocks.qe.ConnectContext;
import com.starrocks.qe.SessionVariable;
import com.starrocks.sql.ast.OriginStatement;
import com.starrocks.sql.ast.QueryStatement;
import com.starrocks.sql.ast.SelectList;
import com.starrocks.sql.ast.SelectListItem;
import com.starrocks.sql.ast.SelectRelation;
import com.starrocks.sql.ast.StatementBase;
import com.starrocks.sql.ast.ValuesRelation;
import com.starrocks.sql.ast.expression.FunctionCallExpr;
import com.starrocks.sql.ast.expression.StringLiteral;
import com.starrocks.sql.parser.ParsingException;
import com.starrocks.sql.parser.SqlDialectParser;

import java.util.ArrayList;
import java.util.List;

/**
 * The {@code postgres} dialect: PG text to StarRocks AST, with libpg_query as the parser.
 *
 * <p>The statement usually comes from the per-thread cache of the splitter, so it is parsed once. The session is
 * {@link PgSession#of(ConnectContext)}: the live PG session on the observer, a read-only view on the leader.
 *
 * <p>Session statements that a MySQL-port client sends in this dialect (SET, BEGIN, COMMIT, ROLLBACK) go to the
 * StarRocks parser; that is also how a client switches back with {@code SET sql_dialect = 'mysql'}.
 */
public final class PgDialectParser implements SqlDialectParser {
    public static final String DIALECT = "postgres";

    @Override
    public String dialect() {
        return DIALECT;
    }

    @Override
    public List<StatementBase> parse(String sql, SessionVariable sessionVariable) {
        List<PgParser.Statement> parsed = new ArrayList<>(1);
        PgParser.Statement cached = PgParser.take(sql);
        try {
            if (cached != null) {
                parsed.add(cached);
            } else {
                parsed.addAll(PgParser.parse(sql));
            }
        } catch (PgSqlException e) {
            throw new PgParsingException(e.sqlState(), e.getMessage(), e.position().orElse(0));
        }
        PgSession session = PgSession.of(ConnectContext.get());
        List<StatementBase> result = new ArrayList<>(parsed.size());
        for (int i = 0; i < parsed.size(); i++) {
            PgParser.Statement s = parsed.get(i);
            try {
                result.add(buildOne(s, sql, i, session, sessionVariable));
            } catch (PgParsingException e) {
                throw e;
            } catch (StackOverflowError e) {
                throw PgParsingException.of("54001", "statement too complex");
            }
        }
        return result;
    }

    /** {@code SHOW name} is {@code SELECT current_setting('name') AS name}, answered by the PG catalog provider. */
    private static StatementBase showSetting(String name, String text) {
        if (name.equalsIgnoreCase("all")) {
            throw PgParsingException.unsupported("SHOW ALL");
        }
        SelectList list = new SelectList();
        list.addItem(new SelectListItem(new FunctionCallExpr("current_setting", List.of(new StringLiteral(name))), name));
        SelectRelation select = new SelectRelation(list, ValuesRelation.newDualRelation(), null, null, null);
        QueryStatement show = new QueryStatement(select);
        show.setOrigStmt(new OriginStatement(text, 0));
        return show;
    }

    private static StatementBase buildOne(PgParser.Statement s, String sql, int index, PgSession session,
                                          SessionVariable sessionVariable) {
        PgQuery.Node node = s.node();
        switch (node.getNodeCase()) {
            case VARIABLE_SET_STMT:
            case TRANSACTION_STMT: {
                try {
                    List<StatementBase> sr = CompatSql.parseStarRocks(s.text(), sessionVariable);
                    if (sr.size() == 1) {
                        sr.get(0).setOrigStmt(new OriginStatement(s.text(), 0));
                        return sr.get(0);
                    }
                } catch (ParsingException e) {
                    // fall through: not a statement that StarRocks knows either
                }
                throw PgParsingException.unsupported(s.text().split("\\s+", 2)[0].toUpperCase());
            }
            case VARIABLE_SHOW_STMT:
                return showSetting(node.getVariableShowStmt().getName(), s.text());
            default:
                break;
        }
        long sqlMode = sessionVariable == null ? 0 : sessionVariable.getSqlMode();
        StatementBase stmt = PgStatementBuilders.build(node, s.text(), session, sqlMode);
        stmt.setOrigStmt(new OriginStatement(s.text(), 0));
        return stmt;
    }
}
