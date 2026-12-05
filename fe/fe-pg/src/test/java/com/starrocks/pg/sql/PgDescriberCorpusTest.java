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
import com.starrocks.pg.api.PgDescription;
import com.starrocks.pg.api.PgSession;
import com.starrocks.qe.ConnectContext;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** The extended protocol describes a statement with its {@code $n} parameters still in the text. */
public class PgDescriberCorpusTest {
    @Test
    public void testSqlAlchemyDomainQueriesDescribeWithParameters() throws Exception {
        PgGoldenTest.ensureContext();
        List<String> failures = new ArrayList<>();
        try (InputStream in = getClass().getResourceAsStream("/pg-corpus/sqlalchemy.jsonl")) {
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                JsonObject o = JsonParser.parseString(line).getAsJsonObject();
                String sql = o.get("sql").getAsString();
                if (!sql.contains("contypid") || !sql.contains("$")) {
                    continue;
                }
                try {
                    PgDescription d = new PgStatementDescriberImpl().describe(sql, null, PgSession.of(ConnectContext.get()));
                    Assertions.assertNotNull(d);
                } catch (Exception e) {
                    String m = String.valueOf(e.getMessage());
                    if (m.contains("Unknown database") || m.contains("No database selected")) {
                        continue;   // no tables in a unit test
                    }
                    failures.add(o.get("id").getAsString() + " " + e);
                }
            }
        }
        Assertions.assertTrue(failures.isEmpty(), failures.toString());
    }
}
