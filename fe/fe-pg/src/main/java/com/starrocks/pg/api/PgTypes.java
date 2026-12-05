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
import com.starrocks.type.PrimitiveType;
import com.starrocks.type.ScalarType;
import com.starrocks.type.StringType;
import com.starrocks.type.Type;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The single source of type OIDs, for WS2 (RowDescription, Bind, Describe), WS3 (casts) and WS4 ({@code pg_type},
 * {@code pg_attribute}).
 *
 * <p>The OIDs are PostgreSQL's built-in values. The StarRocks mapping follows the PgTypes table in the WS2 design
 * doc. Owned by the coordinator (contract type); propose changes through the working agreement.
 */
public final class PgTypes {
    /** {@code typmod} value meaning "no modifier". */
    public static final int NO_TYPMOD = -1;

    public static final PgType BOOL = new PgType("bool", 16, 1, 1000, 'B');
    public static final PgType BYTEA = new PgType("bytea", 17, -1, 1001, 'U');
    public static final PgType CHAR = new PgType("char", 18, 1, 1002, 'Z');
    public static final PgType NAME = new PgType("name", 19, 64, 1003, 'S');
    public static final PgType INT8 = new PgType("int8", 20, 8, 1016, 'N');
    public static final PgType INT2 = new PgType("int2", 21, 2, 1005, 'N');
    public static final PgType INT2VECTOR = new PgType("int2vector", 22, -1, 1006, 'A');
    public static final PgType INT4 = new PgType("int4", 23, 4, 1007, 'N');
    public static final PgType REGPROC = new PgType("regproc", 24, 4, 1008, 'N');
    public static final PgType TEXT = new PgType("text", 25, -1, 1009, 'S');
    public static final PgType OID = new PgType("oid", 26, 4, 1028, 'N');
    public static final PgType XID = new PgType("xid", 28, 4, 1011, 'U');
    public static final PgType OIDVECTOR = new PgType("oidvector", 30, -1, 1013, 'A');
    public static final PgType JSON = new PgType("json", 114, -1, 199, 'U');
    public static final PgType FLOAT4 = new PgType("float4", 700, 4, 1021, 'N');
    public static final PgType FLOAT8 = new PgType("float8", 701, 8, 1022, 'N');
    public static final PgType UNKNOWN = new PgType("unknown", 705, -2, 0, 'X');
    public static final PgType BPCHAR = new PgType("bpchar", 1042, -1, 1014, 'S');
    public static final PgType VARCHAR = new PgType("varchar", 1043, -1, 1015, 'S');
    public static final PgType DATE = new PgType("date", 1082, 4, 1182, 'D');
    public static final PgType TIME = new PgType("time", 1083, 8, 1183, 'D');
    public static final PgType TIMESTAMP = new PgType("timestamp", 1114, 8, 1115, 'D');
    public static final PgType TIMESTAMPTZ = new PgType("timestamptz", 1184, 8, 1185, 'D');
    public static final PgType INTERVAL = new PgType("interval", 1186, 16, 1187, 'T');
    public static final PgType NUMERIC = new PgType("numeric", 1700, -1, 1231, 'N');
    public static final PgType REGCLASS = new PgType("regclass", 2205, 4, 2210, 'N');
    public static final PgType REGTYPE = new PgType("regtype", 2206, 4, 2211, 'N');
    public static final PgType RECORD = new PgType("record", 2249, -1, 2287, 'P');
    public static final PgType VOID = new PgType("void", 2278, 4, 0, 'P');
    public static final PgType UUID = new PgType("uuid", 2950, 16, 2951, 'U');
    public static final PgType JSONB = new PgType("jsonb", 3802, -1, 3807, 'U');

    private static final List<PgType> BASE = List.of(BOOL, BYTEA, CHAR, NAME, INT8, INT2, INT2VECTOR, INT4, REGPROC,
            TEXT, OID, XID, OIDVECTOR, JSON, FLOAT4, FLOAT8, UNKNOWN, BPCHAR, VARCHAR, DATE, TIME, TIMESTAMP,
            TIMESTAMPTZ, INTERVAL, NUMERIC, REGCLASS, REGTYPE, RECORD, VOID, UUID, JSONB);

    private static final List<PgType> BUILTINS;
    private static final Map<Integer, PgType> BY_OID = new HashMap<>();
    private static final Map<String, PgType> BY_NAME = new HashMap<>();
    /** Array type OID to element type OID. */
    private static final Map<Integer, Integer> ELEMENT_OF = new HashMap<>();

