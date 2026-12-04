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

import com.starrocks.pg.sql.ast.PgParsingException;
import com.starrocks.qe.SessionVariable;
import com.starrocks.sql.ast.CreateDbStmt;
import com.starrocks.sql.ast.DropDbStmt;
import com.starrocks.sql.ast.QueryStatement;
import com.starrocks.sql.ast.StatementBase;
import com.starrocks.sql.parser.SqlDialectParser;
import com.starrocks.sql.parser.SqlParser;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.ServiceLoader;
import java.util.stream.StreamSupport;


public class PgDialectParserTest {
    @Test
    public void testRegisteredThroughServiceLoader() {
        boolean found = StreamSupport.stream(ServiceLoader.load(SqlDialectParser.class).spliterator(), false)
                .anyMatch(p -> p instanceof PgDialectParser && "postgres".equals(p.dialect()));
        Assertions.assertTrue(found);
    }

    @BeforeEach
    public void context() {
        PgGoldenTest.ensureContext();
    }

    @Test
    public void testParseDelegatesToStarRocksWithoutRecursion() {
        SessionVariable sv = new SessionVariable();
        sv.setSqlDialect("postgres");
        List<StatementBase> stmts = SqlParser.parse("select 1; select 2", sv);
        Assertions.assertEquals(2, stmts.size());
        Assertions.assertInstanceOf(QueryStatement.class, stmts.get(0));
        // the caller's variables keep the dialect
        Assertions.assertEquals("postgres", sv.getSqlDialect());
    }

    @Test
    public void testStarRocksSessionIsUnaffected() {
        SessionVariable sv = new SessionVariable();
        Assertions.assertInstanceOf(QueryStatement.class, SqlParser.parse("select 1", sv).get(0));
    }

    @Test
    public void testSchemaIsADatabase() {
        SessionVariable sv = new SessionVariable();
        sv.setSqlDialect("postgres");
        CreateDbStmt create = (CreateDbStmt) SqlParser.parse("create schema if not exists s1", sv).get(0);
        Assertions.assertEquals("s1", create.getFullDbName());
        Assertions.assertTrue(create.isSetIfNotExists());
        DropDbStmt drop = (DropDbStmt) SqlParser.parse("drop schema if exists s1 cascade", sv).get(0);
        Assertions.assertEquals("s1", drop.getDbName());
        Assertions.assertTrue(drop.isSetIfExists());
        for (String sql : new String[] {"create schema s authorization joe", "create schema s create table t (a int)"}) {
            PgParsingException e = Assertions.assertThrows(PgParsingException.class, () -> SqlParser.parse(sql, sv));
            Assertions.assertEquals("0A000", e.sqlState());
        }
    }
}
