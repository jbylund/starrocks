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

import com.starrocks.pg.api.PgType;
import com.starrocks.pg.api.PgTypes;

/** PG's display names for types, as {@code format_type} prints them. */
final class PgFormat {
    private PgFormat() {
    }

    /** {@code format_type(oid, typmod)} for one known type OID; the typmod rules of PG 14. */
    static String formatType(int oid, int typmod) {
        if (oid == 0) {
            return "-";
        }
        PgType t = PgTypes.byOid(oid);
        if (t == null) {
            return "???";
        }
        int elem = PgTypes.elementOid(oid);
        if (elem != 0) {
            return formatType(elem, -1) + "[]";
        }
        String base = baseName(t);
        switch (t.name()) {
            case "varchar":
                return typmod > 4 ? base + "(" + (typmod - 4) + ")" : base;
            case "bpchar":
                return typmod > 4 ? base + "(" + (typmod - 4) + ")" : "bpchar";
            case "numeric":
                if (typmod >= 4) {
                    int m = typmod - 4;
                    return base + "(" + (m >> 16) + "," + (m & 0xffff) + ")";
                }
                return base;
            default:
                return base;
        }
    }

    /** The name without a modifier: {@code integer}, {@code character varying}, {@code "char"}. */
    static String baseName(PgType t) {
        switch (t.name()) {
            case "bool":
                return "boolean";
            case "int2":
                return "smallint";
            case "int4":
                return "integer";
            case "int8":
                return "bigint";
            case "float4":
                return "real";
            case "float8":
                return "double precision";
            case "varchar":
                return "character varying";
            case "bpchar":
                return "character";
            case "timestamp":
                return "timestamp without time zone";
            case "timestamptz":
                return "timestamp with time zone";
            case "time":
                return "time without time zone";
            case "char":
                return "\"char\"";
            default:
                return t.name();
        }
    }

    /** {@code information_schema.columns.data_type} for a PG type. */
    static String informationSchemaType(PgType t) {
        return t.name().equals("char") ? "\"char\"" : baseName(t);
    }

    /** Name a type has in a relation-name context ({@code regtype} output): same as format_type without modifier. */
    static String regtypeName(int oid) {
        return formatType(oid, -1);
    }

    /** Type input names accepted by {@code regtype} and SQL, mapped to the pg_type name. */
    static PgType parseTypeName(String raw) {
        String n = raw.trim().toLowerCase(java.util.Locale.ROOT);
        if (n.startsWith("pg_catalog.")) {
            n = n.substring("pg_catalog.".length());
        }
        if (n.length() > 1 && n.startsWith("\"") && n.endsWith("\"")) {
            n = n.substring(1, n.length() - 1);
        }
        if (n.endsWith("[]")) {
            PgType elem = parseTypeName(n.substring(0, n.length() - 2));
            return elem == null ? null : PgTypes.byOid(elem.arrayOid());
        }
        int paren = n.indexOf('(');
        if (paren > 0) {
            n = n.substring(0, paren).trim();
        }
        switch (n) {
            case "boolean":
                return PgTypes.BOOL;
            case "smallint":
                return PgTypes.INT2;
            case "int":
            case "integer":
                return PgTypes.INT4;
            case "bigint":
                return PgTypes.INT8;
            case "real":
                return PgTypes.FLOAT4;
            case "double precision":
                return PgTypes.FLOAT8;
            case "character varying":
                return PgTypes.VARCHAR;
            case "character":
                return PgTypes.BPCHAR;
            case "decimal":
                return PgTypes.NUMERIC;
            case "timestamp without time zone":
                return PgTypes.TIMESTAMP;
            case "timestamp with time zone":
                return PgTypes.TIMESTAMPTZ;
            case "time without time zone":
                return PgTypes.TIME;
            default:
                return PgTypes.byName(n);
        }
    }
}
