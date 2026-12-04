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

package com.starrocks.pg.compat;

import com.starrocks.authorization.AccessDeniedException;
import com.starrocks.authorization.PrivilegeType;
import com.starrocks.catalog.Table;
import com.starrocks.catalog.UserIdentity;
import com.starrocks.qe.ConnectContext;
import com.starrocks.server.GlobalStateMgr;
import com.starrocks.sql.analyzer.Authorizer;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/**
 * Facade over users and catalog-level privileges, for the WS4 role and database catalogs.
 */
public final class CompatWs4Auth {
    private CompatWs4Auth() {
    }

    /** True when the user may administer the system (holds the GRANT privilege, as root does). */
    public static boolean isSuperuser(ConnectContext ctx) {
        try {
            Authorizer.checkSystemAction(ctx, PrivilegeType.GRANT);
            return true;
        } catch (AccessDeniedException e) {
            return false;
        }
    }

    /** The user names this session may list: every user for a superuser, otherwise only itself. */
    public static List<String> visibleUsers(ConnectContext ctx) {
        TreeSet<String> names = new TreeSet<>();
        String self = ctx.getQualifiedUser();
        if (self != null) {
            names.add(self);
        }
        if (isSuperuser(ctx)) {
            for (UserIdentity id : GlobalStateMgr.getCurrentState().getAuthenticationMgr()
                    .getUserToAuthenticationInfo().keySet()) {
                names.add(id.getUser());
            }
        }
        return new ArrayList<>(names);
    }

    /**
     * True when the user has any privilege on the table, view or materialized view. Unlike a plain table check, this
     * routes views and materialized views to their own privilege objects, as StarRocks's own information_schema does.
     */
    public static boolean isRelationVisible(ConnectContext ctx, String db, Table table) {
        try {
            Authorizer.checkAnyActionOnTableLikeObject(ctx, db, table);
            return true;
        } catch (AccessDeniedException e) {
            return false;
        }
    }

    /** True when the user has any privilege on the catalog. */
    public static boolean isCatalogVisible(ConnectContext ctx, String catalog) {
        try {
            Authorizer.checkAnyActionOnCatalog(ctx, catalog);
            return true;
        } catch (AccessDeniedException e) {
            return false;
        }
    }
}
