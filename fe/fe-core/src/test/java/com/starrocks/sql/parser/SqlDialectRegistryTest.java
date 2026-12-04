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
package com.starrocks.sql.parser;

import com.starrocks.qe.SessionVariable;
import com.starrocks.sql.ast.QueryStatement;
import com.starrocks.sql.ast.StatementBase;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.List;

public class SqlDialectRegistryTest {

    @Test
    public void testRegisteredDialectIsDispatchedCaseInsensitively() {
        SessionVariable sv = new SessionVariable();
        sv.setSqlDialect("Dummy_Test_Dialect");
        List<StatementBase> result = SqlParser.parse("this is not valid StarRocks SQL", sv);
        Assertions.assertSame(DummyDialectParser.RESULT, result);
        Assertions.assertEquals("this is not valid StarRocks SQL", DummyDialectParser.lastSql);
        Assertions.assertSame(sv, DummyDialectParser.lastSessionVariable);
    }

    @Test
    public void testUnregisteredDialectsFallThrough() {
        SessionVariable sv = new SessionVariable();
        Assertions.assertEquals("StarRocks", sv.getSqlDialect());
        Assertions.assertInstanceOf(QueryStatement.class, SqlParser.parse("select 1", sv).get(0));
        sv.setSqlDialect("trino");
        Assertions.assertInstanceOf(QueryStatement.class, SqlParser.parse("select 1", sv).get(0));
        sv.setSqlDialect("no_such_dialect");
        Assertions.assertInstanceOf(QueryStatement.class, SqlParser.parse("select 1", sv).get(0));
    }
}
