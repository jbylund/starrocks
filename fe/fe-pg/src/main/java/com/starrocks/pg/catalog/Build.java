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
import com.starrocks.pg.api.PgConfig;
import com.starrocks.pg.api.PgSession;
import com.starrocks.qe.ConnectContext;

import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

/** The inputs of one relation build: the session, its hints, and the lazily loaded catalog snapshot. */
final class Build {
    final PgSession session;
    final ConnectContext ctx;
    final String catalog;
    final PgCatalogHints hints;
    final RelSpec spec;
    private CatalogSnapshot snapshot;

    Build(PgSession session, RelSpec spec, PgCatalogHints hints) {
        this.session = session;
        this.ctx = session.context();
        this.catalog = session.currentCatalog();
        this.hints = hints;
        this.spec = spec;
    }

    int maxRows() {
        return PgConfig.get().getInt(PgConfig.PG_CATALOG_MAX_ROWS);
    }

    /** Whether the snapshot hit the row cap. */
    boolean snapshotTruncated() {
        return snapshot != null && snapshot.truncated;
    }

    /** The tables and databases that can contribute rows, narrowed by the hints. */
    CatalogSnapshot snapshot() {
        if (snapshot == null) {
            snapshot = CatalogSnapshot.build(ctx, catalog, filter(), maxRows());
        }
        return snapshot;
    }

    private CatalogSnapshot.Filter filter() {
        RelSpec.HintCols hc = spec.hintCols;
        Predicate<String> dbName = null;
        Predicate<Integer> nsOid = null;
        Predicate<String> tableName = null;
        Predicate<Integer> relOid = null;
        Optional<Object> v = first(hc.nsName());
        if (v.isPresent()) {
            String name = String.valueOf(v.get());
            dbName = name::equals;
        }
        v = first(hc.nsOid());
        if (v.isPresent()) {
            Integer oid = toOid(v.get());
            nsOid = o -> oid != null && o.equals(oid);
        }
        v = first(hc.relName());
        if (v.isPresent()) {
            String name = String.valueOf(v.get());
            tableName = hc.indexNames() ? t -> t.equals(name) || (t + "_pkey").equals(name) : name::equals;
        }
        v = first(hc.relOid());
        if (v.isPresent()) {
            Integer oid = toOid(v.get());
            relOid = o -> oid != null && o.equals(oid);
        }
        return new CatalogSnapshot.Filter(dbName, nsOid, tableName, relOid);
    }

    private Optional<Object> first(List<String> columns) {
        for (String c : columns) {
            Optional<Object> v = hints.get(c);
            if (v.isPresent()) {
                return v;
            }
        }
        return Optional.empty();
    }

    /** True when a hint proves that no user object can match, for example {@code oid = 1259}. */
    boolean noUserObjects() {
        for (String c : spec.hintCols.relOid()) {
            Optional<Object> v = hints.get(c);
            if (v.isPresent()) {
                Integer oid = toOid(v.get());
                if (oid != null && oid < PgOids.FIRST_USER_OID) {
                    return true;
                }
            }
        }
        return false;
    }

    static Integer toOid(Object hint) {
        try {
            if (hint instanceof Number n) {
                return n.intValue();
            }
            return Integer.parseInt(String.valueOf(hint).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
