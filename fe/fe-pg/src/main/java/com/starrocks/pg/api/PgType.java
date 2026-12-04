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

/**
 * A PG type as seen on the wire and in {@code pg_type}.
 *
 * <p>Defined by WS1 (contract). Values are produced by WS2's {@link PgTypes}; WS3 reads them for casts and
 * Describe, WS4 for {@code pg_type} rows.
 *
 * @param name     PG type name, for example {@code int4}
 * @param oid      type OID
 * @param len      {@code typlen}: fixed size in bytes, or -1 for variable length
 * @param arrayOid OID of the array type of this type, or 0 when there is none
 * @param category {@code typcategory} letter: N numeric, S string, B boolean, D date/time, A array, U user
 */
public record PgType(String name, int oid, int len, int arrayOid, char category) {
}
