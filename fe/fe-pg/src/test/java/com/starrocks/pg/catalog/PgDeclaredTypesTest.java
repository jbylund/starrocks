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

package com.starrocks.pg.catalog;

import com.starrocks.pg.api.PgColumn;
import com.starrocks.pg.api.PgSession;
import com.starrocks.pg.sql.PgStatementDescriberImpl;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.List;

/** Result columns of catalog relations keep the PG type the relation declares, where the encoding allows it. */
public class PgDeclaredTypesTest extends PgCatalogTestBase {
    private static List<PgColumn> describe(String sql) throws Exception {
        PgSession s = rootSession();
        return new PgStatementDescriberImpl().describe(sql, null, s).columns();
    }

    @Test
    public void testTimestamptzColumnKeepsItsDeclaredType() throws Exception {
        List<PgColumn> plain = describe("select r.rolname, r.rolvaliduntil from pg_catalog.pg_roles r");
        Assertions.assertEquals(1184, plain.get(1).type().oid());
        // a reference through a subquery and an alias is still a plain reference
        List<PgColumn> nested = describe("select v from (select rolvaliduntil as v from pg_catalog.pg_roles) t");
        Assertions.assertEquals(1184, nested.get(0).type().oid());
        // a computed value is an ordinary datetime
        List<PgColumn> computed = describe("select rolvaliduntil + interval '1 day' from pg_catalog.pg_roles");
        Assertions.assertEquals(1114, computed.get(0).type().oid());
    }

    @Test
    public void testPgSleepIsDescribedAsVoid() throws Exception {
        List<PgColumn> cols = describe("select pg_sleep(30)");
        Assertions.assertEquals(1, cols.size());
        Assertions.assertEquals(2278, cols.get(0).type().oid());
    }

    @Test
    public void testOrdinaryColumnsAreUnchanged() throws Exception {
        List<PgColumn> cols = describe("select oid, relname, relnatts from pg_catalog.pg_class");
        Assertions.assertEquals(List.of(23, 25, 21), cols.stream().map(c -> c.type().oid()).toList());
    }
}
