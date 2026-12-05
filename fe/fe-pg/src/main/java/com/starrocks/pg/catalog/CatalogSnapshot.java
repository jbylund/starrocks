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

import com.starrocks.catalog.Column;
import com.starrocks.catalog.Database;
import com.starrocks.catalog.OlapTable;
import com.starrocks.catalog.Table;
import com.starrocks.pg.compat.CompatMetadata;
import com.starrocks.pg.compat.CompatWs4Auth;
import com.starrocks.qe.ConnectContext;
import com.starrocks.sql.ast.KeysType;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The databases and tables of one StarRocks catalog that the session's user may see, as PG namespaces and relations.
 * Built from live metadata through {@link CompatMetadata}, narrowed by a {@link Filter} so that only matching objects
 * are loaded, and capped at {@code maxRels} relations.
 */
final class CatalogSnapshot {
    private static final Logger LOG = LogManager.getLogger(CatalogSnapshot.class);

    /** A database, as a PG namespace. */
    record Ns(String name, int oid) {
    }

    /** A table, view or materialized view. {@code table} is loaded at build time. */
    static final class Rel {
        final Ns ns;
        final String name;
        final int oid;
        final char relkind;
        final Table table;
        /** PK index oid, or 0 when the table has no primary key. */
        final int pkIndexOid;
        final int pkConstraintOid;
        final int rowTypeOid;

        Rel(Ns ns, String name, int oid, char relkind, Table table, int pkIndexOid, int pkConstraintOid,
                int rowTypeOid) {
            this.ns = ns;
            this.name = name;
            this.oid = oid;
            this.relkind = relkind;
            this.table = table;
            this.pkIndexOid = pkIndexOid;
            this.pkConstraintOid = pkConstraintOid;
            this.rowTypeOid = rowTypeOid;
        }

        String pkIndexName() {
            return name + "_pkey";
        }

        boolean hasPrimaryKey() {
            return pkIndexOid != 0;
        }

        /** The user-visible columns, in attnum order. */
        List<Column> columns() {
            List<Column> out = new ArrayList<>();
            for (Column c : table.getBaseSchema()) {
                if (c.isVisible()) {
                    out.add(c);
                }
            }
            return out;
        }

        /** 1-based attnums of the primary key columns. */
        List<Integer> pkAttnums() {
            List<Integer> out = new ArrayList<>();
            if (!hasPrimaryKey()) {
                return out;
            }
            List<Column> cols = columns();
            for (Column key : ((OlapTable) table).getKeyColumns()) {
                for (int i = 0; i < cols.size(); i++) {
                    if (cols.get(i).getName().equalsIgnoreCase(key.getName())) {
                        out.add(i + 1);
                        break;
                    }
                }
            }
            return out;
        }

        List<String> pkColumnNames() {
            List<Column> cols = columns();
            List<String> out = new ArrayList<>();
            for (int a : pkAttnums()) {
                out.add(cols.get(a - 1).getName());
            }
            return out;
        }
    }

    /** What to load: all null means everything. A table is kept when it passes every non-null test. */
    static final class Filter {
        static final Filter ALL = new Filter(null, null, null, null);

        final Predicate<String> dbName;
        final Predicate<Integer> nsOid;
        final Predicate<String> tableName;
        /** Tested against every OID the table owns: table, index, row type. */
        final Predicate<Integer> relOid;

        Filter(Predicate<String> dbName, Predicate<Integer> nsOid, Predicate<String> tableName,
                Predicate<Integer> relOid) {
            this.dbName = dbName;
            this.nsOid = nsOid;
            this.tableName = tableName;
            this.relOid = relOid;
        }
    }

    final String catalog;
    final List<Ns> namespaces = new ArrayList<>();
    final List<Rel> rels = new ArrayList<>();
    boolean truncated;

    private CatalogSnapshot(String catalog) {
        this.catalog = catalog;
    }

