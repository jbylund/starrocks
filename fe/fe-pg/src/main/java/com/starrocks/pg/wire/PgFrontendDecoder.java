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
import java.util.Arrays;

/**
 * Splits the client byte stream into regular messages ({@code type byte, int32 length, body}). The startup phase,
 * whose packets have no type byte, is read by {@link com.starrocks.pg.wire.adapter.PgChannel} with blocking reads.
 *
 * <p>Not thread safe. A message whose declared length is below 4 or above {@code maxBodyBytes} is a protocol
 * violation, so a hostile length cannot make the FE allocate gigabytes.
 */
public final class PgFrontendDecoder {
    /** One decoded message. */
    public record Message(char type, byte[] body) {
    }

    private final int maxBodyBytes;
    private byte[] buf = new byte[8192];
    private int start;
    private int end;

    public PgFrontendDecoder(int maxBodyBytes) {
        this.maxBodyBytes = maxBodyBytes;
    }

    public void feed(ByteBuffer in) {
        int n = in.remaining();
        if (n == 0) {
            return;
        }
        if (end + n > buf.length) {
            int live = end - start;
            if (live + n <= buf.length) {
                System.arraycopy(buf, start, buf, 0, live);
            } else {
                byte[] bigger = new byte[Math.max(buf.length * 2, live + n)];
                System.arraycopy(buf, start, bigger, 0, live);
                buf = bigger;
            }
            start = 0;
            end = live;
        }
        in.get(buf, end, n);
        end += n;
    }

    public void feed(byte[] bytes) {
        feed(ByteBuffer.wrap(bytes));
    }

    /** The next complete message, or {@code null} when more bytes are needed. */
    public Message poll() {
        if (end - start < 5) {
            return null;
        }
        char type = (char) (buf[start] & 0xFF);
        int len = ((buf[start + 1] & 0xFF) << 24) | ((buf[start + 2] & 0xFF) << 16) | ((buf[start + 3] & 0xFF) << 8)
                | (buf[start + 4] & 0xFF);
        if (len < 4) {
            throw new PgInput.ProtocolViolation("invalid message length " + len);
        }
        int body = len - 4;
        if (body > maxBodyBytes) {
            throw new PgInput.ProtocolViolation("message of " + body + " bytes exceeds the limit of " + maxBodyBytes);
        }
        if (end - start < 5 + body) {
            return null;
        }
        byte[] data = Arrays.copyOfRange(buf, start + 5, start + 5 + body);
        start += 5 + body;
        if (start == end) {
            start = 0;
            end = 0;
        }
        return new Message(type, data);
    }

    /** Bytes received and not yet returned by {@link #poll()}. */
    public int pending() {
        return end - start;
    }
}
