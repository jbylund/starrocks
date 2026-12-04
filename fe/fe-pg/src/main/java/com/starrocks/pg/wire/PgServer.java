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

import com.starrocks.common.util.NetUtils;
import com.starrocks.pg.api.PgConfig;
import com.starrocks.pg.api.PgProtocolServer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.xnio.ChannelListener;
import org.xnio.OptionMap;
import org.xnio.Options;
import org.xnio.StreamConnection;
import org.xnio.Xnio;
import org.xnio.XnioWorker;
import org.xnio.channels.AcceptingChannel;

import java.io.IOException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The PG listener: an XNIO acceptor on {@code pg_port}, mirroring {@code MysqlServer} and {@code AcceptListener}.
 * Registered in {@code META-INF/services/com.starrocks.pg.api.PgProtocolServer}; WS1's main class starts it.
 */
public final class PgServer implements PgProtocolServer {
    private static final Logger LOG = LogManager.getLogger(PgServer.class);
    private static final int BACKLOG = 1024;

    private XnioWorker worker;
    private ExecutorService taskService;
    private AcceptingChannel<StreamConnection> server;
    private volatile boolean running;

    public PgServer() {
    }

    @Override
    public synchronized void start(PgConfig config) throws IOException {
        if (running) {
            return;
        }
        PgTls tls = null;
        String cert = config.getString(PgConfig.PG_SSL_CERT);
        String key = config.getString(PgConfig.PG_SSL_KEY);
        if (cert != null && !cert.isBlank()) {
            if (key == null || key.isBlank()) {
                throw new IOException("pg_ssl_cert is set but pg_ssl_key is not");
            }
            try {
                tls = PgTls.load(Path.of(cert), Path.of(key));
            } catch (GeneralSecurityException e) {
                throw new IOException("cannot load pg_ssl_cert/pg_ssl_key: " + e.getMessage(), e);
            }
        }
        AtomicInteger n = new AtomicInteger();
        taskService = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "starrocks-pg-nio-pool-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        worker = Xnio.getInstance().createWorkerBuilder()
                .setWorkerName("starrocks-pg-nio")
                .setWorkerIoThreads(config.getInt(PgConfig.PG_IO_THREADS))
                .setExternalExecutorService(taskService).build();
        PgStartup startup = new PgStartup(config, tls);
        ChannelListener<AcceptingChannel<StreamConnection>> acceptor = channel -> {
            try {
                StreamConnection connection = channel.accept();
                if (connection == null) {
                    return;
                }
                LOG.info("PG connection established. remote={}", connection.getPeerAddress());
                channel.getWorker().execute(() -> startup.serve(connection));
            } catch (IOException | RuntimeException e) {
                LOG.warn("PG accept failed", e);
            }
        };
        OptionMap options = OptionMap.builder()
                .set(Options.TCP_NODELAY, true)
                .set(Options.BACKLOG, BACKLOG)
                .set(Options.KEEP_ALIVE, true)
                .getMap();
        server = worker.createStreamConnectionServer(NetUtils.getSockAddrBasedOnCurrIpVersion(config.port()),
                acceptor, options);
        server.resumeAccepts();
        running = true;
        LOG.info("Open PG server success on {}{}", config.port(), tls != null ? " (PEM TLS)" : "");
    }

    @Override
    public synchronized void stop() {
        if (!running) {
            return;
        }
        running = false;
        try {
            server.close();
        } catch (IOException e) {
            LOG.warn("close PG server channel failed", e);
        }
        worker.shutdown();
        taskService.shutdown();
    }
}