    static {
        List<PgType> all = new ArrayList<>(BASE);
        for (PgType base : BASE) {
            if (base.arrayOid() != 0 && base.category() != 'A') {
                all.add(new PgType("_" + base.name(), base.arrayOid(), -1, 0, 'A'));
                ELEMENT_OF.put(base.arrayOid(), base.oid());
            }
        }
        for (PgType t : all) {
            BY_OID.put(t.oid(), t);
            BY_NAME.put(t.name(), t);
        }
        BUILTINS = Collections.unmodifiableList(all);
    }

    private PgTypes() {
    }

    /** Every built-in type fe-pg knows, including the {@code _name} array types: the {@code pg_type} rows. */
    public static List<PgType> builtins() {
        return BUILTINS;
    }

    /** The type with this OID, or {@code null} when unknown. */
    public static PgType byOid(int oid) {
        return BY_OID.get(oid);
    }

    /** The type with this {@code typname} (for example {@code int4} or {@code _text}), or {@code null}. */
    public static PgType byName(String typname) {
        return typname == null ? null : BY_NAME.get(typname.toLowerCase(Locale.ROOT));
    }

    /** {@code typelem} of an array type: the element type OID, or 0 when {@code oid} is not an array type. */
    public static int elementOid(int oid) {
        return ELEMENT_OF.getOrDefault(oid, 0);
    }

    /** Whether a StarRocks VARCHAR is reported as PG {@code text}: STRING, or a VARCHAR with no or a huge length. */
    private static boolean isTextLike(ScalarType t) {
        int len = t.getLength();
        return len <= 0 || len >= StringType.DEFAULT_STRING_LENGTH;
    }

    /** The PG type a StarRocks column type is sent as. Never {@code null}; unmapped types are {@code text}. */
    public static PgType forStarRocks(Type type) {
        if (type instanceof ArrayType) {
            // A one-dimensional array of a mapped element type is that element's _name array type. PG has one
            // array type per element type whatever the nesting depth, so ARRAY<ARRAY<INT>> is _int4 too.
            Type item = ((ArrayType) type).getItemType();
            while (item instanceof ArrayType) {
                item = ((ArrayType) item).getItemType();
            }
            if (!item.isScalarType()) {
                return TEXT;   // arrays of MAP or STRUCT: sent as text in v1
            }
            PgType array = byName("_" + forStarRocks(item).name());
            return array != null ? array : TEXT;
        }
        if (type == null || !type.isScalarType()) {
            return TEXT;   // MAP, STRUCT: sent as text in v1
        }
        ScalarType scalar = (ScalarType) type;
        PrimitiveType p = scalar.getPrimitiveType();
        switch (p) {
            case BOOLEAN:
                return BOOL;
            case TINYINT:
            case SMALLINT:
                return INT2;
            case INT:
                return INT4;
            case BIGINT:
                return INT8;
            case LARGEINT:
            case DECIMALV2:
            case DECIMAL32:
            case DECIMAL64:
            case DECIMAL128:
            case DECIMAL256:
                return NUMERIC;
            case FLOAT:
                return FLOAT4;
            case DOUBLE:
                return FLOAT8;
            case CHAR:
                return BPCHAR;
            case VARCHAR:
                return isTextLike(scalar) ? TEXT : VARCHAR;
            case DATE:
                return DATE;
            case DATETIME:
                return TIMESTAMP;
            case TIME:
                return TIME;
            case JSON:
                return JSON;
            case BINARY:
            case VARBINARY:
                return BYTEA;
            default:
                return TEXT;
        }
    }

    /**
     * The {@code atttypmod} / RowDescription type modifier for a StarRocks type, as PostgreSQL encodes it:
     * {@code ((p << 16) | s) + 4} for numeric, {@code n + 4} for bpchar and varchar, otherwise {@link #NO_TYPMOD}.
     */
    public static int typmod(Type type) {
        if (type == null || !type.isScalarType()) {
            return NO_TYPMOD;
        }
        ScalarType scalar = (ScalarType) type;
        PgType pg = forStarRocks(type);
        if (pg == NUMERIC && scalar.getPrimitiveType() != PrimitiveType.LARGEINT) {
            int p = scalar.getScalarPrecision();
            int s = scalar.getScalarScale();
            return p > 0 && s >= 0 ? ((p << 16) | s) + 4 : NO_TYPMOD;
        }
        if (pg == BPCHAR || pg == VARCHAR) {
            int n = scalar.getLength();
            return n > 0 ? n + 4 : NO_TYPMOD;
        }
        return NO_TYPMOD;
    }
}
