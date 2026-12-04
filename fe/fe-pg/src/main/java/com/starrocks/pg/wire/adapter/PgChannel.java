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

import com.starrocks.mysql.MysqlChannel;
import com.starrocks.mysql.ssl.SSLChannel;
import com.starrocks.mysql.ssl.SSLChannelImp;
import com.starrocks.mysql.ssl.SSLContextLoader;
import com.starrocks.pg.wire.PgOutput;
import com.starrocks.pg.wire.ResultTranslator;
import com.starrocks.qe.ConnectContext;
import com.starrocks.qe.ConnectProcessor;
import org.xnio.ChannelListener;
import org.xnio.StreamConnection;
import org.xnio.conduits.ConduitStreamSourceChannel;

import java.io.IOException;
import java.nio.ByteBuffer;
import javax.net.ssl.SSLEngine;

/**
 * The channel {@code ConnectProcessor} and {@code StmtExecutor} write to. It overrides the MySQL packet writers so
 * that each packet goes to the {@link ResultTranslator} instead of the socket, and it owns the PG output buffer and
 * the blocking reads of the startup phase.
 *
 * <p>This class is the part of the adapter that must subclass {@link MysqlChannel}; the logic lives in
 * {@code com.starrocks.pg.wire}.
 */
public class PgChannel extends MysqlChannel {
    private final StreamConnection connection;
    private final PgOutput output;
    private final ResultTranslator translator;
    private SSLChannel tls;

    public PgChannel(StreamConnection connection) {
        super(connection);
        this.connection = connection;
        this.output = new PgOutput(this::writeNet);
        this.translator = new ResultTranslator(output);
    }

    public PgOutput output() {
        return output;
    }

    public ResultTranslator translator() {
        return translator;
    }

    /** The peer as host:port, for logs. */
    public String remoteAddress() {
        return getRemoteHostPortString();
    }

    public boolean isTls() {
        return tls != null;
    }

    // ---- network ---------------------------------------------------------------------------------------

    private void writeNet(byte[] bytes, int offset, int length) throws IOException {
        ByteBuffer buf = ByteBuffer.wrap(bytes, offset, length);
        if (tls != null) {
            tls.write(buf);
        } else {
            realNetSend(buf);
        }
        isSend = true;
    }

    @Override
    public void setSSLChannel(SSLChannel sslChannel) {
        this.tls = sslChannel;
        super.setSSLChannel(sslChannel);
    }

    /** Runs the TLS handshake with {@code engine} as {@code SSLChannelImp} does for MySQL. */
    public boolean enableTls(SSLEngine engine) throws IOException {
        SSLChannel channel = new SSLChannelImp(engine, this);
        if (!channel.init()) {
            return false;
        }
        setSSLChannel(channel);
        return true;
    }

    /** An engine for the FE's SSL keystore ({@code ssl_keystore_location}), or null when none is configured. */
    public static SSLEngine feKeystoreEngine() {
        return SSLContextLoader.getSslContext() == null ? null : SSLContextLoader.newServerEngine();
    }

    /** Blocking read of exactly {@code n} bytes; null when the client closed the connection first. */
    public byte[] readFully(int n) throws IOException {
        ByteBuffer dst = ByteBuffer.allocate(n);
        int got = readAll(dst);
        return got == n ? dst.array() : null;
    }

    /** Blocking write of bytes outside any message, such as the single byte answer to SSLRequest. */
    public void writeNow(byte[] bytes) throws IOException {
        writeNet(bytes, 0, bytes.length);
    }

    /** Starts the non-blocking read loop with the given listener. */
    public void startReading(ChannelListener<ConduitStreamSourceChannel> listener) {
        connection.getSourceChannel().setReadListener(listener);
        connection.getSourceChannel().resumeReads();
    }

    // ---- the MySQL packet interface that StmtExecutor and ConnectProcessor call -----------------------------

    @Override
    public void sendOnePacket(ByteBuffer packet) throws IOException {
        translator.onPacket(packet);
    }

    @Override
    public void sendAndFlush(ByteBuffer packet) throws IOException {
        translator.onPacket(packet);
    }

    /** Nothing to do: PG bytes are flushed by the protocol handler at ReadyForQuery, Sync and Flush. */
    @Override
    public void flush() {
    }

    @Override
    public void initBuffer(int bufferSize) {
    }

    @Override
    public boolean isSendBufferNull() {
        return false;
    }

    /** {@code StmtExecutor} calls this before it (re)runs a statement: drop what was not yet sent. */
    @Override
    public void reset() {
        isSend = false;
        translator.reset();
    }

    @Override
    public void startAcceptQuery(ConnectContext connectContext, ConnectProcessor connectProcessor) {
        throw new UnsupportedOperationException("PG connections install their own read listener");
    }
}
