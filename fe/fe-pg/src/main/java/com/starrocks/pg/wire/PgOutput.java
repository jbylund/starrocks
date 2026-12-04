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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Builds backend (server to client) messages in a growable buffer, and hands the bytes to a {@link Sink} on
 * {@link #flush()}. One instance per connection; not thread safe, because one connection runs one message at a time.
 *
 * <p>Usage: {@code begin('Z'); int1('I'); end();}. Length fields are patched in {@link #end()}.
 */
public final class PgOutput {
    /** Where flushed bytes go: the socket in production, a byte array in tests. */
    public interface Sink {
        void write(byte[] bytes, int offset, int length) throws IOException;
    }

    /** Flush automatically once this many bytes are buffered, so a large result does not sit in memory. */
    public static final int AUTO_FLUSH_BYTES = 64 * 1024;

    private final Sink sink;
    private byte[] buf = new byte[4096];
    private int len;
    private int messageStart = -1;
    private int mark;
    private boolean markValid;

    public PgOutput(Sink sink) {
        this.sink = sink;
    }

    /** Starts a message with the given type byte. */
    public PgOutput begin(char type) {
        if (messageStart >= 0) {
            throw new IllegalStateException("message already open");
        }
        ensure(5);
        messageStart = len;
        buf[len++] = (byte) type;
        len += 4;
        return this;
    }

    /** Ends the open message and patches its length. */
    public PgOutput end() {
        if (messageStart < 0) {
            throw new IllegalStateException("no open message");
        }
        int msgLen = len - messageStart - 1;
        putInt(messageStart + 1, msgLen);
        messageStart = -1;
        return this;
    }

    /** Writes a single byte that is not a message, such as the reply to SSLRequest. */
    public PgOutput rawByte(int b) {
        ensure(1);
        buf[len++] = (byte) b;
        return this;
    }

    public PgOutput int1(int v) {
        ensure(1);
        buf[len++] = (byte) v;
        return this;
    }

    public PgOutput int2(int v) {
        ensure(2);
        buf[len++] = (byte) (v >> 8);
        buf[len++] = (byte) v;
        return this;
    }

    public PgOutput int4(int v) {
        ensure(4);
        putInt(len, v);
        len += 4;
        return this;
    }

    public PgOutput int8(long v) {
        int4((int) (v >> 32));
        int4((int) v);
        return this;
    }

    public PgOutput bytes(byte[] b) {
        return bytes(b, 0, b.length);
    }

    public PgOutput bytes(byte[] b, int off, int n) {
        ensure(n);
        System.arraycopy(b, off, buf, len, n);
        len += n;
        return this;
    }

    /** A NUL-terminated UTF-8 string. */
    public PgOutput cstring(String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        ensure(b.length + 1);
        System.arraycopy(b, 0, buf, len, b.length);
        len += b.length;
        buf[len++] = 0;
        return this;
    }

    /** Drops the open message, if any, keeping everything before it. */
    public void abortMessage() {
        if (messageStart >= 0) {
            len = messageStart;
            messageStart = -1;
        }
    }

    /**
     * Remembers the current end of the buffer. {@link #rewind()} returns to it, as long as nothing has been
     * flushed in between. {@code StmtExecutor} retries a statement by resetting the channel before it sends any
     * result, and the adapter must drop the partial output of the failed attempt the same way.
     */
    public void mark() {
        mark = len;
        markValid = true;
    }

    /** Returns to the last {@link #mark()}; false when a flush happened since, so the bytes are already gone. */
    public boolean rewind() {
        if (!markValid) {
            return false;
        }
        len = mark;
        messageStart = -1;
        return true;
    }

    /** Bytes buffered and not yet flushed. */
    public int buffered() {
        return len;
    }

    /** Flushes when more than {@link #AUTO_FLUSH_BYTES} are buffered and no message is open. */
    public void flushIfLarge() throws IOException {
        if (messageStart < 0 && len >= AUTO_FLUSH_BYTES) {
            flush();
        }
    }

    public void flush() throws IOException {
        if (messageStart >= 0) {
            throw new IllegalStateException("flush inside a message");
        }
        if (len == 0) {
            return;
        }
        int n = len;
        len = 0;
        markValid = false;
        sink.write(buf, 0, n);
        if (buf.length > (1 << 20)) {
            buf = new byte[4096];
        }
    }

    /** Drops everything buffered, including an open message. */
    public void discard() {
        len = 0;
        messageStart = -1;
    }

    /** A copy of the buffered bytes, for tests. */
    public byte[] peek() {
        return Arrays.copyOf(buf, len);
    }

    private void putInt(int pos, int v) {
        buf[pos] = (byte) (v >> 24);
        buf[pos + 1] = (byte) (v >> 16);
        buf[pos + 2] = (byte) (v >> 8);
        buf[pos + 3] = (byte) v;
    }

    private void ensure(int extra) {
        if (len + extra > buf.length) {
            buf = Arrays.copyOf(buf, Math.max(buf.length * 2, len + extra));
        }
    }
}
