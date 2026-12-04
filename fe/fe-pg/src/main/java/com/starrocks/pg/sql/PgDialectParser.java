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
package com.starrocks.pg.sql;

import com.starrocks.pg.compat.CompatSql;
import com.starrocks.qe.SessionVariable;
import com.starrocks.sql.ast.StatementBase;
import com.starrocks.sql.parser.SqlDialectParser;

import java.util.List;

/**
 * The M1 stub of the {@code postgres} dialect: it parses the text with the StarRocks parser. WS3 replaces
 * this class with the real PG parser; the service registration stays.
 */
public final class PgDialectParser implements SqlDialectParser {
    public static final String DIALECT = "postgres";

    @Override
    public String dialect() {
        return DIALECT;
    }

    @Override
    public List<StatementBase> parse(String sql, SessionVariable sessionVariable) {
        return CompatSql.parseStarRocks(sql, sessionVariable);
    }
}
