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

import com.starrocks.type.ArrayType;
import com.starrocks.type.BooleanType;
import com.starrocks.type.DateType;
import com.starrocks.type.FloatType;
import com.starrocks.type.IntegerType;
import com.starrocks.type.MapType;
import com.starrocks.type.ScalarType;
import com.starrocks.type.StringType;
import com.starrocks.type.TypeFactory;
import com.starrocks.type.VarcharType;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

public class PgTypesTest {
    @Test
    public void testScalarMapping() {
        Assertions.assertEquals(PgTypes.INT2, PgTypes.forStarRocks(IntegerType.TINYINT));
        Assertions.assertEquals(PgTypes.INT4, PgTypes.forStarRocks(IntegerType.INT));
        Assertions.assertEquals(PgTypes.INT8, PgTypes.forStarRocks(IntegerType.BIGINT));
        Assertions.assertEquals(PgTypes.NUMERIC, PgTypes.forStarRocks(IntegerType.LARGEINT));
        Assertions.assertEquals(PgTypes.FLOAT8, PgTypes.forStarRocks(FloatType.DOUBLE));
        Assertions.assertEquals(PgTypes.TIMESTAMP, PgTypes.forStarRocks(DateType.DATETIME));
        Assertions.assertEquals(PgTypes.TEXT, PgTypes.forStarRocks(StringType.STRING));
        Assertions.assertEquals(PgTypes.TEXT, PgTypes.forStarRocks(VarcharType.VARCHAR));
        Assertions.assertEquals(PgTypes.TEXT, PgTypes.forStarRocks(null));
    }

    @Test
    public void testArrayMapping() {
        Assertions.assertEquals(1007, PgTypes.forStarRocks(new ArrayType(IntegerType.INT)).oid());
        Assertions.assertEquals(1016, PgTypes.forStarRocks(new ArrayType(IntegerType.BIGINT)).oid());
        Assertions.assertEquals(1009, PgTypes.forStarRocks(new ArrayType(StringType.STRING)).oid());
        Assertions.assertEquals(1000, PgTypes.forStarRocks(new ArrayType(BooleanType.BOOLEAN)).oid());
        // PG has one array type per element type, whatever the nesting depth.
        Assertions.assertEquals(1007, PgTypes.forStarRocks(new ArrayType(new ArrayType(IntegerType.INT))).oid());
        Assertions.assertEquals(PgTypes.TEXT, PgTypes.forStarRocks(new ArrayType(new MapType(IntegerType.INT,
                StringType.STRING))));
    }

    @Test
    public void testTypmod() {
        ScalarType varchar20 = TypeFactory.createVarcharType(20);
        Assertions.assertEquals(PgTypes.VARCHAR, PgTypes.forStarRocks(varchar20));
        Assertions.assertEquals(24, PgTypes.typmod(varchar20));
        ScalarType dec = TypeFactory.createDecimalV3NarrowestType(10, 2);
        Assertions.assertEquals(PgTypes.NUMERIC, PgTypes.forStarRocks(dec));
        Assertions.assertEquals(((10 << 16) | 2) + 4, PgTypes.typmod(dec));
        Assertions.assertEquals(PgTypes.NO_TYPMOD, PgTypes.typmod(IntegerType.INT));
        Assertions.assertEquals(PgTypes.BPCHAR, PgTypes.forStarRocks(TypeFactory.createCharType(5)));
    }

    @Test
    public void testBuiltins() {
        Assertions.assertEquals("_int4", PgTypes.byOid(1007).name());
        Assertions.assertEquals(23, PgTypes.elementOid(1007));
        Assertions.assertEquals(0, PgTypes.elementOid(23));
        Assertions.assertEquals(PgTypes.TIMESTAMPTZ, PgTypes.byName("TIMESTAMPTZ"));
        Assertions.assertTrue(PgTypes.builtins().size() > 50);
        long distinct = PgTypes.builtins().stream().map(PgType::oid).distinct().count();
        Assertions.assertEquals(PgTypes.builtins().size(), distinct);
    }
}
