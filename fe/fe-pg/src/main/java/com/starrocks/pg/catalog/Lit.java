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

import com.starrocks.sql.ast.expression.ArrayExpr;
import com.starrocks.sql.ast.expression.BoolLiteral;
import com.starrocks.sql.ast.expression.CaseExpr;
import com.starrocks.sql.ast.expression.CaseWhenClause;
import com.starrocks.sql.ast.expression.CastExpr;
import com.starrocks.sql.ast.expression.Expr;
import com.starrocks.sql.ast.expression.FloatLiteral;
import com.starrocks.sql.ast.expression.IntLiteral;
import com.starrocks.sql.ast.expression.LiteralExpr;
import com.starrocks.sql.ast.expression.NullLiteral;
import com.starrocks.sql.ast.expression.StringLiteral;
import com.starrocks.type.ArrayType;
import com.starrocks.type.IntegerType;
import com.starrocks.type.NullType;
import com.starrocks.type.PrimitiveType;
import com.starrocks.type.ScalarType;
import com.starrocks.type.StringType;
import com.starrocks.type.Type;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** Builds typed literal and CASE expressions for catalog rows and catalog functions. */
final class Lit {
    private Lit() {
    }

    /**
     * A literal of exactly the given type, so a pre-typed VALUES relation needs no per-cell casts. NULL becomes a cast
     * of the untyped NULL, which keeps its type through the analyzer.
     */
    static Expr of(Object value, Type type) {
        if (value == null) {
            return new CastExpr(type, NullLiteral.create(NullType.NULL));
        }
        if (type.isArrayType()) {
            Type item = ((ArrayType) type).getItemType();
            List<Expr> items = new ArrayList<>();
            for (Object o : (List<?>) value) {
                items.add(of(o, item));
            }
            return new ArrayExpr(type, items);
        }
        PrimitiveType p = ((ScalarType) type).getPrimitiveType();
        switch (p) {
            case BOOLEAN:
                return new BoolLiteral((Boolean) value);
            case SMALLINT:
            case INT:
            case BIGINT:
                return new IntLiteral(((Number) value).longValue(), type);
            case FLOAT:
            case DOUBLE:
                return new FloatLiteral(((Number) value).doubleValue(), type);
            case DATETIME:
                return new CastExpr(type, new StringLiteral(String.valueOf(value)));
            default:
                StringLiteral literal = new StringLiteral(String.valueOf(value));
                literal.setType(type);
                return literal;
        }
    }

    static Expr str(String s) {
        return of(s, StringType.STRING);
    }

    static Expr bool(boolean b) {
        return new BoolLiteral(b);
    }

    static Expr oid(long v) {
        return new IntLiteral(v, IntegerType.INT);
    }

    /** The integer value of a constant argument, such as {@code 16384} or {@code 16384::oid}; null otherwise. */
    static Long constLong(Expr e) {
        Expr x = unwrap(e);
        if (x instanceof IntLiteral i) {
            return i.getLongValue();
        }
        if (x instanceof StringLiteral s) {
            try {
                return Long.parseLong(s.getValue().trim());
            } catch (NumberFormatException ex) {
                return null;
            }
        }
        return null;
    }

    /** The string value of a constant string argument, or null. */
    static String constString(Expr e) {
        Expr x = unwrap(e);
        return x instanceof StringLiteral s ? s.getValue() : null;
    }

    static Boolean constBool(Expr e) {
        Expr x = unwrap(e);
        return x instanceof BoolLiteral b ? b.getValue() : null;
    }

    static boolean isNull(Expr e) {
        return unwrap(e) instanceof NullLiteral;
    }

    private static Expr unwrap(Expr e) {
        Expr x = e;
        while (x instanceof CastExpr && x.getChildren().size() == 1) {
            x = x.getChild(0);
        }
        return x;
    }

    static boolean isConst(Expr e) {
        return unwrap(e) instanceof LiteralExpr;
    }

    /**
     * {@code CASE key WHEN k1 THEN v1 ... ELSE dflt END}, or the value itself when the key is a constant. NULL keys
     * give NULL, as the PG functions do.
     */
    static Expr lookup(Expr key, Map<Long, ?> table, Type type, Function<Expr, Expr> otherwise) {
        Long k = constLong(key);
        if (k != null) {
            if (table.containsKey(k)) {
                return of(table.get(k), type);
            }
            return otherwise.apply(oid(k));
        }
        if (isNull(key)) {
            return of(null, type);
        }
        if (table.isEmpty()) {
            return otherwise.apply(key.clone());
        }
        List<CaseWhenClause> whens = new ArrayList<>();
        for (Map.Entry<Long, ?> e : table.entrySet()) {
            whens.add(new CaseWhenClause(oid(e.getKey()), of(e.getValue(), type)));
        }
        return new CaseExpr(key.clone(), whens, otherwise.apply(key.clone()));
    }

    static Function<Expr, Expr> nullOf(Type type) {
        return k -> of(null, type);
    }
}
