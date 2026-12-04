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

import com.starrocks.pg.api.PgConfig;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.util.Map;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/** PEM loading (PKCS8 and PKCS1 keys), a real in-memory TLS 1.2 handshake, and the cleartext-on-plain refusal. */
public class PgTlsTest {
    private static Path resource(String name) throws Exception {
        return Path.of(PgTlsTest.class.getResource("/pg-tls/" + name).toURI());
    }

    private static void handshake(PgTls tls) throws Exception {
        SSLContext clientCtx = SSLContext.getInstance("TLSv1.2");
        clientCtx.init(null, new TrustManager[] {new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] c, String t) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] c, String t) {
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        } }, null);
        SSLEngine server = tls.newEngine();
        SSLEngine client = clientCtx.createSSLEngine();
        client.setUseClientMode(true);
        ByteBuffer c2s = ByteBuffer.allocate(64 * 1024);
        ByteBuffer s2c = ByteBuffer.allocate(64 * 1024);
        ByteBuffer cApp = ByteBuffer.allocate(64 * 1024);
        ByteBuffer sApp = ByteBuffer.allocate(64 * 1024);
        ByteBuffer empty = ByteBuffer.allocate(0);
        client.beginHandshake();
        server.beginHandshake();
        for (int i = 0; i < 200; i++) {
            pump(client, empty, c2s, s2c, cApp);
            pump(server, empty, s2c, c2s, sApp);
            if (done(client) && done(server)) {
                Assertions.assertEquals("TLSv1.2", client.getSession().getProtocol());
                return;
            }
        }
        Assertions.fail("handshake did not finish");
    }

    private static boolean done(SSLEngine e) {
        SSLEngineResult.HandshakeStatus s = e.getHandshakeStatus();
        return s == SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING;
    }

    /** Runs the engine as far as it can: tasks, wraps into {@code out}, unwraps from {@code in}. */
    private static void pump(SSLEngine e, ByteBuffer app, ByteBuffer out, ByteBuffer in, ByteBuffer appIn)
            throws Exception {
        while (true) {
            SSLEngineResult.HandshakeStatus st = e.getHandshakeStatus();
            if (st == SSLEngineResult.HandshakeStatus.NEED_TASK) {
                Runnable r;
                while ((r = e.getDelegatedTask()) != null) {
                    r.run();
                }
            } else if (st == SSLEngineResult.HandshakeStatus.NEED_WRAP) {
                e.wrap(app, out);
            } else if (st == SSLEngineResult.HandshakeStatus.NEED_UNWRAP) {
                in.flip();
                SSLEngineResult r = e.unwrap(in, appIn);
                in.compact();
                if (r.getStatus() == SSLEngineResult.Status.BUFFER_UNDERFLOW) {
                    return;
                }
            } else {
                return;
            }
        }
    }

    @Test
    public void loadsPkcs8KeyAndHandshakes() throws Exception {
        handshake(PgTls.load(resource("cert.pem"), resource("key-pkcs8.pem")));
    }

    @Test
    public void loadsPkcs1KeyAndHandshakes() throws Exception {
        handshake(PgTls.load(resource("cert.pem"), resource("key-pkcs1.pem")));
    }

    @Test
    public void unreadableOrMismatchedFilesFail() throws Exception {
        Assertions.assertThrows(Exception.class, () -> PgTls.load(resource("cert.pem"), resource("cert.pem")));
        Assertions.assertThrows(Exception.class,
                () -> PgTls.load(resource("key-pkcs8.pem"), resource("key-pkcs8.pem")));
        Assertions.assertThrows(Exception.class, () -> PgTls.load(Path.of("/no/such/cert.pem"), resource("cert.pem")));
    }

    @Test
    public void cleartextPasswordIsRefusedOnPlainConnectionsWhenTlsIsRequired() {
        PgConfig required = PgConfig.of(Map.of(PgConfig.PG_REQUIRE_TLS, "true"));
        PgConfig optional = PgConfig.of(Map.of(PgConfig.PG_REQUIRE_TLS, "false"));
        PgError refusal = PgStartup.tlsRefusal(required, false).orElseThrow();
        Assertions.assertEquals("28000", refusal.sqlState());
        Assertions.assertEquals("FATAL", refusal.severity());
        Assertions.assertTrue(PgStartup.tlsRefusal(required, true).isEmpty());
        Assertions.assertTrue(PgStartup.tlsRefusal(optional, false).isEmpty());
        Assertions.assertTrue(PgStartup.tlsRefusal(optional, true).isEmpty());
    }
}
