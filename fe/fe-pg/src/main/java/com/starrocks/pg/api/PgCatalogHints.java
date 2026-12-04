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

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Equality conjuncts of the WHERE clause that apply to one catalog relation, so the provider can build
 * only the matching rows: {@code relname = 't'} becomes {@code {relname -> "t"}}.
 *
 * <p>Immutable. Defined by WS1 (contract). Built by WS3 while building the AST, read by WS4's
 * {@link PgCatalogProvider}. Hints are an optimization only: the provider may ignore them, and the
 * filter stays in the plan.
 *
 * <p>Values are literal Java values: {@code String}, {@code Long}, {@code Boolean} or {@code Double}.
 */
public final class PgCatalogHints {
    private static final PgCatalogHints EMPTY = new PgCatalogHints(Map.of());

    private final Map<String, Object> equalities;

    private PgCatalogHints(Map<String, Object> equalities) {
        this.equalities = equalities;
    }

    public static PgCatalogHints empty() {
        return EMPTY;
    }

    /** Column names are lower-cased. */
    public static PgCatalogHints of(Map<String, ?> equalities) {
        if (equalities.isEmpty()) {
            return EMPTY;
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        equalities.forEach((k, v) -> copy.put(k.toLowerCase(Locale.ROOT), v));
        return new PgCatalogHints(Collections.unmodifiableMap(copy));
    }

    /** Column name to literal value. */
    public Map<String, Object> equalities() {
        return equalities;
    }

    public Optional<Object> get(String column) {
        return Optional.ofNullable(equalities.get(column.toLowerCase(Locale.ROOT)));
    }

    public boolean isEmpty() {
        return equalities.isEmpty();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof PgCatalogHints that && equalities.equals(that.equalities);
    }

    @Override
    public int hashCode() {
        return equalities.hashCode();
    }

    @Override
    public String toString() {
        return "PgCatalogHints" + equalities;
    }
}
