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

import com.starrocks.pg.api.PgCatalogHints;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Definition of one catalog relation: schema, name, typed columns, the way rows are built, and which hint columns
 * narrow the catalog snapshot.
 */
final class RelSpec {
    /** Builds the rows of one relation. */
    interface RowSource {
        void build(Build build, Rows rows);
    }

    /** Column names that, when they carry an equality hint, narrow the tables loaded for the relation. */
    record HintCols(List<String> nsName, List<String> nsOid, List<String> relName, List<String> relOid,
                    boolean indexNames) {
        static final HintCols NONE = new HintCols(List.of(), List.of(), List.of(), List.of(), false);
    }

    final String schema;
    final String name;
    final List<PgCol> cols;
    final Map<String, Integer> index = new HashMap<>();
    final RowSource source;
    final HintCols hintCols;

    RelSpec(String schema, String name, String colSpec, HintCols hintCols, RowSource source) {
        this.schema = schema;
        this.name = name;
        List<PgCol> list = new ArrayList<>();
        for (String token : colSpec.trim().split("\\s+")) {
            int colon = token.indexOf(':');
            PgCol col = PgCol.of(token.substring(0, colon), token.substring(colon + 1));
            index.put(col.name(), list.size());
            list.add(col);
        }
        this.cols = List.copyOf(list);
        this.hintCols = hintCols;
        this.source = source;
    }

    List<String> columnNames() {
        List<String> names = new ArrayList<>();
        for (PgCol c : cols) {
            names.add(c.name());
        }
        return names;
    }

    /** Row accumulator: set columns by name, the rest take their type's default. */
    final class Rows {
        final List<Object[]> data = new ArrayList<>();

        /** {@code add("oid", 5, "relname", "t")}: alternating column names and values. */
        void add(Object... kv) {
            Object[] row = new Object[cols.size()];
            for (int i = 0; i < row.length; i++) {
                row[i] = cols.get(i).defaultValue();
            }
            for (int i = 0; i < kv.length; i += 2) {
                Integer pos = index.get((String) kv[i]);
                if (pos == null) {
                    throw new IllegalArgumentException(name + " has no column " + kv[i]);
                }
                row[pos] = kv[i + 1];
            }
            data.add(row);
        }
    }

    /** Whether a built row satisfies every equality hint on a column of this relation. */
    boolean matches(Object[] row, PgCatalogHints hints) {
        for (Map.Entry<String, Object> e : hints.equalities().entrySet()) {
            Integer pos = index.get(e.getKey().toLowerCase(Locale.ROOT));
            if (pos == null) {
                continue;
            }
            Object v = row[pos];
            if (v == null || !String.valueOf(v).equals(normalize(e.getValue()))) {
                return false;
            }
        }
        return true;
    }

    private static String normalize(Object hint) {
        if (hint instanceof Double d && d == Math.rint(d)) {
            return String.valueOf(d.longValue());
        }
        return String.valueOf(hint);
    }
}
