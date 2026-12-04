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

import com.starrocks.qe.ConnectContext;

import java.util.Collections;
import java.util.Map;
import java.util.Optional;

/**
 * Per-connection PG state.
 *
 * <p>Implemented by WS2 (the live connection session); everyone reads it. {@link #of(ConnectContext)} gives a
 * minimal read-only view for statements parsed on the leader, where no PG connection exists.
 *
 * <p>Exception to the compat rule (WS1 Decision Log): this package may import the fe-core runtime class
 * {@link ConnectContext}.
 */
public interface PgSession {
    ConnectContext context();

    /** The PG database: the current StarRocks catalog. */
    String currentCatalog();

    /** The PG schema: the current StarRocks database; may be {@code null} when none is selected. */
    String currentSchema();

    /** A client setting such as client_encoding, DateStyle or TimeZone. */
    Optional<String> setting(String name);

    /**
     * The per-session store of PG setting values that differ from their defaults, keyed by lower-case name.
     * {@link PgSettingsRegistry} reads and writes it; nobody else should. Live sessions (WS2) return a mutable map;
     * the read-only view of {@link #of(ConnectContext)} returns an empty unmodifiable map.
     */
    default Map<String, String> settingValues() {
        return Collections.emptyMap();
    }

    /** Whether this is a live PG connection (WS2), as opposed to the read-only view used on the leader. */
    default boolean isLive() {
        return false;
    }

    /**
     * The session for a context. When the context is a live PG connection (it implements {@link PgSessionCarrier}),
     * this is that connection's session. Otherwise, for example for a statement forwarded to the leader, it is a
     * read-only view: catalog and database come from the context, and no settings are known.
     */
    static PgSession of(ConnectContext context) {
        if (context instanceof PgSessionCarrier carrier) {
            return carrier.pgSession();
        }
        return new PgSession() {
            @Override
            public ConnectContext context() {
                return context;
            }

            @Override
            public String currentCatalog() {
                return context.getCurrentCatalog();
            }

            @Override
            public String currentSchema() {
                return context.getDatabase();
            }

            @Override
            public Optional<String> setting(String name) {
                return Optional.empty();
            }
        };
    }
}
