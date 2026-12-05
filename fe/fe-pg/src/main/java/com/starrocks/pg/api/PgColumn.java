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
 * One result column for RowDescription.
 *
 * @param name     column label
 * @param type     PG type, from {@link PgTypes}
 * @param typmod   type modifier, or {@link PgTypes#NO_TYPMOD}
 * @param tableOid OID of the source table, or 0
 * @param attnum   column number in the source table, or 0
 */
public record PgColumn(String name, PgType type, int typmod, int tableOid, short attnum) {
    public static PgColumn of(String name, PgType type) {
        return new PgColumn(name, type, PgTypes.NO_TYPMOD, 0, (short) 0);
    }
}
