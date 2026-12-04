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
package com.starrocks.pg.compat;

import com.starrocks.common.DdlException;
import com.starrocks.common.Pair;
import com.starrocks.pg.api.PgSqlException;
import com.starrocks.qe.ConnectContext;
import com.starrocks.service.ExecuteEnv;
import com.starrocks.sql.ast.SystemVariable;
import com.starrocks.sql.ast.expression.StringLiteral;

import java.util.Optional;

/**
 * Facade over the FE connection registry and session variables. Used by WS2 and WS4.
 */
public final class CompatSessions {
    private CompatSessions() {
    }

    /** Allocates a connection id that is unique on this FE and carries the FE prefix. */
    public static int nextConnectionId() throws Exception {
        return ExecuteEnv.getInstance().getScheduler().getNextConnectionId();
    }

    /**
     * Registers the connection with the FE-wide scheduler, which enforces the connection limits.
     *
     * @return the refusal message, or empty when registered
     */
    public static Optional<String> register(ConnectContext ctx) {
        Pair<Boolean, String> result = ExecuteEnv.getInstance().getScheduler().registerConnection(ctx);
        return result.first ? Optional.empty() : Optional.ofNullable(result.second);
    }

    public static void unregister(ConnectContext ctx) {
        ExecuteEnv.getInstance().getScheduler().unregisterConnection(ctx);
    }

    public static Optional<ConnectContext> getContext(long connectionId) {
        return Optional.ofNullable(ExecuteEnv.getInstance().getScheduler().getContext(connectionId));
    }

    /**
     * Sets a session variable, for example {@code sql_dialect}.
     *
     * @return false when no such variable exists
     * @throws PgSqlException with SQLSTATE 22023 when the value is invalid
     */
    public static boolean modifySystemVariable(ConnectContext ctx, String name, String value) throws PgSqlException {
        try {
            return ctx.modifySystemVariable(new SystemVariable(name, new StringLiteral(value)), true);
        } catch (DdlException e) {
            throw new PgSqlException("22023", e.getMessage(), 0, e);
        }
    }
}
