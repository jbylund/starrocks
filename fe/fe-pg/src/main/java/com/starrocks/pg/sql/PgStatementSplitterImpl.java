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

package com.starrocks.pg.sql;

import com.starrocks.pg.api.PgSession;
import com.starrocks.pg.api.PgSqlException;
import com.starrocks.pg.api.PgStatement;
import com.starrocks.pg.api.PgStatementSplitter;
import com.starrocks.pg.sql.parse.PgParser;

import java.util.ArrayList;
import java.util.List;

/**
 * Splits a PG query string with the real PG lexer and classifies each statement. Registered through
 * {@code META-INF/services/com.starrocks.pg.api.PgStatementSplitter}.
 *
 * <p>The parse trees stay in a small per-thread cache ({@link PgParser}), so {@link PgDialectParser} does not parse
 * the same statement again.
 */
public final class PgStatementSplitterImpl implements PgStatementSplitter {
    @Override
    public List<PgStatement> split(String pgSql, PgSession session) throws PgSqlException {
        List<PgParser.Statement> parsed = PgParser.parseAndCache(pgSql);
        List<PgStatement> result = new ArrayList<>(parsed.size());
        for (PgParser.Statement s : parsed) {
            PgStatementClassifier.Result c = PgStatementClassifier.classify(s.node());
            result.add(new PgStatement(s.text(), c.kind(), c.tag(), PgParser.paramCount(s.text())));
        }
        return result;
    }
}
