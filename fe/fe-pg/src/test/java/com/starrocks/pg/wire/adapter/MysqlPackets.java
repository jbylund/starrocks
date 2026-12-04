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

import com.starrocks.common.ErrorCode;
import com.starrocks.mysql.MysqlCapability;
import com.starrocks.mysql.MysqlEofPacket;
import com.starrocks.mysql.MysqlErrPacket;
import com.starrocks.mysql.MysqlOkPacket;
import com.starrocks.mysql.MysqlPacket;
import com.starrocks.mysql.MysqlSerializer;
import com.starrocks.qe.QueryState;
import com.starrocks.type.Type;

import java.nio.ByteBuffer;

/**
 * Builds the MySQL packets with the real core classes, so the translator tests use exactly the bytes that
 * {@code StmtExecutor} and {@code ConnectProcessor.finalizeCommand} produce for the pinned capability flags.
 */
public final class MysqlPackets {
    private final MysqlCapability capability;

    public MysqlPackets(MysqlCapability capability) {
        this.capability = capability;
    }

    /** The configuration {@code PgConnectContext.pinCapabilities()} pins. */
    public static MysqlPackets pinned() {
        return new MysqlPackets(MysqlCapability.DEFAULT_CAPABILITY);
    }

    private MysqlSerializer serializer() {
        return MysqlSerializer.newInstance(capability);
    }

    public ByteBuffer columnCount(int n) {
        MysqlSerializer s = serializer();
        s.writeVInt(n);
        return s.toByteBuffer();
    }

    public ByteBuffer columnDef(String name, Type type) {
        MysqlSerializer s = serializer();
        s.writeField(name, type);
        return s.toByteBuffer();
    }

    public ByteBuffer eof() {
        MysqlSerializer s = serializer();
        new MysqlEofPacket(new QueryState()).writeTo(s);
        return s.toByteBuffer();
    }

    /** A text row; a null value is the NULL marker 0xFB. */
    public ByteBuffer row(String... values) {
        MysqlSerializer s = serializer();
        for (String v : values) {
            if (v == null) {
                s.writeNull();
            } else {
                s.writeLenEncodedString(v);
            }
        }
        return s.toByteBuffer();
    }

    public ByteBuffer rowBytes(byte[]... values) {
        MysqlSerializer s = serializer();
        for (byte[] v : values) {
            if (v == null) {
                s.writeNull();
            } else {
                s.writeVInt(v.length);
                s.writeBytes(v);
            }
        }
        return s.toByteBuffer();
    }

    public ByteBuffer ok(long affectedRows) {
        QueryState state = new QueryState();
        state.setOk(affectedRows, 0, "");
        return write(new MysqlOkPacket(state));
    }

    public ByteBuffer err(ErrorCode code, String message) {
        QueryState state = new QueryState();
        state.setErrorCode(code);
        state.setError(message);
        return write(new MysqlErrPacket(state));
    }

    /** An ERR packet with no error code, as analyzer errors arrive: code 1064, SQLSTATE HY000. */
    public ByteBuffer err(String message) {
        QueryState state = new QueryState();
        state.setError(message);
        return write(new MysqlErrPacket(state));
    }

    private ByteBuffer write(MysqlPacket packet) {
        MysqlSerializer s = serializer();
        packet.writeTo(s);
        return s.toByteBuffer();
    }
}
