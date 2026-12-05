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
import com.starrocks.pg.api.PgCatalogProvider;
import com.starrocks.pg.api.PgConfig;
import com.starrocks.pg.api.PgSession;
import com.starrocks.pg.compat.CompatWs4Metrics;
import com.starrocks.sql.ast.QualifiedName;
import com.starrocks.sql.ast.Relation;
import com.starrocks.sql.ast.ValuesRelation;
import com.starrocks.sql.ast.expression.Expr;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * WS4's {@link PgCatalogProvider}: {@code pg_catalog} and PG {@code information_schema} relations as typed
 * {@link ValuesRelation}s built from live metadata, and the catalog functions of {@link PgFunctions}.
 *
 * <p>Row lists are cached per live session for {@code pg_catalog_cache_ttl_ms}; a read-only session (a statement
 * forwarded to the leader) always builds fresh rows. A relation with more rows than {@code pg_catalog_max_rows} is
 * truncated, logged and counted in {@code pg_catalog_truncations_total}.
 */
public final class PgCatalogProviderImpl implements PgCatalogProvider {
    private static final Logger LOG = LogManager.getLogger(PgCatalogProviderImpl.class);
    static final String TRUNCATIONS_METRIC = "pg_catalog_truncations_total";
    private static final int MAX_CACHED_PER_SESSION = 64;

    private static final AtomicLong TRUNCATIONS = new AtomicLong();
    private static CompatWs4Metrics truncationMetric;

    private record Cached(long builtAtMs, List<Object[]> rows) {
    }

    private final Map<PgSession, Map<String, Cached>> cache = Collections.synchronizedMap(new WeakHashMap<>());

    /** Public: registered through META-INF/services. */
    public PgCatalogProviderImpl() {
    }

    /** How many times a relation was truncated at the row cap since the process started. */
    public static long truncations() {
        return TRUNCATIONS.get();
    }

    @Override
    public Optional<Relation> resolveRelation(QualifiedName name, PgSession session, PgCatalogHints hints) {
        RelSpec spec = findSpec(name);
        if (spec == null) {
            return Optional.empty();
        }
        PgCatalogHints h = hints == null ? PgCatalogHints.empty() : hints;
        List<Object[]> rows = rows(spec, session, h);
        List<String> names = spec.columnNames();
        List<com.starrocks.type.Type> types = new ArrayList<>();
        for (PgCol c : spec.cols) {
            types.add(c.type());
        }
        List<List<Expr>> exprs = new ArrayList<>(rows.size());
        for (Object[] row : rows) {
            List<Expr> out = new ArrayList<>(row.length);
            for (int i = 0; i < row.length; i++) {
                out.add(Lit.of(row[i], types.get(i)));
            }
            exprs.add(out);
        }
        // Pre-typed: the analyzer takes the column types from the spec instead of inferring them from the cells.
        return Optional.of(new ValuesRelation(exprs, names, types));
    }

    @Override
    public Optional<Expr> resolveFunction(String name, List<Expr> args, PgSession session) {
        return PgFunctions.resolve(name, args, session);
    }

    @Override
    public Optional<Relation> resolveTableFunction(String name, List<Expr> args, PgSession session) {
        return PgTableFunctions.resolve(name, args, session);
    }

    /** The relation definition for a name, or null when WS4 does not own it. */
    static RelSpec findSpec(QualifiedName name) {
        List<String> parts = new ArrayList<>();
        for (String p : name.getParts()) {
            parts.add(p.toLowerCase(Locale.ROOT));
        }
        if (parts.size() == 1) {
            return parts.get(0).startsWith("pg_") ? PgRelations.catalogRelation(parts.get(0)) : null;
        }
        if (parts.size() == 2) {
            if (parts.get(0).equals(PgRelations.PG_CATALOG)) {
                return PgRelations.catalogRelation(parts.get(1));
            }
            if (parts.get(0).equals(PgRelations.INFORMATION_SCHEMA)) {
                return PgRelations.informationSchemaRelation(parts.get(1));
            }
        }
        return null;
    }

    /** The rows of a relation for a session: cached, hint-limited, capped. Package-private for tests. */
    List<Object[]> rows(RelSpec spec, PgSession session, PgCatalogHints hints) {
        long ttl = PgConfig.get().getLong(PgConfig.PG_CATALOG_CACHE_TTL_MS);
        boolean useCache = session.isLive() && ttl > 0;
        String key = null;
        Map<String, Cached> mine = null;
        if (useCache) {
            key = spec.schema + "." + spec.name + "|" + session.currentCatalog() + "|"
                    + session.context().getQualifiedUser() + "|" + hints;
            mine = cache.computeIfAbsent(session, s -> new HashMap<>());
            synchronized (mine) {
                long now = System.currentTimeMillis();
                mine.values().removeIf(c -> now - c.builtAtMs() > ttl);
                Cached hit = mine.get(key);
                if (hit != null) {
                    return hit.rows();
                }
            }
        }
        List<Object[]> rows = build(spec, session, hints);
        if (useCache) {
            synchronized (mine) {
                if (mine.size() >= MAX_CACHED_PER_SESSION) {
                    mine.clear();
                }
                mine.put(key, new Cached(System.currentTimeMillis(), rows));
            }
        }
        return rows;
    }

    private List<Object[]> build(RelSpec spec, PgSession session, PgCatalogHints hints) {
        Build build = new Build(session, spec, hints);
        RelSpec.Rows collector = spec.new Rows();
        spec.source.build(build, collector);
        List<Object[]> rows = new ArrayList<>();
        for (Object[] row : collector.data) {
            if (hints.isEmpty() || spec.matches(row, hints)) {
                rows.add(row);
            }
        }
        int cap = build.maxRows();
        boolean truncated = build.snapshotTruncated();
        if (rows.size() > cap) {
            rows = new ArrayList<>(rows.subList(0, cap));
            truncated = true;
        }
        if (truncated) {
            noteTruncation(spec, cap);
        }
        return rows;
    }

    private static void noteTruncation(RelSpec spec, int cap) {
        TRUNCATIONS.incrementAndGet();
        LOG.warn("NOTICE: {}.{} truncated to {} rows (pg_catalog_max_rows); narrow the query or raise the limit",
                spec.schema, spec.name, cap);
        synchronized (PgCatalogProviderImpl.class) {
            try {
                if (truncationMetric == null) {
                    truncationMetric = CompatWs4Metrics.counter(TRUNCATIONS_METRIC,
                            "pg_catalog relations truncated at pg_catalog_max_rows");
                }
                truncationMetric.increment();
            } catch (RuntimeException e) {
                LOG.debug("pg_catalog_truncations_total is not registered: {}", e.toString());
            }
        }
    }
}
