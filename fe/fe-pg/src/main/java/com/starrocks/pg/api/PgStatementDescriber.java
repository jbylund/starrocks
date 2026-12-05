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
 * WS3 provides (registered through {@code META-INF/services}), WS2 calls on Describe. Parses the statement afresh
 * with the PG dialect, infers {@code $n} types, and analyzes a copy to get result column types. The analyzed AST is
 * never executed.
 */
public interface PgStatementDescriber {
    /**
     * @param pgSql           the statement text, with {@code $n} placeholders
     * @param declaredTypes   parameter type OIDs from the Parse message (0 = unspecified); may be shorter than the
     *                        parameter count
     */
    PgDescription describe(String pgSql, int[] declaredTypes, PgSession session) throws PgSqlException;
}
