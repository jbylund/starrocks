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

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * A cursor over one frontend message body. Every read is bounds-checked and throws {@link ProtocolViolation} on a
 * malformed message, which the connection turns into a {@code 08P01} fatal error.
 */
public final class PgInput {
    /** A message that does not follow the protocol (bad length, missing terminator, bad UTF-8). */
    public static final class ProtocolViolation extends RuntimeException {
        public ProtocolViolation(String message) {
            super(message);
        }
    }

    private final byte[] data;
    private int pos;
    private final int end;

    public PgInput(byte[] data) {
        this(data, 0, data.length);
    }

    public PgInput(byte[] data, int offset, int length) {
        this.data = data;
        this.pos = offset;
        this.end = offset + length;
    }

    public int remaining() {
        return end - pos;
    }

    public int int1() {
        need(1);
        return data[pos++] & 0xFF;
    }

    public int int2() {
        need(2);
        int v = ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
        pos += 2;
        return v;
    }

    /** Reads an unsigned 16-bit count, such as a parameter count. */
    public int uint2() {
        return int2();
    }

    public short sint2() {
        return (short) int2();
    }

    public int int4() {
        need(4);
        int v = ((data[pos] & 0xFF) << 24) | ((data[pos + 1] & 0xFF) << 16) | ((data[pos + 2] & 0xFF) << 8)
                | (data[pos + 3] & 0xFF);
        pos += 4;
        return v;
    }

    public byte[] bytes(int n) {
        if (n < 0) {
            throw new ProtocolViolation("negative length " + n);
        }
        need(n);
        byte[] out = new byte[n];
        System.arraycopy(data, pos, out, 0, n);
        pos += n;
        return out;
    }

    public byte[] rest() {
        return bytes(remaining());
    }

    /** A NUL-terminated UTF-8 string. */
    public String cstring() {
        int start = pos;
        while (pos < end && data[pos] != 0) {
            pos++;
        }
        if (pos >= end) {
            throw new ProtocolViolation("string is not terminated");
        }
        String s = decodeUtf8(data, start, pos - start);
        pos++;
        return s;
    }

    /** Strictly decodes UTF-8; malformed input is a protocol violation. */
    public static String decodeUtf8(byte[] b, int off, int n) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(b, off, n)).toString();
        } catch (CharacterCodingException e) {
            throw new ProtocolViolation("invalid byte sequence for encoding UTF8");
        }
    }

    private void need(int n) {
        if (n > end - pos) {
            throw new ProtocolViolation("message ends early: need " + n + " bytes, have " + (end - pos));
        }
    }
}
