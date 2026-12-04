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

import com.starrocks.pg.api.Kind;
import com.starrocks.pg.api.PgStatement;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

public class PgSqlScannerTest {
    private final FallbackSplitter splitter = new FallbackSplitter(n -> Set.of("timezone", "datestyle", "server_version",
            "application_name").contains(n.toLowerCase()));

    @Test
    public void splitsOnlyOutsideQuotesCommentsAndDollarQuotes() {
        List<String> parts = PgSqlScanner.splitStatements(
                "select 'a;b'; select \"c;d\"; select $$e;f$$; select $t$g;$$h$t$; -- i;j\n select /* k;l */ 1; ; ");
        Assertions.assertEquals(5, parts.size());
        Assertions.assertEquals("select 'a;b'", parts.get(0));
        Assertions.assertEquals("select $t$g;$$h$t$", parts.get(3));
        Assertions.assertTrue(parts.get(4).endsWith("1"));
    }

    @Test
    public void escapeStringsHonorBackslashButPlainStringsDoNot() {
        Assertions.assertEquals(1, PgSqlScanner.splitStatements("select E'a\\';b'").size());
        Assertions.assertEquals(2, PgSqlScanner.splitStatements("select 'a\\'; select 2").size());
    }

    @Test
    public void nestedBlockCommentsAndEmptyInput() {
        Assertions.assertEquals(1, PgSqlScanner.splitStatements("/* a /* b */ ; */ select 1").size());
        Assertions.assertTrue(PgSqlScanner.splitStatements("  ;; -- nothing\n").isEmpty());
        Assertions.assertTrue(PgSqlScanner.splitStatements("").isEmpty());
    }

    @Test
    public void countsPlaceholders() {
        Assertions.assertEquals(3, PgSqlScanner.countParams("select $3, $1 where a = '$9' and b = $1"));
        Assertions.assertEquals(0, PgSqlScanner.countParams("select 'a', x$1, \"$2\", $$ $3 $$"));
    }

    @Test
    public void classifiesLocalStatements() throws Exception {
        String[][] local = { {"SET application_name = 'x'", "SET"}, {"set time zone 'UTC'", "SET"}, {"RESET ALL", "RESET"},
                {"BEGIN", "BEGIN"}, {"begin transaction", "BEGIN"}, {"START TRANSACTION", "START TRANSACTION"},
                {"COMMIT", "COMMIT"}, {"END", "COMMIT"}, {"ROLLBACK", "ROLLBACK"}, {"ABORT", "ROLLBACK"},
                {"DISCARD ALL", "DISCARD ALL"}, {"DEALLOCATE p1", "DEALLOCATE"}, {"DEALLOCATE ALL", "DEALLOCATE ALL"},
                {"SHOW server_version", "SHOW"}, {"SHOW TimeZone", "SHOW"}, {"show all", "SHOW"},
                {"SHOW TIME ZONE", "SHOW"}};
        for (String[] c : local) {
            PgStatement s = splitter.split(c[0], null).get(0);
            Assertions.assertEquals(Kind.LOCAL, s.kind(), c[0]);
            Assertions.assertEquals(c[1], s.tag().name(), c[0]);
        }
    }

    @Test
    public void showOfStarRocksObjectsIsExecuted() throws Exception {
        for (String sql : new String[] {"SHOW TABLES", "SHOW DATABASES", "show create table t", "SHOW tables FROM db",
                "SHOW not_a_setting"}) {
            PgStatement s = splitter.split(sql, null).get(0);
            Assertions.assertEquals(Kind.EXECUTE, s.kind(), sql);
            Assertions.assertEquals("SHOW", s.tag().name(), sql);
        }
    }

    @Test
    public void commandTagsForExecutedStatements() throws Exception {
        String[][] cases = { {"select 1", "SELECT 3"}, {"with x as (select 1) select * from x", "SELECT 3"},
                {"values (1)", "SELECT 3"}, {"insert into t values (1)", "INSERT 0 3"}, {"UPDATE t SET a=1", "UPDATE 3"},
                {"delete from t", "DELETE 3"}, {"create table t (a int)", "CREATE TABLE"},
                {"CREATE OR REPLACE VIEW v AS select 1", "CREATE VIEW"},
                {"create materialized view m as select 1", "CREATE MATERIALIZED VIEW"},
                {"drop table if exists t", "DROP TABLE"}, {"alter table t add column b int", "ALTER TABLE"},
                {"create temp table t (a int)", "CREATE TABLE"}, {"truncate t", "TRUNCATE TABLE"},
                {"explain select 1", "EXPLAIN"}, {"use db1", "USE"}};
        for (String[] c : cases) {
            PgStatement s = splitter.split(c[0], null).get(0);
            Assertions.assertEquals(Kind.EXECUTE, s.kind(), c[0]);
            Assertions.assertEquals(c[1], s.tag().render(3), c[0]);
        }
    }

    @Test
    public void paramCountAndMultipleStatements() throws Exception {
        List<PgStatement> two = splitter.split("select $1; set application_name = 'a'; select $2, $1", null);
        Assertions.assertEquals(3, two.size());
        Assertions.assertEquals(1, two.get(0).paramCount());
        Assertions.assertEquals(Kind.LOCAL, two.get(1).kind());
        Assertions.assertEquals(2, two.get(2).paramCount());
    }

    @Test
    public void leadingCommentsDoNotHideTheKeyword() throws Exception {
        PgStatement s = splitter.split("/* hint */ -- more\n  set application_name = 'x'", null).get(0);
        Assertions.assertEquals(Kind.LOCAL, s.kind());
    }
}
