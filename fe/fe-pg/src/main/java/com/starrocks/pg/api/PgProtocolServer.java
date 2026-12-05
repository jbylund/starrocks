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

import java.io.IOException;

/**
 * The PG listener. WS2's {@code PgServer} implements it and registers it in {@code META-INF/services}; WS1's main
 * class {@code com.starrocks.pg.StarRocksFE} starts it through {@link PgServices#protocolServer()} once
 * {@code GlobalStateMgr} is ready, and stops it from a shutdown hook. Implementations need a public no-arg
 * constructor.
 */
public interface PgProtocolServer {
    /** Binds {@code pg_port} and starts accepting. Returns once the port is bound. */
    void start(PgConfig config) throws IOException;

    /** Stops accepting and closes open PG connections. Safe to call more than once. */
    void stop();
}
