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

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.starrocks.pg.sql.ast.PgParsingException;
import com.starrocks.qe.SessionVariable;
import com.starrocks.sql.analyzer.SemanticException;
import com.starrocks.sql.parser.SqlParser;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Every statement of the recorded client corpus must build an AST or be refused on purpose with {@code 0A000}.
 * The counts go to {@code target/pg-corpus-coverage.txt}.
 */
public class PgCorpusCoverageTest {
    private static final String[] FILES = {"psql", "pgjdbc", "psycopg2", "psycopg3", "sqlalchemy"};

    @Test
    public void testEveryCorpusStatementBuildsOrIsRefusedOnPurpose() throws IOException {
        PgGoldenTest.ensureContext();
        int total = 0;
        int built = 0;
        int refused = 0;
        int pgErrors = 0;
        List<String> failures = new ArrayList<>();
        List<String> refusals = new ArrayList<>();
        for (String file : FILES) {
            try (InputStream in = getClass().getResourceAsStream("/pg-corpus/" + file + ".jsonl")) {
                Assertions.assertNotNull(in, file);
                for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                    if (line.isBlank()) {
                        continue;
                    }
                    JsonObject o = JsonParser.parseString(line).getAsJsonObject();
                    String sql = o.get("sql").getAsString();
                    String id = o.get("id").getAsString();
                    total++;
                    SessionVariable sv = new SessionVariable();
                    sv.setSqlDialect("postgres");
                    try {
                        SqlParser.parse(sql, sv);
                        built++;
                    } catch (PgParsingException e) {
                        if (e.sqlState().equals("0A000")) {
                            refused++;
                            refusals.add(id + " " + e.getMessage());
                        } else {
                            failures.add(id + " " + e.getMessage() + "\n    " + sql.replace("\n", " "));
                        }
                    } catch (SemanticException e) {
                        if (e.getMessage().contains("[pg:")) {
                            pgErrors++;   // the catalog says the relation is not there: a PG error on purpose
                            refusals.add(id + " " + e.getMessage());
                        } else {
                            failures.add(id + " " + e + "\n    " + sql.replace("\n", " "));
                        }
                    } catch (RuntimeException e) {
                        failures.add(id + " " + e + "\n    " + sql.replace("\n", " "));
                    }
                }
            }
        }
        Path report = Path.of("target", "pg-corpus-coverage.txt");
        Files.createDirectories(report.getParent());
        StringBuilder sb = new StringBuilder();
        sb.append("total=").append(total).append(" built=").append(built).append(" refused0A000=").append(refused)
                .append(" pgError=").append(pgErrors).append(" failed=").append(failures.size()).append("\n\nREFUSED\n");
        refusals.forEach(r -> sb.append(r).append("\n"));
        sb.append("\nFAILED\n");
        failures.forEach(r -> sb.append(r).append("\n"));
        Files.writeString(report, sb.toString());
        Assertions.assertTrue(failures.isEmpty(), failures.size() + " of " + total + " failed; see " + report);
    }
}
