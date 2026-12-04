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
import com.starrocks.sql.ast.expression.CastExpr;
import com.starrocks.sql.ast.expression.Expr;
import com.starrocks.sql.ast.expression.FunctionCallExpr;
import com.starrocks.type.PrimitiveType;
import com.starrocks.type.ScalarType;
import com.starrocks.type.Type;

/**
 * Result-column types that the StarRocks type alone does not give. A catalog column declared {@code timestamptz} is a
 * DATETIME to the analyzer; its type object is a private instance, so a plain reference to the column (which carries
 * the object along) is described as {@code timestamptz}, while any computed value is a plain DATETIME again. Only types
 * whose text encoding is unchanged are overridden. {@code pg_sleep} (StarRocks {@code sleep}) is described as
 * {@code void}.
 */
public final class PgDeclaredTypes {
    /** The StarRocks type of a column declared {@code timestamptz}; equal to DATETIME, distinct as an object. */
    static final Type TIMESTAMPTZ = new ScalarType(PrimitiveType.DATETIME);

    private PgDeclaredTypes() {
    }

    /** The PG type of a result column: the declared type of a catalog column, void for sleep, else by StarRocks type. */
    public static PgType describe(Expr output) {
        Expr e = output;
        while (e instanceof CastExpr c && c.isImplicit() && !c.getChildren().isEmpty()) {
            e = c.getChild(0);
        }
        if (e instanceof FunctionCallExpr f && "sleep".equals(f.getFunctionName())) {
            return PgTypes.VOID;
        }
        return describe(output.getType());
    }

    /** The PG type for a StarRocks type, honouring the declared-type marker. */
    public static PgType describe(Type type) {
        return type == TIMESTAMPTZ ? PgTypes.TIMESTAMPTZ : PgTypes.forStarRocks(type);
    }
}
