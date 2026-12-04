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

import com.starrocks.mysql.MysqlCapability;
import com.starrocks.pg.api.PgSession;
import com.starrocks.pg.api.PgSessionCarrier;
import com.starrocks.pg.wire.PgSessionImpl;
import com.starrocks.qe.ConnectContext;
import org.xnio.StreamConnection;

import java.security.MessageDigest;
import java.security.SecureRandom;

/**
 * The {@link ConnectContext} of a PG connection. It replaces the protected {@code mysqlChannel} with a
 * {@link PgChannel} on the same connection, and carries the {@link PgSessionImpl} and the cancel secret.
 */
public class PgConnectContext extends ConnectContext implements PgSessionCarrier {
    private static final SecureRandom RANDOM = new SecureRandom();

    private final PgChannel pgChannel;
    private final PgSessionImpl session;
    private final int secret;

    public PgConnectContext(StreamConnection connection) {
        super(connection);
        this.pgChannel = new PgChannel(connection);
        this.mysqlChannel = pgChannel;
        this.session = new PgSessionImpl(this);
        this.secret = RANDOM.nextInt();
    }

    public PgChannel pgChannel() {
        return pgChannel;
    }

    @Override
    public PgSession pgSession() {
        return session;
    }

    public PgSessionImpl session() {
        return session;
    }

    /** The key sent in BackendKeyData. */
    public int secret() {
        return secret;
    }

    /** Compares a CancelRequest key with this connection's, in constant time. */
    public boolean secretMatches(int candidate) {
        return MessageDigest.isEqual(toBytes(secret), toBytes(candidate));
    }

    private static byte[] toBytes(int v) {
        return new byte[] {(byte) (v >> 24), (byte) (v >> 16), (byte) (v >> 8), (byte) v};
    }

    /**
     * Pins the MySQL capability flags so the packet sequence {@link com.starrocks.pg.wire.ResultTranslator} reads
     * never varies: protocol 4.1 layouts, no CLIENT_DEPRECATE_EOF, no session tracking.
     */
    public void pinCapabilities() {
        MysqlCapability pinned = MysqlCapability.DEFAULT_CAPABILITY;
        setCapability(pinned);
        getSerializer().setCapability(pinned);
    }
}
