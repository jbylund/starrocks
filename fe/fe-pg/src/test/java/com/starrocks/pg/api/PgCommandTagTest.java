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

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

public class PgCommandTagTest {
    @Test
    public void testRender() {
        Assertions.assertEquals("SELECT 3", PgCommandTag.SELECT.render(3));
        Assertions.assertEquals("INSERT 0 5", PgCommandTag.INSERT.render(5));
        Assertions.assertEquals("UPDATE 2", PgCommandTag.UPDATE.render(2));
        Assertions.assertEquals("DELETE 0", PgCommandTag.DELETE.render(0));
        Assertions.assertEquals("CREATE TABLE", PgCommandTag.CREATE_TABLE.render(7));
        Assertions.assertEquals("DROP TABLE", PgCommandTag.DROP_TABLE.render(0));
        Assertions.assertEquals("CREATE VIEW", PgCommandTag.CREATE_VIEW.render(0));
        Assertions.assertEquals("SET", PgCommandTag.SET.render(0));
        Assertions.assertEquals("SHOW", PgCommandTag.SHOW.render(1));
        Assertions.assertEquals("BEGIN", PgCommandTag.BEGIN.render(0));
        Assertions.assertEquals("COMMIT", PgCommandTag.COMMIT.render(0));
        Assertions.assertEquals("ROLLBACK", PgCommandTag.ROLLBACK.render(0));
        Assertions.assertEquals("DISCARD ALL", PgCommandTag.DISCARD_ALL.render(0));
        Assertions.assertEquals("DEALLOCATE", PgCommandTag.DEALLOCATE.render(0));
    }

    @Test
    public void testArbitraryTag() {
        Assertions.assertEquals("CREATE INDEX", PgCommandTag.of("create index").render(4));
        Assertions.assertSame(PgCommandTag.SELECT, PgCommandTag.of("select"));
        Assertions.assertEquals("FETCH 4", PgCommandTag.of("fetch", PgCommandTag.CountStyle.ROWS).render(4));
    }
}
