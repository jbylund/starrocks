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

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * The OID scheme of the fe-pg catalog. Pure functions of the object identity, so every FE computes the same value
 * and the value survives a restart.
 *
 * <ul>
 *   <li>PostgreSQL's own values (below {@link #FIRST_USER_OID}) for built-in types, catalog namespaces, catalog
 *       relations, access methods and collations.</li>
 *   <li>StarRocks ID + {@link #FIRST_USER_OID} for internal-catalog databases and tables, while that stays below
 *       2^31.</li>
 *   <li>A 31-bit hash of the qualified name, at or above {@link #FIRST_USER_OID}, for everything else.</li>
 * </ul>
 */
public final class PgOids {
    public static final int FIRST_USER_OID = 16384;
    public static final long MAX_OID = Integer.MAX_VALUE;

    public static final int NS_PG_CATALOG = 11;
    public static final int NS_PG_TOAST = 99;
    public static final int NS_PUBLIC = 2200;
    public static final int NS_INFORMATION_SCHEMA = 13000;

    public static final int AM_HEAP = 2;
    public static final int AM_BTREE = 403;

    public static final int COLL_DEFAULT = 100;
    public static final int COLL_C = 950;
    public static final int COLL_POSIX = 951;

    public static final int ROLE_SUPERUSER = 10;
    public static final int DATABASE_DEFAULT = 5;

    /** Relations of pg_catalog and information_schema: PG's values where PG has them, then 11000 and up. */
    private static final Map<String, Integer> CATALOG_RELATIONS = new LinkedHashMap<>();

    static {
        int[] real = {1247, 1249, 1255, 1259, 1260, 1262, 2601, 2604, 2606, 2609, 2610, 2615, 3456};
        String[] realNames = {"pg_type", "pg_attribute", "pg_proc", "pg_class", "pg_authid", "pg_database", "pg_am",
            "pg_attrdef", "pg_constraint", "pg_description", "pg_index", "pg_namespace", "pg_collation"};
        for (int i = 0; i < real.length; i++) {
            CATALOG_RELATIONS.put(realNames[i], real[i]);
        }
        int next = 11000;
        for (String name : PgRelations.relationNames()) {
            if (!CATALOG_RELATIONS.containsKey(name)) {
                CATALOG_RELATIONS.put(name, next++);
            }
        }
    }

    private PgOids() {
    }

    /** OID of a pg_catalog relation by bare name, or -1. */
    public static int catalogRelation(String name) {
        return CATALOG_RELATIONS.getOrDefault(name, -1);
    }

    public static Map<String, Integer> catalogRelations() {
        return CATALOG_RELATIONS;
    }

    /** A StarRocks ID mapped into the user range; hashed when it does not fit below 2^31. */
    public static int fromStarRocksId(long id) {
        long oid = id + FIRST_USER_OID;
        if (id >= 0 && oid <= MAX_OID) {
            return (int) oid;
        }
        return hash("id:" + id);
    }

    /** 31-bit hash of a name, in [FIRST_USER_OID, 2^31 - 1). FNV-1a over UTF-8: stable on every JVM. */
    public static int hash(String name) {
        long h = 0xcbf29ce484222325L;
        for (byte b : name.getBytes(StandardCharsets.UTF_8)) {
            h ^= (b & 0xffL);
            h *= 0x100000001b3L;
        }
        h ^= h >>> 32;
        return FIRST_USER_OID + (int) Long.remainderUnsigned(h, MAX_OID - FIRST_USER_OID);
    }

    /** Resolves a collision deterministically: the next free value after the candidate, wrapping inside the range. */
    public static int resolveCollision(int candidate, Set<Integer> used) {
        int oid = candidate;
        while (!used.add(oid)) {
            oid = oid + 1 >= MAX_OID ? FIRST_USER_OID : oid + 1;
        }
        return oid;
    }

    public static boolean isInternalCatalog(String catalog) {
        return "default_catalog".equalsIgnoreCase(catalog);
    }

    public static int database(String catalog, String db, long dbId) {
        return isInternalCatalog(catalog) ? fromStarRocksId(dbId) : hash("db:" + catalog + "." + db);
    }

    public static int table(String catalog, String db, String table, long tableId) {
        return isInternalCatalog(catalog) ? fromStarRocksId(tableId) : hash("rel:" + catalog + "." + db + "." + table);
    }

    public static int rowType(String catalog, String db, String table) {
        return hash("typ:" + catalog + "." + db + "." + table);
    }

    public static int primaryKeyIndex(String catalog, String db, String table) {
        return hash("idx:" + catalog + "." + db + "." + table);
    }

    public static int primaryKeyConstraint(String catalog, String db, String table) {
        return hash("con:" + catalog + "." + db + "." + table);
    }

    public static int role(String name) {
        return "root".equals(name) ? ROLE_SUPERUSER : hash("role:" + name);
    }

    public static int catalog(String name) {
        return isInternalCatalog(name) ? DATABASE_DEFAULT : hash("cat:" + name);
    }

    /** Function OIDs for pg_proc: 10000 plus the position in {@link PgFunctions#catalogFunctionNames()}. */
    public static int function(int index) {
        return 10000 + index;
    }
}