    static CatalogSnapshot build(ConnectContext ctx, String catalog, Filter filter, int maxRels) {
        CatalogSnapshot snap = new CatalogSnapshot(catalog);
        if (catalog == null) {
            return snap;
        }
        List<String> dbNames = new ArrayList<>(CompatMetadata.listDatabases(ctx, catalog));
        dbNames.sort(Comparator.naturalOrder());
        Set<Integer> usedOids = new HashSet<>();
        for (String dbName : dbNames) {
            if ("information_schema".equalsIgnoreCase(dbName)) {
                continue;     // PG's information_schema namespace is added by the namespace relation itself
            }
            if (filter.dbName != null && !filter.dbName.test(dbName)) {
                continue;
            }
            if (!CompatMetadata.isDatabaseVisible(ctx, catalog, dbName)) {
                continue;
            }
            long dbId = 0;
            if (PgOids.isInternalCatalog(catalog)) {
                Database db = CompatMetadata.getDatabase(ctx, catalog, dbName).orElse(null);
                if (db == null) {
                    continue;
                }
                dbId = db.getId();
            }
            Ns ns = new Ns(dbName, PgOids.database(catalog, dbName, dbId));
            if (filter.nsOid != null && !filter.nsOid.test(ns.oid())) {
                continue;
            }
            snap.namespaces.add(ns);
            List<String> tableNames = new ArrayList<>(CompatMetadata.listTables(ctx, catalog, dbName));
            tableNames.sort(Comparator.naturalOrder());
            for (String tableName : tableNames) {
                if (filter.tableName != null && !filter.tableName.test(tableName)) {
                    continue;
                }
                if (snap.rels.size() >= maxRels) {
                    snap.truncated = true;
                    break;
                }
                // For external catalogs the OID is a hash of the name, so a relOid filter needs no metastore call.
                if (filter.relOid != null && !PgOids.isInternalCatalog(catalog)
                        && !anyOidMatches(filter, catalog, dbName, tableName, 0)) {
                    continue;
                }
                Table table = CompatMetadata.getTable(ctx, catalog, dbName, tableName).orElse(null);
                if (table == null || !CompatWs4Auth.isRelationVisible(ctx, dbName, table)) {
                    continue;
                }
                int oid = usedOid(usedOids, PgOids.table(catalog, dbName, tableName, table.getId()));
                boolean pk = table instanceof OlapTable olap && !table.isView() && !table.isMaterializedView()
                        && olap.getKeysType() == KeysType.PRIMARY_KEYS;
                Rel rel = new Rel(ns, tableName, oid, relkind(table), table,
                        pk ? PgOids.primaryKeyIndex(catalog, dbName, tableName) : 0,
                        pk ? PgOids.primaryKeyConstraint(catalog, dbName, tableName) : 0,
                        PgOids.rowType(catalog, dbName, tableName));
                if (filter.relOid != null && !(filter.relOid.test(rel.oid) || filter.relOid.test(rel.pkIndexOid)
                        || filter.relOid.test(rel.rowTypeOid) || filter.relOid.test(rel.pkConstraintOid))) {
                    continue;
                }
                snap.rels.add(rel);
            }
            if (snap.truncated) {
                break;
            }
        }
        if (snap.truncated) {
            LOG.info("pg_catalog snapshot of catalog {} stopped at {} relations", catalog, maxRels);
        }
        return snap;
    }

    private static boolean anyOidMatches(Filter filter, String catalog, String db, String table, long id) {
        return filter.relOid.test(PgOids.table(catalog, db, table, id))
                || filter.relOid.test(PgOids.primaryKeyIndex(catalog, db, table))
                || filter.relOid.test(PgOids.rowType(catalog, db, table))
                || filter.relOid.test(PgOids.primaryKeyConstraint(catalog, db, table));
    }

    private static int usedOid(Set<Integer> used, int candidate) {
        // Collisions only matter for hashed OIDs, and only inside one snapshot; the probe order is the sorted name order.
        return candidate < PgOids.FIRST_USER_OID ? candidate : PgOids.resolveCollision(candidate, used);
    }

    static char relkind(Table table) {
        if (table.isMaterializedView()) {
            return 'm';
        }
        if (table.isView()) {
            return 'v';
        }
        return 'r';
    }
}
