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

import com.starrocks.authorization.AuthorizationMgr;
import com.starrocks.catalog.UserIdentity;
import com.starrocks.pg.api.PgCatalogHints;
import com.starrocks.pg.api.PgConfig;
import com.starrocks.qe.ConnectContext;
import com.starrocks.server.GlobalStateMgr;
import com.starrocks.sql.ast.GrantPrivilegeStmt;
import com.starrocks.utframe.StarRocksAssert;
import com.starrocks.utframe.UtFrameUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** One in-process FE with a few databases and tables, and a root and a restricted session. */
abstract class PgCatalogTestBase {
    static ConnectContext rootCtx;
    static StarRocksAssert assertion;
    static final String LIMITED_USER = "pg_limited";

    @BeforeAll
    static void startCluster() throws Exception {
        UtFrameUtils.createMinStarRocksCluster();
        rootCtx = UtFrameUtils.createDefaultCtx();
        assertion = new StarRocksAssert(rootCtx);
        assertion.withDatabase("pgdb").useDatabase("pgdb");
        assertion.withTable("CREATE TABLE pgdb.t1 (id int NOT NULL COMMENT 'the key', name varchar(20) NULL "
                + "COMMENT 'the name', amount decimal(10,2) NULL DEFAULT '1.5', note string NULL, "
                + "ts datetime NULL) PRIMARY KEY(id) COMMENT 'table one' DISTRIBUTED BY HASH(id) BUCKETS 1 "
                + "PROPERTIES('replication_num'='1');");
        assertion.withTable("CREATE TABLE pgdb.t2 (k bigint NOT NULL, v double NULL) DUPLICATE KEY(k) "
                + "DISTRIBUTED BY HASH(k) BUCKETS 1 PROPERTIES('replication_num'='1');");
        assertion.withView("CREATE VIEW pgdb.v1 AS SELECT id, name FROM pgdb.t1");
        assertion.withDatabase("otherdb").useDatabase("otherdb");
        assertion.withTable("CREATE TABLE otherdb.secret (a int NOT NULL) DUPLICATE KEY(a) "
                + "DISTRIBUTED BY HASH(a) BUCKETS 1 PROPERTIES('replication_num'='1');");
        assertion.useDatabase("pgdb");
        rootCtx.setDatabase("pgdb");

        assertion.withUser(LIMITED_USER);
        AuthorizationMgr authorizationMgr = GlobalStateMgr.getCurrentState().getAuthorizationMgr();
        GrantPrivilegeStmt grant = (GrantPrivilegeStmt) UtFrameUtils.parseStmtWithNewParser(
                "grant select on table pgdb.t1 to " + LIMITED_USER, rootCtx);
        authorizationMgr.grant(grant);
    }

    @AfterEach
    void restoreConfig() {
        PgConfig.install(PgConfig.defaults());
    }

    static TestSession rootSession() {
        ConnectContext ctx = UtFrameUtils.createDefaultCtx();
        ctx.setDatabase("pgdb");
        return new TestSession(ctx);
    }

    static TestSession limitedSession() {
        ConnectContext ctx = UtFrameUtils.createDefaultCtx();
        UserIdentity user = new UserIdentity(LIMITED_USER, "%");
        ctx.setCurrentUserIdentity(user);
        ctx.setCurrentRoleIds(user);
        ctx.setQualifiedUser(LIMITED_USER);
        ctx.setDatabase("pgdb");
        return new TestSession(ctx);
    }

    static void useConfig(String key, String value) {
        PgConfig.install(PgConfig.of(Map.of(key, value)));
    }

    /** Rows of a relation as built for the session, read through the provider's own row builder. */
    static List<Object[]> rows(String schema, String name, TestSession session, PgCatalogHints hints) {
        RelSpec spec = schema.equals(PgRelations.PG_CATALOG) ? PgRelations.catalogRelation(name)
                : PgRelations.informationSchemaRelation(name);
        return new PgCatalogProviderImpl().rows(spec, session, hints);
    }

    static List<Object[]> rows(String name, TestSession session) {
        return rows(PgRelations.PG_CATALOG, name, session, PgCatalogHints.empty());
    }

    static List<Object[]> rows(String name, TestSession session, PgCatalogHints hints) {
        return rows(PgRelations.PG_CATALOG, name, session, hints);
    }

    static Object get(String relation, Object[] row, String column) {
        RelSpec spec = PgRelations.catalogRelation(relation);
        if (spec == null) {
            spec = PgRelations.informationSchemaRelation(relation);
        }
        return row[spec.index.get(column)];
    }

    static List<Object> column(String relation, List<Object[]> rows, String column) {
        List<Object> out = new ArrayList<>();
        for (Object[] r : rows) {
            out.add(get(relation, r, column));
        }
        return out;
    }
}
