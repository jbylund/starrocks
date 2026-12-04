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

package com.starrocks.pg;

import com.starrocks.StarRocksFEServer;
import com.starrocks.common.CommandLineOptions;
import com.starrocks.pg.api.PgConfig;
import com.starrocks.pg.api.PgProtocolServer;
import com.starrocks.pg.api.PgServices;
import com.starrocks.pg.compat.CompatLifecycle;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Main class of a PG-serving FE: {@code STARROCKS_FE_MAIN_CLASS=com.starrocks.pg.StarRocksFE bin/start_fe.sh}.
 * It accepts the flags of {@link com.starrocks.StarRocksFE}, loads {@code conf/pg.conf}, starts the PG listener once
 * the FE is ready, and then runs the normal FE startup. The class name must contain the word {@code StarRocksFE}:
 * {@code start_fe.sh} and {@code stop_fe.sh} identify the FE process by it.
 *
 * <p>This class lives in fe-server, next to the stock main class, because that module sees both fe-pg and
 * {@code com.starrocks.StarRocksFE}; fe-pg itself cannot depend on fe-server.
 */
public class StarRocksFE extends com.starrocks.StarRocksFE {
    private static final Logger LOG = LogManager.getLogger(StarRocksFE.class);
    private static final long READY_POLL_MS = 1000;

    private static final AtomicReference<PgProtocolServer> RUNNING = new AtomicReference<>();

    public static void main(String[] args) {
        CommandLineOptions options = parseArgs(args);

        PgConfig config = loadConfig();
        PgConfig.install(config);
        // The FE logger is not configured until StarRocksFEServer.start, so also print to the console.
        System.out.println("fe-pg effective config: " + new TreeMap<>(config.asMap()));

        if (config.port() != -1) {
            Thread starter = new Thread(() -> startWhenReady(config), "pg-listener-starter");
            starter.setDaemon(true);
            starter.start();
        } else {
            System.out.println("fe-pg: pg_port is -1, the PG listener is disabled");
        }

        Runtime.getRuntime().addShutdownHook(new Thread(StarRocksFE::stopListener, "pg-listener-shutdown"));

        // Never returns normally; the FE ends the process with System.exit.
        StarRocksFEServer.start(options);
    }

    static PgConfig loadConfig() {
        String home = System.getenv("STARROCKS_HOME");
        Path file = Paths.get(home == null ? "." : home, "conf", "pg.conf");
        try {
            PgConfig config = PgConfig.load(file);
            boolean exists = file.toFile().exists();
            System.out.println("fe-pg config file: " + file + (exists ? "" : " (missing, using defaults)"));
            return config;
        } catch (IOException | RuntimeException e) {
            // A broken pg.conf must not stop the FE from serving MySQL.
            System.err.println("fe-pg: cannot read " + file + ", using defaults: " + e);
            return PgConfig.defaults();
        }
    }

    private static void startWhenReady(PgConfig config) {
        try {
            while (!CompatLifecycle.isReady()) {
                Thread.sleep(READY_POLL_MS);
            }
            LOG.info("fe-pg effective config: {}", new TreeMap<String, String>(config.asMap()));
            PgProtocolServer server = PgServices.protocolServer().orElseGet(() -> {
                LOG.warn("no PgProtocolServer is registered, starting the M0 stub listener");
                return new StubPgServer();
            });
            RUNNING.set(server);
            server.start(config);
            LOG.info("fe-pg listener {} started on pg_port {}", server.getClass().getName(), config.port());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            // The FE keeps serving MySQL when the PG listener cannot start.
            LOG.error("fe-pg LISTENER FAILED TO START on pg_port {}; the FE continues without PG", config.port(), t);
            System.err.println("fe-pg: LISTENER FAILED TO START: " + t);
        }
    }

    private static void stopListener() {
        PgProtocolServer server = RUNNING.getAndSet(null);
        if (server != null) {
            try {
                server.stop();
            } catch (RuntimeException e) {
                System.err.println("fe-pg: error while stopping the PG listener: " + e);
            }
        }
    }
}
