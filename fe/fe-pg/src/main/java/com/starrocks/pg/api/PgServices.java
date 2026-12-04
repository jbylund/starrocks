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

import java.util.Iterator;
import java.util.Optional;
import java.util.ServiceLoader;

/**
 * Finds the cross-workstream implementations through {@link ServiceLoader}, so workstreams call each other through
 * the contract types without compile-time dependencies on each other's packages. Each implementation registers
 * itself in {@code fe/fe-pg/src/main/resources/META-INF/services/<interface name>}: WS3 for
 * {@link PgStatementSplitter} and {@link PgStatementDescriber}, WS4 for {@link PgCatalogProvider} and
 * {@link PgSettingsRegistry}, WS2 for {@link PgProtocolServer}. Empty means "not built yet"; callers fall back
 * as their workstream doc says.
 */
public final class PgServices {
    private static final Optional<PgStatementSplitter> SPLITTER = load(PgStatementSplitter.class);
    private static final Optional<PgStatementDescriber> DESCRIBER = load(PgStatementDescriber.class);
    private static final Optional<PgCatalogProvider> CATALOG = load(PgCatalogProvider.class);
    private static final Optional<PgSettingsRegistry> SETTINGS = load(PgSettingsRegistry.class);
    private static final Optional<PgProtocolServer> PROTOCOL_SERVER = load(PgProtocolServer.class);

    private PgServices() {
    }

    private static <T> Optional<T> load(Class<T> type) {
        Iterator<T> it = ServiceLoader.load(type, PgServices.class.getClassLoader()).iterator();
        return it.hasNext() ? Optional.of(it.next()) : Optional.empty();
    }

    public static Optional<PgStatementSplitter> splitter() {
        return SPLITTER;
    }

    public static Optional<PgStatementDescriber> describer() {
        return DESCRIBER;
    }

    public static Optional<PgCatalogProvider> catalog() {
        return CATALOG;
    }

    public static Optional<PgSettingsRegistry> settings() {
        return SETTINGS;
    }

    public static Optional<PgProtocolServer> protocolServer() {
        return PROTOCOL_SERVER;
    }
}
