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

import com.starrocks.type.Type;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The single source of type OIDs.
 *
 * <p>Contract defined by WS1; WS2 owns and fills in the table (it replaces the body of this class).
 * Called by WS3 and WS4. For now {@link #byOid(int)} knows a minimal set of common types and
 * {@link #forStarRocks(Type)} is unsupported.
 */
public final class PgTypes {
    private static final List<PgType> MINIMAL = List.of(
            new PgType("bool", 16, 1, 1000, 'B'),
            new PgType("bytea", 17, -1, 1001, 'U'),
            new PgType("int8", 20, 8, 1016, 'N'),
            new PgType("int2", 21, 2, 1005, 'N'),
            new PgType("int4", 23, 4, 1007, 'N'),
            new PgType("text", 25, -1, 1009, 'S'),
            new PgType("oid", 26, 4, 1028, 'N'),
            new PgType("json", 114, -1, 199, 'U'),
            new PgType("float4", 700, 4, 1021, 'N'),
            new PgType("float8", 701, 8, 1022, 'N'),
            new PgType("unknown", 705, -2, 0, 'X'),
            new PgType("varchar", 1043, -1, 1015, 'S'),
            new PgType("date", 1082, 4, 1182, 'D'),
            new PgType("timestamp", 1114, 8, 1115, 'D'),
            new PgType("numeric", 1700, -1, 1231, 'N'));
    private static final Map<Integer, PgType> BY_OID =
            MINIMAL.stream().collect(Collectors.toUnmodifiableMap(PgType::oid, Function.identity()));

    private PgTypes() {
    }

    /** The PG type a StarRocks column type is sent as. WS2 implements; unsupported until then. */
    public static PgType forStarRocks(Type type) {
        throw new UnsupportedOperationException("PgTypes.forStarRocks is implemented by WS2");
    }

    /** The type with this OID, or {@code null} when unknown. */
    public static PgType byOid(int oid) {
        return BY_OID.get(oid);
    }
}
