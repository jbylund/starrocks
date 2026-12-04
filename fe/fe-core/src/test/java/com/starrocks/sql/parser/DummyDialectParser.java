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
package com.starrocks.sql.parser;

import com.starrocks.qe.SessionVariable;
import com.starrocks.sql.ast.StatementBase;

import java.util.List;

/** Registered through src/test/resources/META-INF/services for {@link SqlDialectRegistryTest}. */
public class DummyDialectParser implements SqlDialectParser {
    static final List<StatementBase> RESULT = List.of();
    static volatile String lastSql;
    static volatile SessionVariable lastSessionVariable;

    @Override
    public String dialect() {
        return "dummy_test_dialect";
    }

    @Override
    public List<StatementBase> parse(String sql, SessionVariable sessionVariable) {
        lastSql = sql;
        lastSessionVariable = sessionVariable;
        return RESULT;
    }
}
