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

import com.starrocks.sql.ast.QualifiedName;
import com.starrocks.sql.ast.Relation;
import com.starrocks.sql.ast.expression.Expr;

import java.util.List;
import java.util.Optional;

/**
 * Resolves {@code pg_catalog} objects while the PG dialect builds the AST.
 *
 * <p>Implemented by WS4. Called by WS3 on the PG FE and on the leader for forwarded statements.
 */
public interface PgCatalogProvider {
    /** {@code pg_catalog.*} and PG {@code information_schema} relations, as a ValuesRelation, or empty. */
    Optional<Relation> resolveRelation(QualifiedName name, PgSession session, PgCatalogHints hints);

    /** Session functions such as {@code version()} and {@code current_setting(..)}, or empty. */
    Optional<Expr> resolveFunction(String name, List<Expr> args, PgSession session);

    /**
     * Set-returning catalog functions used in {@code FROM}, such as {@code pg_get_keywords()} or
     * {@code pg_partition_ancestors('16387')}, as a ValuesRelation, or empty. WS3 calls it for every function call in
     * {@code FROM} (name lower-cased, {@code pg_catalog.} stripped) before trying StarRocks table functions. Arguments
     * are the built expressions; implementations may require them to be constants.
     */
    default Optional<Relation> resolveTableFunction(String name, List<Expr> args, PgSession session) {
        return Optional.empty();
    }
}
