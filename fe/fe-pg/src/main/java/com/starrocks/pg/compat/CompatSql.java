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
package com.starrocks.pg.api;
package com.starrocks.pg.compat;

import com.starrocks.qe.SessionVariable;
import com.starrocks.sql.analyzer.AstToSQLBuilder;
import com.starrocks.sql.ast.ParseNode;
import com.starrocks.sql.ast.StatementBase;
import com.starrocks.sql.parser.SqlParser;

import java.util.List;

/**
 * Facade over the StarRocks SQL parser and SQL generator. Used by WS3.
 */
public final class CompatSql {
    public static final String STARROCKS_DIALECT = "StarRocks";

    private CompatSql() {
    }

    /** Regenerates StarRocks SQL text from an AST. */
    public static String toSQL(ParseNode node) {
        return AstToSQLBuilder.toSQL(node);
    }

    /**
     * Parses StarRocks SQL even when {@code sql_dialect} names a registered dialect: the parser runs on a
     * copy of the variables with the dialect reset, so it does not dispatch back to the caller.
     */
    public static List<StatementBase> parseStarRocks(String sql, SessionVariable sessionVariable) {
        SessionVariable copy = sessionVariable.clone();
        copy.setSqlDialect(STARROCKS_DIALECT);
        return SqlParser.parse(sql, copy);
    }
}
