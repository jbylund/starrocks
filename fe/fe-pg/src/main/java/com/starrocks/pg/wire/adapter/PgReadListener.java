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

package com.starrocks.pg.wire.adapter;

import com.starrocks.common.Config;
import com.starrocks.common.util.SqlUtils;
import com.starrocks.mysql.ssl.SSLDecoder;
import com.starrocks.pg.api.PgConfig;
import com.starrocks.pg.compat.CompatProcessor;
import com.starrocks.pg.wire.PgError;
import com.starrocks.pg.wire.PgFrontendDecoder;
import com.starrocks.pg.wire.PgInput;
import com.starrocks.pg.wire.PgMetrics;
import com.starrocks.pg.wire.PgProtocolHandler;
import com.starrocks.qe.ConnectContext;
import com.starrocks.qe.ConnectProcessor;
import com.starrocks.qe.StmtExecutor;
import com.starrocks.rpc.RpcException;
import com.starrocks.server.GracefulExitFlag;
import com.starrocks.sql.ast.StatementBase;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.xnio.ChannelListener;
import org.xnio.conduits.ConduitStreamSourceChannel;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Mirrors {@code MySQLReadListener}: on a readable event it decodes PG messages and runs them, in order, on the
 * connection's worker. {@link #runStatement} mirrors {@code MySQLReadListener.handleRequest}, which is private:
 * {@code setThreadLocalInfo}, {@code processOnce}, then the killed and graceful-exit checks. WS5's nightly merge
 * flags changes to that method.
 *
 * <p>Messages of one connection run strictly in arrival order (an extended-protocol pipeline depends on it), so they
 * go through a queue that at most one worker task drains at a time.
 */
public class PgReadListener implements ChannelListener<ConduitStreamSourceChannel>, PgProtocolHandler.StatementRunner {
    private static final Logger LOG = LogManager.getLogger(PgReadListener.class);
    private static final int READ_BUFFER_BYTES = 16 * 1024;
    private static final int COM_QUERY = 0x03;

    private final PgConnectContext ctx;
    private final ConnectProcessor processor;
    private final PgFrontendDecoder decoder;
    private final SSLDecoder sslDecoder;
    private final ByteBuffer readBuffer = ByteBuffer.allocate(READ_BUFFER_BYTES);
    private final ConcurrentLinkedQueue<PgFrontendDecoder.Message> queue = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean draining = new AtomicBoolean();
    private volatile boolean terminated;
    private volatile boolean closing;
    private PgProtocolHandler handler;

    public static PgReadListener create(PgConnectContext ctx, PgConfig config) {
        return new PgReadListener(ctx, CompatProcessor.create(ctx), config);
    }

    public PgReadListener(PgConnectContext ctx, ConnectProcessor processor, PgConfig config) {
        this.ctx = ctx;
        this.processor = processor;
        this.sslDecoder = ctx.getMysqlChannel().getSSLDecoder();
        this.decoder = new PgFrontendDecoder(config.getInt(PgConfig.PG_MAX_STATEMENT_BYTES));
    }

    public void setHandler(PgProtocolHandler handler) {
        this.handler = handler;
    }

    @Override
    public void handleEvent(ConduitStreamSourceChannel channel) {
        try {
            while (true) {
                int bytesRead = channel.read(readBuffer);
                if (bytesRead == 0) {
                    return;
                }
                if (bytesRead == -1) {
                    terminated = true;
                    LOG.info("Client closed PG connection: {} remote={}", ctx.getConnectionId(),
                            ctx.getMysqlChannel().getRemoteHostPortString());
                    if (Config.mysql_service_kill_after_disconnect) {
                        // as MySQLReadListener: cancelling takes the coordinator lock, so do it off the I/O thread
                        channel.getWorker().execute(this::killRunningQuery);
                    } else {
                        channel.getWorker().execute(this::cleanupWhenIdle);
                    }
                    return;
                }
                readBuffer.flip();
                ByteBuffer plain;
                if (sslDecoder != null) {
                    sslDecoder.feed(readBuffer);
                    plain = sslDecoder.decode();
                } else {
                    plain = readBuffer;
                }
                decoder.feed(plain);
                readBuffer.compact();
                PgFrontendDecoder.Message m;
                while ((m = decoder.poll()) != null) {
                    queue.add(m);
                }
                schedule(channel);
            }
        } catch (PgInput.ProtocolViolation e) {
            PgMetrics.get().protocolError();
            LOG.warn("PG protocol violation from {}: {}", ctx.getMysqlChannel().getRemoteHostPortString(),
                    e.getMessage());
            channel.getWorker().execute(() -> failConnection(PgError.fatal("08P01", e.getMessage())));
        } catch (Throwable t) {
            LOG.error("Unexpected error in PgReadListener", t);
            ctx.setKilled();
            ctx.cleanup();
        }
    }

