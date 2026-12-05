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
import com.starrocks.pg.sql.ast.PgParsingException;
import com.starrocks.qe.ConnectContext;
import com.starrocks.qe.SessionVariable;
import com.starrocks.sql.analyzer.SemanticException;
import com.starrocks.sql.ast.ColWithComment;
import com.starrocks.sql.ast.ColumnDef;
import com.starrocks.sql.ast.CreateTableStmt;
import com.starrocks.sql.ast.CreateViewStmt;
import com.starrocks.sql.ast.DeleteStmt;
import com.starrocks.sql.ast.DropTableStmt;
import com.starrocks.sql.ast.ParseNode;
import com.starrocks.sql.ast.StatementBase;
import com.starrocks.sql.ast.UpdateStmt;
import com.starrocks.sql.parser.SqlParser;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Golden files by feature. An entry is the PG input, a line {@code >>>}, then the expected StarRocks SQL as printed
 * by {@code CompatSql.toSQL} (statements joined by {@code ;} lines), or {@code ERROR <sqlstate> <message>}. Entries are
 * separated by a line {@code ----}. Run with {@code -Dgolden.update=true} to rewrite the expectations, then review
 * the diff.
 */
public class PgGoldenTest {
    private static final Path DIR = Path.of("src", "test", "resources", "pg-golden");

