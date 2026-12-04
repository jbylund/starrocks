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

package com.starrocks.pg.wire;

import com.starrocks.pg.api.PgDescription;
import com.starrocks.pg.api.PgSession;
import com.starrocks.pg.api.PgSettingsRegistry;
import com.starrocks.pg.api.PgStatement;
import com.starrocks.qe.ConnectContext;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The live per-connection PG state: settings that differ from their defaults, prepared statements and portals.
 * {@code context} is {@code null} only in unit tests that do not need a FE.
 */
public final class PgSessionImpl implements PgSession {
    /** A statement stored by Parse. */
    public static final class Prepared {
        final String name;
        final String sql;
        /** The single statement in {@code sql}, or {@code null} for an empty query string. */
        final PgStatement statement;
        final int[] declaredTypes;
        final int paramCount;
        PgDescription description;

        Prepared(String name, String sql, PgStatement statement, int[] declaredTypes, int paramCount) {
            this.name = name;
            this.sql = sql;
            this.statement = statement;
            this.declaredTypes = declaredTypes;
            this.paramCount = paramCount;
        }

        public String sql() {
            return sql;
        }

        public PgStatement statement() {
            return statement;
        }
    }

    /** A portal created by Bind. */
    public static final class Portal {
        final String name;
        final Prepared prepared;
        final List<String> literals;
        final short[] resultFormats;
        ResultTranslator.PortalBuffer buffer;
        /** The portal ran to completion; a further Execute returns an empty completed result. */
        boolean done;

        Portal(String name, Prepared prepared, List<String> literals, short[] resultFormats) {
            this.name = name;
            this.prepared = prepared;
            this.literals = literals;
            this.resultFormats = resultFormats;
        }
    }

    /** A cursor made by DECLARE: a named, buffered result. */
    public static final class Cursor {
        final String name;
        final boolean hold;
        final ResultTranslator.PortalBuffer buffer;

        Cursor(String name, boolean hold, ResultTranslator.PortalBuffer buffer) {
            this.name = name;
            this.hold = hold;
            this.buffer = buffer;
        }
    }

    private final Map<String, Cursor> cursors = new HashMap<>();

    Map<String, Cursor> cursors() {
        return cursors;
    }

    /** COMMIT and ROLLBACK close the cursors that were not declared WITH HOLD. */
    void closeTransactionCursors() {
        cursors.values().removeIf(c -> !c.hold);
    }

    private final ConnectContext context;
    private final Map<String, String> settingValues = new ConcurrentHashMap<>();
    private final Map<String, Prepared> prepared = new HashMap<>();
    private final Map<String, Portal> portals = new HashMap<>();
    private volatile PgSettingsRegistry settings;
    private String user = "";
    private String database = "";

    public PgSessionImpl(ConnectContext context) {
        this.context = context;
    }

    /** The settings registry in use for this session (the real one, or the fallback); set by the handler. */
    void useSettings(PgSettingsRegistry registry) {
        this.settings = registry;
    }

    @Override
    public ConnectContext context() {
        return context;
    }

    @Override
    public String currentCatalog() {
        return context != null ? context.getCurrentCatalog() : database;
    }

    @Override
    public String currentSchema() {
        return context != null ? context.getDatabase() : null;
    }

    @Override
    public Optional<String> setting(String name) {
        PgSettingsRegistry r = settings;
        return r == null ? Optional.empty() : r.get(this, name);
    }

    @Override
    public Map<String, String> settingValues() {
        return settingValues;
    }

    @Override
    public boolean isLive() {
        return true;
    }

    public String user() {
        return user;
    }

    public void setUser(String user) {
        this.user = user;
    }

    public void setDatabase(String database) {
        this.database = database;
    }

    Map<String, Prepared> prepared() {
        return prepared;
    }

    Map<String, Portal> portals() {
        return portals;
    }

    /** Drops every prepared statement and portal, as {@code DISCARD ALL} does. */
    void discardAll() {
        prepared.clear();
        portals.clear();
        cursors.clear();
    }

    static String key(String name) {
        return name.toLowerCase(Locale.ROOT);
    }
}