    private void schedule(ConduitStreamSourceChannel channel) {
        if (!queue.isEmpty() && draining.compareAndSet(false, true)) {
            channel.getWorker().execute(this::drain);
        }
    }

    private void drain() {
        while (true) {
            PgFrontendDecoder.Message m;
            while (!closing && (m = queue.poll()) != null) {
                runMessage(m);
            }
            draining.set(false);
            // a message may have been queued after the last poll and before the flag reset
            if (closing || queue.isEmpty() || !draining.compareAndSet(false, true)) {
                break;
            }
        }
        if (terminated && !closing) {
            cleanupWhenIdle();
        }
    }

    private void runMessage(PgFrontendDecoder.Message m) {
        ctx.setThreadLocalInfo();
        try {
            PgProtocolHandler.Next next = handler.handle(m);
            if (next == PgProtocolHandler.Next.CLOSE || ctx.isKilled()) {
                closing = true;
                ctx.stopAcceptQuery();
                ctx.cleanup();
            }
        } catch (RpcException e) {
            LOG.debug("Exception happened in one PG session({}).", ctx, e);
            closing = true;
            ctx.setKilled();
            ctx.cleanup();
        } catch (Exception e) {
            LOG.warn("Exception happened in one PG session({}).", ctx, e);
            failConnection(PgError.fatal("XX000", String.valueOf(e.getMessage())));
        } finally {
            ConnectContext.remove();
        }
    }

    /** Sends a FATAL error if the socket still works, then closes the connection. */
    private void failConnection(PgError error) {
        closing = true;
        try {
            PgChannel channel = ctx.pgChannel();
            channel.output().discard();
            error.writeTo(channel.output(), 'E');
            channel.output().flush();
        } catch (IOException | RuntimeException e) {
            LOG.debug("Could not send the final error of PG session {}", ctx.getConnectionId(), e);
        }
        ctx.setKilled();
        ctx.cleanup();
    }

    private void cleanupWhenIdle() {
        if (!draining.get()) {
            ctx.cleanup();
        }
    }

    private void killRunningQuery() {
        if (!ctx.isKilled() && ctx.getState().isRunning()) {
            ctx.kill(false, "client closed");
        }
        ctx.cleanup();
    }

    // ---- StatementRunner: the mirror of MySQLReadListener.handleRequest ------------------------------------

    /** Sends {@code sql} through {@code ConnectProcessor} as one {@code COM_QUERY}. */
    @Override
    public void run(String sql) throws Exception {
        byte[] text = sql.getBytes(StandardCharsets.UTF_8);
        byte[] packet = new byte[text.length + 1];
        packet[0] = COM_QUERY;
        System.arraycopy(text, 0, packet, 1, text.length);
        ctx.setThreadLocalInfo();
        CompatProcessor.processOnce(processor, 0, ByteBuffer.wrap(packet));
        if (ctx.isKilled() || isTerminated()) {
            ctx.stopAcceptQuery();
            ctx.cleanup();
        }
    }

    /** The same rule as {@code MySQLReadListener.isTerminated}. */
    private boolean isTerminated() {
        if (terminated) {
            return true;
        }
        StmtExecutor executor = processor.getExecutor();
        if (executor == null) {
            return false;
        }
        StatementBase lastStmt = executor.getParsedStmt();
        return GracefulExitFlag.isGracefulExit() && !SqlUtils.isPreQuerySQL(lastStmt);
    }
}
