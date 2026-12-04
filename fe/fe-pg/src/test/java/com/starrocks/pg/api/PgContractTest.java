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
package com.starrocks.pg.api;

import com.starrocks.qe.ConnectContext;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.Map;

public class PgContractTest {
    @Test
    public void testSqlException() {
        PgSqlException e = new PgSqlException("42601", "syntax error", 8);
        Assertions.assertEquals("42601", e.sqlState());
        Assertions.assertEquals(8, e.position().getAsInt());
        Assertions.assertTrue(new PgSqlException("0A000", "nope").position().isEmpty());
    }

    @Test
    public void testHints() {
        PgCatalogHints hints = PgCatalogHints.of(Map.of("RelName", "t"));
        Assertions.assertEquals("t", hints.get("relname").orElseThrow());
        Assertions.assertTrue(hints.get("oid").isEmpty());
        Assertions.assertTrue(PgCatalogHints.empty().isEmpty());
        Assertions.assertThrows(UnsupportedOperationException.class, () -> hints.equalities().put("a", 1));
    }

    @Test
    public void testTypes() {
        Assertions.assertEquals("int4", PgTypes.byOid(23).name());
        Assertions.assertNull(PgTypes.byOid(-5));
    }

    @Test
    public void testSessionView() {
        ConnectContext ctx = new ConnectContext();
        ctx.setCurrentCatalog("default_catalog");
        ctx.setDatabase("db1");
        PgSession session = PgSession.of(ctx);
        Assertions.assertSame(ctx, session.context());
        Assertions.assertEquals("default_catalog", session.currentCatalog());
        Assertions.assertEquals("db1", session.currentSchema());
        Assertions.assertTrue(session.setting("TimeZone").isEmpty());
    }
}
