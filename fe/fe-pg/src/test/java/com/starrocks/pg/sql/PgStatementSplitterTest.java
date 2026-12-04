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

import com.starrocks.pg.api.Kind;
import com.starrocks.pg.api.PgServices;
import com.starrocks.pg.api.PgSession;
import com.starrocks.pg.api.PgSqlException;
import com.starrocks.pg.api.PgStatement;
import com.starrocks.pg.api.PgStatementSplitter;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.List;

public class PgStatementSplitterTest {
    private static final PgStatementSplitter SPLITTER = new PgStatementSplitterImpl();
    private static final PgSession SESSION = PgSession.of(null);

    private static List<PgStatement> split(String sql) throws PgSqlException {
        return SPLITTER.split(sql, SESSION);
    }

    private static void check(PgStatement s, String text, Kind kind, String tag, int params) {
        Assertions.assertEquals(text, s.text());
        Assertions.assertEquals(kind, s.kind());
        Assertions.assertEquals(tag, s.tag().name());
        Assertions.assertEquals(params, s.paramCount());
    }

    @Test
    public void testRegisteredInServices() {
        Assertions.assertTrue(PgServices.splitter().orElseThrow() instanceof PgStatementSplitterImpl);
        Assertions.assertTrue(PgServices.describer().isPresent());
    }

    @Test
    public void testMultipleStatementsWithQuotedSemicolonsAndComments() throws Exception {
        List<PgStatement> s = split("select ';' ; /* ; */ select \"a;b\" from t -- ;\n; select $$ ; $$ ;");
        Assertions.assertEquals(3, s.size());
        check(s.get(0), "select ';'", Kind.EXECUTE, "SELECT", 0);
        Assertions.assertEquals("SELECT", s.get(1).tag().name());
        Assertions.assertEquals("select $$ ; $$", s.get(2).text());
    }

    @Test
    public void testTagsAndKinds() throws Exception {
        check(split("insert into t values (1)").get(0), "insert into t values (1)", Kind.EXECUTE, "INSERT", 0);
        Assertions.assertEquals("UPDATE", split("update t set a = 1").get(0).tag().name());
        Assertions.assertEquals("DELETE", split("delete from t").get(0).tag().name());
        Assertions.assertEquals("CREATE TABLE", split("create table t (a int)").get(0).tag().name());
        Assertions.assertEquals("CREATE VIEW", split("create view v as select 1").get(0).tag().name());
        Assertions.assertEquals("DROP TABLE", split("drop table t").get(0).tag().name());
        Assertions.assertEquals("DROP VIEW", split("drop view v").get(0).tag().name());
        Assertions.assertEquals("SELECT", split("create table t as select 1").get(0).tag().name());
        Assertions.assertEquals("EXPLAIN", split("explain select 1").get(0).tag().name());
    }

    @Test
    public void testLocalStatements() throws Exception {
        for (String sql : new String[] {"set extra_float_digits = 3", "reset all", "show server_version",
                "SHOW TRANSACTION ISOLATION LEVEL", "show   transaction_isolation", "begin", "commit",
                "rollback", "start transaction", "end", "discard all", "deallocate all"}) {
            List<PgStatement> s = split(sql);
            Assertions.assertEquals(1, s.size(), sql);
            Assertions.assertEquals(Kind.LOCAL, s.get(0).kind(), sql);
        }
        Assertions.assertEquals("BEGIN", split("begin").get(0).tag().name());
        Assertions.assertEquals("START TRANSACTION", split("start transaction").get(0).tag().name());
        Assertions.assertEquals("SET", split("set a = 1").get(0).tag().name());
    }

    @Test
    public void testSavepointsAndCursorsAreLocal() throws Exception {
        List<String[]> cases = List.of(
                new String[] {"savepoint a", "SAVEPOINT"},
                new String[] {"release a", "RELEASE"},
                new String[] {"release savepoint a", "RELEASE"},
                new String[] {"rollback to a", "ROLLBACK"},
                new String[] {"rollback to savepoint a", "ROLLBACK"},
                new String[] {"declare c cursor for select 1", "DECLARE CURSOR"},
                new String[] {"fetch 2 from c", "FETCH"},
                new String[] {"fetch all in c", "FETCH"},
                new String[] {"move forward 2 in c", "MOVE"},
                new String[] {"close c", "CLOSE CURSOR"},
                new String[] {"close all", "CLOSE CURSOR"});
        for (String[] c : cases) {
            List<PgStatement> s = split(c[0]);
            Assertions.assertEquals(1, s.size(), c[0]);
            Assertions.assertEquals(Kind.LOCAL, s.get(0).kind(), c[0]);
            Assertions.assertEquals(c[1], s.get(0).tag().name(), c[0]);
        }
    }

    @Test
    public void testNotSupportedStatements() {
        for (String sql : new String[] {"listen c", "notify c", "copy t from stdin", "unlisten c"}) {
            PgSqlException e = Assertions.assertThrows(PgSqlException.class, () -> split(sql), sql);
            Assertions.assertEquals("0A000", e.sqlState(), sql);
        }
    }

    @Test
    public void testSyntaxErrorIs42601WithPosition() {
        PgSqlException e = Assertions.assertThrows(PgSqlException.class, () -> split("select 1; selec 2"));
        Assertions.assertEquals("42601", e.sqlState());
        Assertions.assertTrue(e.position().isPresent());
    }

    @Test
    public void testParameterCount() throws Exception {
        Assertions.assertEquals(3, split("select * from t where a = $1 and b = $3 and c = '$9'").get(0).paramCount());
        Assertions.assertEquals(0, split("select '$1'").get(0).paramCount());
    }

    @Test
    public void testEmptyInput() throws Exception {
        Assertions.assertEquals(0, split("  ;; -- nothing\n").size());
    }
}