    @Test
    public void testGoldenFiles() throws IOException {
        boolean update = Boolean.getBoolean("golden.update");
        List<String> failures = new ArrayList<>();
        try (var files = Files.list(DIR)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".golden")).sorted().collect(Collectors.toList())) {
                List<String> out = new ArrayList<>();
                for (String entry : Files.readString(file).split("\n----\n")) {
                    if (entry.isBlank()) {
                        continue;
                    }
                    String input = entry.split("\n>>>", 2)[0].strip();
                    String expected = entry.contains("\n>>>") ? entry.split("\n>>>", 2)[1].strip() : "";
                    // version() embeds the build's version (a constant inlined at compile time), which differs between
                    // build.sh and a plain Maven build.
                    String actual = run(input).replaceAll(" on StarRocks [^']*'", " on StarRocks <version>'");
                    if (!actual.equals(expected)) {
                        failures.add(file.getFileName() + ": " + input + "\n  expected: " + expected + "\n  actual:   " + actual);
                    }
                    out.add(input + "\n>>> " + actual);
                }
                if (update) {
                    Files.writeString(file, String.join("\n----\n", out) + "\n");
                }
            }
        }
        if (!update) {
            Assertions.assertTrue(failures.isEmpty(), String.join("\n", failures));
        }
    }

    /** CompatSql.toSQL prints queries, INSERT and DELETE; the statements it does not print are summarized here. */
    static String render(StatementBase stmt) {
        StringBuilder sb = new StringBuilder();
        if (stmt.isExplain()) {
            sb.append("EXPLAIN ").append(stmt.getExplainLevel()).append(" ");
        }
        if (stmt instanceof CreateTableStmt c) {
            sb.append("CREATE TABLE").append(c.isSetIfNotExists() ? " IF NOT EXISTS " : " ");
            sb.append(c.getTableRef().getQualifiedName());
            if (c.getColumnDefs() != null) {
                sb.append(" (").append(c.getColumnDefs().stream().map(PgGoldenTest::column).collect(Collectors.joining(", ")));
                sb.append(")");
            }
            if (c.getKeysDesc() != null) {
                sb.append(" ").append(c.getKeysDesc().getKeysType()).append(c.getKeysDesc().getKeysColumnNames());
            }
            if (c.getDistributionDesc() != null) {
                sb.append(" DISTRIBUTED BY HASH");
            }
        } else if (stmt instanceof CreateViewStmt v) {
            sb.append("CREATE ").append(v.isReplace() ? "OR REPLACE " : "").append("VIEW ");
            sb.append(v.getTableRef().getQualifiedName());
            if (v.getColWithComments() != null) {
                sb.append(" ").append(v.getColWithComments().stream().map(ColWithComment::getColName)
                        .collect(Collectors.toList()));
            }
            sb.append(" AS [").append(stmt.getOrigStmt().originStmt, v.getQueryStartIndex(), v.getQueryStopIndex());
            sb.append("]\n").append(CompatSql.toSQL(v.getQueryStatement()));
        } else if (stmt instanceof DropTableStmt d) {
            sb.append("DROP ").append(d.isView() ? "VIEW " : "TABLE ").append(d.isSetIfExists() ? "IF EXISTS " : "");
            sb.append(d.getTableRef().getQualifiedName());
        } else if (stmt instanceof UpdateStmt u) {
            sb.append("UPDATE ").append(u.getTableRef().getQualifiedName()).append(" SET ");
            sb.append(u.getAssignments().stream().map(a -> a.getColumn() + " = " + CompatSql.toSQL(a.getExpr()))
                    .collect(Collectors.joining(", ")));
            if (u.getFromRelations() != null) {
                sb.append(" FROM ").append(relations(u.getFromRelations()));
            }
            if (u.getWherePredicate() != null) {
                sb.append(" WHERE ").append(CompatSql.toSQL(u.getWherePredicate()));
            }
        } else if (stmt instanceof DeleteStmt d) {
            sb.append("DELETE FROM ").append(d.getTableRef().getQualifiedName());
            if (d.getUsingRelations() != null) {
                sb.append(" USING ").append(relations(d.getUsingRelations()));
            }
            if (d.getWherePredicate() != null) {
                sb.append(" WHERE ").append(CompatSql.toSQL(d.getWherePredicate()));
            }
        } else {
            String sql = CompatSql.toSQL(stmt);
            sb.append(sql.isEmpty() ? stmt.getClass().getSimpleName() : sql);
        }
        return sb.toString();
    }

    private static String relations(List<? extends ParseNode> relations) {
        return relations.stream().map(CompatSql::toSQL).collect(Collectors.joining(", "));
    }

    private static String column(ColumnDef d) {
        StringBuilder sb = new StringBuilder(d.getName()).append(" ").append(d.getType());
        sb.append(d.isAllowNull() ? "" : " NOT NULL").append(d.isAutoIncrement() ? " AUTO_INCREMENT" : "");
        ColumnDef.DefaultValueDef def = d.getDefaultValueDef();
        if (def != null && def.isSet) {
            sb.append(" DEFAULT ").append(def.expr == null ? "NULL" : CompatSql.toSQL(def.expr));
        }
        return sb.toString();
    }

    /** The parser runs inside a connection thread on the FE; a bare context stands in for the leader's read-only view. */
    static void ensureContext() {
        if (ConnectContext.get() == null) {
            ConnectContext ctx = new ConnectContext();
            ctx.setCurrentUserIdentity(UserIdentity.ROOT);
            ctx.setQualifiedUser("root");
            ctx.setThreadLocalInfo();
        }
    }

    static String run(String pg) {
        ensureContext();
        SessionVariable sv = new SessionVariable();
        sv.setSqlDialect("postgres");
        try {
            List<StatementBase> stmts = SqlParser.parse(pg, sv);
            return stmts.stream().map(PgGoldenTest::render).collect(Collectors.joining(";\n")).stripTrailing();
        } catch (PgParsingException e) {
            return "ERROR " + e.sqlState() + " " + e.getMessage().replaceFirst("^\\[pg:[0-9A-Z]{5}(@\\d+)?\\] ", "");
        } catch (SemanticException e) {
            // the catalog provider answers an unknown relation with a PG error that carries its SQLSTATE
            return "ERROR " + e.getMessage().replaceFirst("^.*?\\[pg:([0-9A-Z]{5})\\] ", "$1 ");
        } catch (RuntimeException e) {
            StackTraceElement[] st = e.getStackTrace();
            return "CRASH " + e + " at " + (st.length > 0 ? st[0] : "") + " / " + (st.length > 1 ? st[1] : "");
        }
    }
}
