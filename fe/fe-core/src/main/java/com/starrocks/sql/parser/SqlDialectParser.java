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

package com.starrocks.sql.parser;

import com.starrocks.qe.SessionVariable;
import com.starrocks.sql.ast.StatementBase;

import java.util.List;

/**
 * A pluggable SQL dialect. Implementations are discovered once through {@link java.util.ServiceLoader}
 * (file {@code META-INF/services/com.starrocks.sql.parser.SqlDialectParser}). When the session variable
 * {@code sql_dialect} names a registered dialect (case-insensitive), {@link SqlParser#parse(String, SessionVariable)}
 * returns the result of {@link #parse(String, SessionVariable)} and does not fall back to the StarRocks parser.
 */
public interface SqlDialectParser {
    /** The value of {@code sql_dialect} this parser handles, for example {@code "postgres"}. */
    String dialect();

    List<StatementBase> parse(String sql, SessionVariable sessionVariable);
}
