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

import com.starrocks.pg.compat.CompatMetrics;
import com.starrocks.pg.compat.CompatWireMetrics;

import java.util.concurrent.atomic.AtomicLong;

/**
 * The {@code pg_} connection and protocol metrics WS2 owns, registered through {@link CompatMetrics}. They are
 * created on first use; until the FE's metric repository exists they count in memory only.
 */
public final class PgMetrics {
    private static volatile PgMetrics instance;

    private final AtomicLong connectionsCurrent = new AtomicLong();
    private final CompatWireMetrics.Counter connectionsTotal;
    private final CompatWireMetrics.Counter startupFailures;
    private final CompatWireMetrics.Counter authFailures;
    private final CompatWireMetrics.Counter protocolErrors;
    private final CompatWireMetrics.Counter cancelRequests;
    private final CompatWireMetrics.Counter adapterRows;

    private PgMetrics() {
        CompatMetrics.gauge("pg_connections_current", "Open PG connections", connectionsCurrent::get);
        connectionsTotal = CompatWireMetrics.counter("pg_connections_total", "PG connections that completed startup");
        startupFailures = CompatWireMetrics.counter("pg_startup_failures_total",
                "PG connections that failed before authentication");
        authFailures = CompatWireMetrics.counter("pg_auth_failures_total", "PG logins refused");
        protocolErrors = CompatWireMetrics.counter("pg_protocol_errors_total",
                "PG messages that broke the protocol and closed the connection");
        cancelRequests = CompatWireMetrics.counter("pg_cancel_requests_total", "PG cancel requests received");
        adapterRows = CompatWireMetrics.counter("pg_adapter_rows_total", "Rows re-encoded from MySQL text to PG messages");
    }

    public static PgMetrics get() {
        PgMetrics m = instance;
        if (m == null) {
            synchronized (PgMetrics.class) {
                m = instance;
                if (m == null) {
                    m = new PgMetrics();
                    instance = m;
                }
            }
        }
        return m;
    }

    public void connectionOpened() {
        connectionsCurrent.incrementAndGet();
        connectionsTotal.increase(1L);
    }

    public void connectionClosed() {
        connectionsCurrent.decrementAndGet();
    }

    public void startupFailed() {
        startupFailures.increase(1L);
    }

    public void authFailed() {
        authFailures.increase(1L);
    }

    public void protocolError() {
        protocolErrors.increase(1L);
    }

    public void cancelRequested() {
        cancelRequests.increase(1L);
    }

    public void adapterRows(long n) {
        adapterRows.increase(n);
    }
}
