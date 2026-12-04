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

import com.starrocks.pg.api.PgConfig;
import com.starrocks.pg.api.PgProtocolServer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * M0 stand-in for the PG listener, used by the PG main class while no {@link PgProtocolServer} is registered.
 * It speaks plain TCP only: it answers SSLRequest and GSSENCRequest with {@code N}, reads the StartupMessage and
 * replies with an ErrorResponse (SQLSTATE 0A000), then closes the connection.
 */
public class StubPgServer implements PgProtocolServer {
    public static final String MESSAGE = "fe-pg wire protocol is not built in this version";
    public static final String SQLSTATE = "0A000";

    private static final Logger LOG = LogManager.getLogger(StubPgServer.class);
    private static final int SSL_REQUEST = 80877103;
    private static final int GSS_ENC_REQUEST = 80877104;
    private static final int CANCEL_REQUEST = 80877102;
    private static final int MAX_STARTUP_LENGTH = 10_000;
    private static final int SOCKET_TIMEOUT_MS = 10_000;

    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    private volatile ServerSocket serverSocket;

    @Override
    public synchronized void start(PgConfig config) throws IOException {
        if (serverSocket != null) {
            return;
        }
        ServerSocket socket = new ServerSocket();
        socket.setReuseAddress(true);
        socket.bind(new InetSocketAddress(config.port()));
        serverSocket = socket;
        Thread acceptor = new Thread(() -> acceptLoop(socket), "pg-stub-acceptor");
        acceptor.setDaemon(true);
        acceptor.start();
        LOG.info("fe-pg stub listener bound to port {}", socket.getLocalPort());
    }

    /** The bound port; useful when the configured port is 0. */
    public int localPort() {
        ServerSocket s = serverSocket;
        return s == null ? -1 : s.getLocalPort();
    }

    @Override
    public synchronized void stop() {
        ServerSocket s = serverSocket;
        serverSocket = null;
        if (s == null) {
            return;
        }
        closeQuietly(s);
        clients.forEach(StubPgServer::closeQuietly);
        clients.clear();
    }

    private void acceptLoop(ServerSocket socket) {
        while (!socket.isClosed()) {
            try {
                Socket client = socket.accept();
                clients.add(client);
                Thread t = new Thread(() -> handle(client), "pg-stub-conn");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (!socket.isClosed()) {
                    LOG.warn("fe-pg stub accept failed", e);
                }
            }
        }
    }

    private void handle(Socket client) {
        try {
            client.setSoTimeout(SOCKET_TIMEOUT_MS);
            DataInputStream in = new DataInputStream(client.getInputStream());
            OutputStream out = client.getOutputStream();
            // At most SSLRequest and GSSENCRequest precede the StartupMessage; each is answered with 'N'.
            for (int i = 0; i < 3; i++) {
                int length = in.readInt();
                if (length < 8 || length > MAX_STARTUP_LENGTH) {
                    return;
                }
                int code = in.readInt();
                in.readFully(new byte[length - 8]);
                if (code == CANCEL_REQUEST) {
                    return;
                }
                if (code == SSL_REQUEST || code == GSS_ENC_REQUEST) {
                    out.write('N');
                    out.flush();
                    continue;
                }
                out.write(errorResponse());
                out.flush();
                return;
            }
        } catch (IOException e) {
            LOG.debug("fe-pg stub connection ended: {}", e.toString());
        } finally {
            clients.remove(client);
            closeQuietly(client);
        }
    }

    /** ErrorResponse: 'E', int32 length, then severity (S and V), SQLSTATE (C) and message (M) fields. */
    static byte[] errorResponse() {
        byte[] body = ("SFATAL\0VFATAL\0C" + SQLSTATE + "\0M" + MESSAGE + "\0\0").getBytes(StandardCharsets.UTF_8);
        ByteBuffer buf = ByteBuffer.allocate(5 + body.length);
        buf.put((byte) 'E').putInt(4 + body.length).put(body);
        return buf.array();
    }

    private static void closeQuietly(java.io.Closeable c) {
        try {
            c.close();
        } catch (IOException e) {
            LOG.debug("fe-pg stub close failed: {}", e.toString());
        }
    }
}
