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

import com.starrocks.type.ArrayType;
import com.starrocks.type.BooleanType;
import com.starrocks.type.DateType;
import com.starrocks.type.FloatType;
import com.starrocks.type.IntegerType;
import com.starrocks.type.StringType;
import com.starrocks.type.Type;

/**
 * One column of a catalog relation: its name, the PostgreSQL type it has in PG 14 and the StarRocks type it is built
 * with. The StarRocks type is what the analyzer sees: {@code oid} and {@code regproc} are INT, {@code name}, {@code char}
 * and {@code text} are STRING, {@code int2vector}, {@code oidvector} and {@code oid[]} are ARRAY&lt;INT&gt;.
 *
 * @param name   column name
 * @param pgType PostgreSQL type name, for example {@code oid} or {@code text[]}
 * @param type   StarRocks column type
 */
public record PgCol(String name, String pgType, Type type) {
    static PgCol of(String name, String pgType) {
        return new PgCol(name, pgType, starRocksType(pgType));
    }

    static Type starRocksType(String pgType) {
        switch (pgType) {
            case "bool":
                return BooleanType.BOOLEAN;
            case "int2":
                return IntegerType.SMALLINT;
            case "int4":
            case "oid":
            case "regproc":
            case "xid":
                return IntegerType.INT;
            case "int8":
                return IntegerType.BIGINT;
            case "float4":
                return FloatType.FLOAT;
            case "float8":
                return FloatType.DOUBLE;
            case "name":
            case "char":
            case "text":
            case "pg_node_tree":
                return StringType.STRING;
            case "timestamptz":
                return DateType.DATETIME;
            case "int2vector":
            case "oidvector":
            case "oid[]":
            case "int2[]":
                return new ArrayType(IntegerType.INT);
            case "text[]":
            case "aclitem[]":
                return new ArrayType(StringType.STRING);
            default:
                throw new IllegalArgumentException("unknown PG type " + pgType);
        }
    }

    /** The value used for a column that a row does not set: false, 0 or NULL. */
    Object defaultValue() {
        switch (pgType) {
            case "bool":
                return Boolean.FALSE;
            case "int2":
                return 0;
            case "int4":
            case "oid":
            case "regproc":
            case "xid":
                return 0;
            case "int8":
                return 0L;
            case "float4":
            case "float8":
                return 0.0;
            default:
                return null;
        }
    }
}
