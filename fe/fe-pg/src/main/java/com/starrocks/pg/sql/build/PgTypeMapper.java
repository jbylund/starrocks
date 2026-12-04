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

package com.starrocks.pg.sql.build;

import com.starrocks.pg.sql.proto.PgQuery;
import com.starrocks.type.ArrayType;
import com.starrocks.type.BooleanType;
import com.starrocks.type.CharType;
import com.starrocks.type.DateType;
import com.starrocks.type.FloatType;
import com.starrocks.type.IntegerType;
import com.starrocks.type.JsonType;
import com.starrocks.type.StringType;
import com.starrocks.type.Type;
import com.starrocks.type.TypeFactory;
import com.starrocks.type.VarbinaryType;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Maps PG type names to StarRocks types. The table is in the WS3 design doc, under "Types and literals".
 */
final class PgTypeMapper {
    /** {@code numeric} with no precision: the documented default. */
    static final int DEFAULT_NUMERIC_PRECISION = 38;
    static final int DEFAULT_NUMERIC_SCALE = 9;

    /** Types that name a catalog object by OID; a cast to one of them goes to the catalog provider. */
    private static final Set<String> REG_TYPES = Set.of("regclass", "regtype", "regproc", "regprocedure",
            "regnamespace", "regoper", "regoperator", "regrole", "regconfig", "regdictionary", "regcollation");

    private PgTypeMapper() {
    }

    /** The unqualified lower-case type name, {@code int4} for {@code pg_catalog.int4}. */
    static String name(PgQuery.TypeName typeName) {
        List<PgQuery.Node> names = typeName.getNamesList();
        return names.get(names.size() - 1).getString().getSval().toLowerCase(Locale.ROOT);
    }

    static boolean isRegType(String name) {
        return REG_TYPES.contains(name);
    }

    static boolean isInterval(PgQuery.TypeName typeName) {
        return name(typeName).equals("interval") && typeName.getArrayBoundsCount() == 0;
    }

    /** The StarRocks type, with array bounds applied. */
    static Type toType(PgQuery.TypeName typeName) {
        if (typeName.getSetof()) {
            throw PgParsingException.unsupported("SETOF types");
        }
        Type element = elementType(typeName);
        Type result = element;
        for (int i = 0; i < typeName.getArrayBoundsCount(); i++) {
            result = new ArrayType(result);
        }
        return result;
    }

    private static int typmod(PgQuery.TypeName typeName, int index, int defaultValue) {
        if (typeName.getTypmodsCount() <= index) {
            return defaultValue;
        }
        PgQuery.Node n = typeName.getTypmods(index);
        if (n.getNodeCase() == PgQuery.Node.NodeCase.A_CONST && n.getAConst().hasIval()) {
            return n.getAConst().getIval().getIval();
        }
        throw PgParsingException.unsupported("a type modifier that is not an integer constant");
    }

    private static Type elementType(PgQuery.TypeName typeName) {
        String name = name(typeName);
        switch (name) {
            case "int2":
            case "smallint":
                return IntegerType.SMALLINT;
            case "int4":
            case "int":
            case "integer":
                return IntegerType.INT;
            case "int8":
            case "bigint":
            case "oid":
                return IntegerType.BIGINT;
            case "float4":
            case "real":
                return FloatType.FLOAT;
            case "float8":
            case "double precision":
            case "float":
                return FloatType.DOUBLE;
            case "numeric":
            case "decimal": {
                if (typeName.getTypmodsCount() == 0) {
                    return TypeFactory.createUnifiedDecimalType(DEFAULT_NUMERIC_PRECISION, DEFAULT_NUMERIC_SCALE);
                }
                int precision = typmod(typeName, 0, DEFAULT_NUMERIC_PRECISION);
                int scale = typmod(typeName, 1, 0);
                return TypeFactory.createUnifiedDecimalType(precision, scale);
            }
            case "text":
            case "name":
                return StringType.STRING;
            case "varchar":
            case "character varying": {
                int len = typmod(typeName, 0, -1);
                return len < 0 ? StringType.STRING : TypeFactory.createVarcharType(len);
            }
            case "bpchar":
            case "char":
            case "character": {
                int len = typmod(typeName, 0, 1);
                return TypeFactory.createCharType(len);
            }
            case "bool":
            case "boolean":
                return BooleanType.BOOLEAN;
            case "date":
                return DateType.DATE;
            case "timestamp":
            case "timestamptz":
                // timestamptz loses its offset: it is DATETIME in the session time zone
                return DateType.DATETIME;
            case "time":
            case "timetz":
                return DateType.TIME;
            case "json":
            case "jsonb":
                return JsonType.JSON;
            case "bytea":
                return VarbinaryType.VARBINARY;
            case "int2vector":
                return new ArrayType(IntegerType.SMALLINT);
            case "oidvector":
                return new ArrayType(IntegerType.BIGINT);
            case "uuid":
            case "money":
            case "xml":
            case "bit":
            case "varbit":
            case "inet":
            case "cidr":
            case "macaddr":
            case "serial":
            case "bigserial":
            case "smallserial":
                throw PgParsingException.unsupported("the type " + name);
            default:
                if (REG_TYPES.contains(name)) {
                    return IntegerType.BIGINT;
                }
                if (name.equals("interval")) {
                    throw PgParsingException.unsupported("the type interval as a column or cast target");
                }
                throw PgParsingException.of("42704", "type \"" + name + "\" does not exist");
        }
    }

    /** CHAR with an explicit length is a fixed-width type; kept for callers that build casts by hand. */
    static Type charType(int length) {
        return length <= 0 ? CharType.CHAR : TypeFactory.createCharType(length);
    }
}
