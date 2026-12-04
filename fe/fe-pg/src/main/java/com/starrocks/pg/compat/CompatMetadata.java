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

import com.starrocks.authorization.AccessDeniedException;
import com.starrocks.catalog.Database;
import com.starrocks.catalog.Table;
import com.starrocks.catalog.TableName;
import com.starrocks.qe.ConnectContext;
import com.starrocks.server.GlobalStateMgr;
import com.starrocks.server.MetadataMgr;
import com.starrocks.sql.analyzer.Authorizer;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Facade over catalog metadata and privilege checks. Used by WS4. Every call takes the session's
 * {@link ConnectContext} so that external catalogs see the right user.
 */
public final class CompatMetadata {
    private CompatMetadata() {
    }

    private static MetadataMgr metadata() {
        return GlobalStateMgr.getCurrentState().getMetadataMgr();
    }

    public static List<String> listCatalogs() {
        return new ArrayList<>(GlobalStateMgr.getCurrentState().getCatalogMgr().getCatalogs().keySet());
    }

    public static List<String> listDatabases(ConnectContext ctx, String catalog) {
        return metadata().listDbNames(ctx, catalog);
    }

    public static List<String> listTables(ConnectContext ctx, String catalog, String db) {
        return metadata().listTableNames(ctx, catalog, db);
    }

    public static Optional<Database> getDatabase(ConnectContext ctx, String catalog, String db) {
        return Optional.ofNullable(metadata().getDb(ctx, catalog, db));
    }

    public static Optional<Table> getTable(ConnectContext ctx, String catalog, String db, String table) {
        return Optional.ofNullable(metadata().getTable(ctx, catalog, db, table));
    }

    /** True when the user has any privilege on the database or an object in it. */
    public static boolean isDatabaseVisible(ConnectContext ctx, String catalog, String db) {
        try {
            Authorizer.checkAnyActionOnOrInDb(ctx, catalog, db);
            return true;
        } catch (AccessDeniedException e) {
            return false;
        }
    }

    /** True when the user has any privilege on the table. */
    public static boolean isTableVisible(ConnectContext ctx, String catalog, String db, String table) {
        try {
            Authorizer.checkAnyActionOnTable(ctx, new TableName(catalog, db, table));
            return true;
        } catch (AccessDeniedException e) {
            return false;
        }
    }
}
