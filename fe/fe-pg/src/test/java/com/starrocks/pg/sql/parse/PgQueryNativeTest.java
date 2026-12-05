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

package com.starrocks.pg.sql.parse;

import com.starrocks.pg.api.PgSqlException;
import com.starrocks.pg.sql.proto.PgQuery;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

public class PgQueryNativeTest {
    private static final String TPCH_Q1 = "select l_returnflag, l_linestatus, sum(l_quantity) as sum_qty,\n"
            + "  sum(l_extendedprice * (1 - l_discount) * (1 + l_tax)) as sum_charge, avg(l_discount) as avg_disc,\n"
            + "  count(*) as count_order\n"
            + "from lineitem\n"
            + "where l_shipdate <= date '1998-12-01' - interval '90' day\n"
            + "group by l_returnflag, l_linestatus\n"
            + "order by l_returnflag, l_linestatus";

    @Test
    public void testLibraryLoadsOnThisPlatform() {
        Assertions.assertTrue(PgQueryNative.isAvailable(), String.valueOf(PgQueryNative.loadFailure()));
    }

    @Test
    public void testParseSelectOne() throws Exception {
        PgQuery.ParseResult r = PgQueryNative.parse("select 1".getBytes(StandardCharsets.UTF_8));
        Assertions.assertEquals(1, r.getStmtsCount());
        Assertions.assertEquals(PgQuery.Node.NodeCase.SELECT_STMT, r.getStmts(0).getStmt().getNodeCase());
    }

    @Test
    public void testParseTpchQuery() throws Exception {
        PgQuery.ParseResult r = PgQueryNative.parse(TPCH_Q1.getBytes(StandardCharsets.UTF_8));
        PgQuery.SelectStmt select = r.getStmts(0).getStmt().getSelectStmt();
        Assertions.assertEquals(6, select.getTargetListCount());
        Assertions.assertEquals(2, select.getGroupClauseCount());
        Assertions.assertEquals(2, select.getSortClauseCount());
    }

    @Test
    public void testSyntaxErrorHasPgMessageAndCursor() {
        PgSqlException e = Assertions.assertThrows(PgSqlException.class, () -> PgParser.parse("select 1 form t"));
        Assertions.assertEquals("42601", e.sqlState());
        Assertions.assertEquals("syntax error at or near \"t\"", e.getMessage());
        Assertions.assertEquals(15, e.position().getAsInt());
    }

    @Test
    public void testCursorPositionCountsCharactersNotBytes() {
        // the multi-byte literal precedes the error, so a byte offset would be larger than the character offset
        PgSqlException e = Assertions.assertThrows(PgSqlException.class,
                () -> PgParser.parse("select 'ñandú' form t"));
        Assertions.assertEquals(21, e.position().getAsInt());
    }

    @Test
    public void testDeeplyNestedUnionDoesNotHitProtobufDefaultRecursionLimit() throws Exception {
        StringBuilder sql = new StringBuilder("select 1");
        for (int i = 0; i < 300; i++) {
            sql.append(" union all select ").append(i);
        }
        List<PgParser.Statement> statements = PgParser.parse(sql.toString());
        Assertions.assertEquals(1, statements.size());
    }

    @Test
    public void testSlicesWithMultiByteText() throws Exception {
        List<PgParser.Statement> statements = PgParser.parse("select 'é' ; select 2 ;; /* c */ select 'ü'");
        Assertions.assertEquals(3, statements.size());
        Assertions.assertEquals("select 'é'", statements.get(0).text());
        Assertions.assertEquals("select 2", statements.get(1).text());
        Assertions.assertEquals("select 'ü'", statements.get(2).text());
    }
}
