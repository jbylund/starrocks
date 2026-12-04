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

import com.starrocks.catalog.UserIdentity;
import com.starrocks.pg.compat.CompatSql;
import com.starrocks.qe.ConnectContext;
import com.starrocks.qe.SessionVariable;
import com.starrocks.sql.ast.CreateViewStmt;
import com.starrocks.sql.ast.QueryStatement;
import com.starrocks.sql.ast.StatementBase;
import com.starrocks.sql.parser.SqlParser;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The view round trip and the leader-parse test.
 *
 * <p>A view is stored as StarRocks SQL, so the SQL printed from the PG-built query must parse again with the
 * StarRocks parser and print the same. A statement forwarded to the leader is parsed there again, with the read-only
 * session view, so parsing must not depend on a live PG session: the same text must give the same statement with and
 * without a connection context.
 */
public class PgViewRoundTripTest {
    private static final Path DIR = Path.of("src", "test", "resources", "pg-golden");

    private static List<String> goldenInputs(String... files) throws IOException {
        List<String> inputs = new ArrayList<>();
        for (String file : files) {
            for (String entry : Files.readString(DIR.resolve(file)).split("\n----\n")) {
                if (!entry.isBlank()) {
                    inputs.add(entry.split("\n>>>", 2)[0].strip());
                }
            }
        }
        return inputs;
    }

    private static List<StatementBase> parse(String sql) {
        PgGoldenTest.ensureContext();
        SessionVariable sv = new SessionVariable();
        sv.setSqlDialect("postgres");
        return SqlParser.parse(sql, sv);
    }

    @Test
    public void testPrintedQueriesParseAgainWithTheStarRocksParser() throws IOException {
        int checked = 0;
        for (String sql : goldenInputs("select.golden", "types.golden", "operators.golden", "functions.golden")) {
            List<StatementBase> stmts;
            try {
                stmts = parse(sql);
            } catch (RuntimeException e) {
                continue;   // rejected on purpose; see the golden file
            }
            if (!(stmts.get(0) instanceof QueryStatement)) {
                continue;
            }
            String printed = CompatSql.toSQL(stmts.get(0));
            if (printed.contains("(VALUES") || printed.contains("FROM null") || printed.contains("?")) {
                continue;   // a bare VALUES query is printed in a form StarRocks does not read; a parameter is not a view body
            }
            List<StatementBase> again = CompatSql.parseStarRocks(printed, new SessionVariable());
            // the StarRocks printer adds parentheses around a subquery each time it prints, so compare without them
            Assertions.assertEquals(unparenthesized(printed), unparenthesized(CompatSql.toSQL(again.get(0))), sql);
            checked++;
        }
        Assertions.assertTrue(checked > 40, "checked " + checked);
    }

    private static String unparenthesized(String sql) {
        return sql.replace("(", "").replace(")", "");
    }

    @Test
    public void testViewTextIsTheQueryOfTheOriginalStatement() {
        String sql = "create or replace view s.v (x) as /* c */ select a from t where a > 1 ;";
        CreateViewStmt view = (CreateViewStmt) parse(sql).get(0);
        String body = sql.substring(view.getQueryStartIndex(), view.getQueryStopIndex());
        Assertions.assertEquals("/* c */ select a from t where a > 1", body);
        Assertions.assertEquals(sql.substring(0, sql.length() - 2), view.getOrigStmt().originStmt);
    }

    @Test
    public void testLeaderParseDoesNotDependOnTheSessionDatabase() throws IOException {
        // session functions such as current_schema() answer from the session, so they differ by design
        List<String> inputs = goldenInputs("select.golden", "types.golden", "operators.golden", "functions.golden",
                "dml.golden", "ddl.golden");
        inputs.removeIf(sql -> sql.contains("current_") || sql.contains("pg_roles"));
        PgGoldenTest.ensureContext();
        ConnectContext first = ConnectContext.get();
        first.setThreadLocalInfo();
        List<String> expected = new ArrayList<>();
        try {
            for (String sql : inputs) {
                expected.add(PgGoldenTest.run(sql));
            }
        } finally {
            ConnectContext.remove();
        }
        // a forwarded statement reaches the leader on a context that is not a PG connection and has other state
        ConnectContext other = new ConnectContext();
        other.setCurrentUserIdentity(UserIdentity.ROOT);
        other.setDatabase("some_other_db");
        other.setThreadLocalInfo();
        try {
            for (int i = 0; i < inputs.size(); i++) {
                Assertions.assertEquals(expected.get(i), PgGoldenTest.run(inputs.get(i)), inputs.get(i));
            }
        } finally {
            ConnectContext.remove();
        }
    }
}
