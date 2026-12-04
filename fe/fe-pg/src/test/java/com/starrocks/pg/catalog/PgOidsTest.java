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

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

public class PgOidsTest {
    @Test
    public void testHashIsStableAcrossJvmsAndRestarts() {
        // Fixed expectations: the value is a pure function of the name (FNV-1a), never of the JVM or the process.
        Assertions.assertEquals(587395232, PgOids.table("hive", "db", "tbl", 42));
        Assertions.assertEquals(1057779924, PgOids.database("hive", "sales", 7));
        Assertions.assertEquals(1911380293, PgOids.role("alice"));
        Assertions.assertEquals(464925097, PgOids.catalog("hive"));
        Assertions.assertEquals(47822666, PgOids.rowType("hive", "db", "tbl"));
        Assertions.assertEquals(PgOids.table("hive", "db", "tbl", 1), PgOids.table("hive", "db", "tbl", 2));
    }

    @Test
    public void testInternalCatalogUsesStarRocksIdPlus16384() {
        Assertions.assertEquals(16384 + 10001, PgOids.table("default_catalog", "db", "t", 10001));
        Assertions.assertEquals(16384 + 5, PgOids.database("default_catalog", "db", 5));
        Assertions.assertEquals(16384 + 5, PgOids.fromStarRocksId(5));
    }

    @Test
    public void testIdsThatDoNotFitFallBackToHash() {
        long tooBig = Integer.MAX_VALUE;     // id + 16384 > 2^31 - 1
        int oid = PgOids.fromStarRocksId(tooBig);
        Assertions.assertTrue(oid >= PgOids.FIRST_USER_OID);
        Assertions.assertEquals(oid, PgOids.fromStarRocksId(tooBig));
        Assertions.assertEquals(Integer.MAX_VALUE, PgOids.fromStarRocksId(Integer.MAX_VALUE - 16384L));
        Assertions.assertTrue(PgOids.fromStarRocksId(-3) >= PgOids.FIRST_USER_OID);
    }

    @Test
    public void testOidsAreWithin31BitsAndAboveBuiltInRange() {
        for (int i = 0; i < 20000; i++) {
            int oid = PgOids.hash("rel:c.d.t" + i);
            Assertions.assertTrue(oid >= PgOids.FIRST_USER_OID && oid < Integer.MAX_VALUE, "oid " + oid);
        }
    }

    @Test
    public void testBuiltInValues() {
        Assertions.assertEquals(11, PgOids.NS_PG_CATALOG);
        Assertions.assertEquals(2200, PgOids.NS_PUBLIC);
        Assertions.assertEquals(1259, PgOids.catalogRelation("pg_class"));
        Assertions.assertEquals(1247, PgOids.catalogRelation("pg_type"));
        Assertions.assertEquals(1249, PgOids.catalogRelation("pg_attribute"));
        Assertions.assertEquals(2615, PgOids.catalogRelation("pg_namespace"));
        Assertions.assertEquals(10, PgOids.role("root"));
        Assertions.assertEquals(-1, PgOids.catalogRelation("no_such_relation"));
        Set<Integer> seen = new HashSet<>(PgOids.catalogRelations().values());
        Assertions.assertEquals(PgOids.catalogRelations().size(), seen.size(), "catalog relation OIDs are unique");
        for (int oid : seen) {
            Assertions.assertTrue(oid < PgOids.FIRST_USER_OID);
        }
    }

    @Test
    public void testCollisionsResolveDeterministically() {
        Set<Integer> used = new HashSet<>();
        int a = PgOids.resolveCollision(100000, used);
        int b = PgOids.resolveCollision(100000, used);
        int c = PgOids.resolveCollision(100000, used);
        Assertions.assertEquals(100000, a);
        Assertions.assertEquals(100001, b);
        Assertions.assertEquals(100002, c);
        Set<Integer> edge = new HashSet<>();
        edge.add(Integer.MAX_VALUE - 1);
        Assertions.assertEquals(PgOids.FIRST_USER_OID, PgOids.resolveCollision(Integer.MAX_VALUE - 1, edge));
    }
}
