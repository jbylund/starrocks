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

import com.starrocks.pg.api.PgColumn;
import com.starrocks.pg.api.PgCommandTag;
import com.starrocks.pg.api.PgSqlException;
import com.starrocks.pg.api.PgType;
import com.starrocks.pg.api.PgTypes;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongConsumer;

/**
 * The adapter's state machine: it reads the MySQL packets that {@code StmtExecutor} and
 * {@code ConnectProcessor.finalizeCommand} write for ONE statement, and writes the equivalent PG messages.
 *
 * <pre>
 * IDLE        00 -> OK       : CommandComplete (affected rows)
 *             FF -> ERR      : ErrorResponse
 *             n  -> column count n, go to COLDEFS
 * COLDEFS     n column definitions, then an EOF packet (FE, under 9 bytes). RowDescription goes out here.
 * ROWS        text rows (length-encoded strings, FB = NULL) -> DataRow
 *             FE -> EOF      : CommandComplete (row count)
 *             FF -> ERR      : ErrorResponse after the rows already sent
 * </pre>
 *
 * <p>Packet kinds are told apart by content, not by the capability flags, because {@code StmtExecutor} writes the
 * EOF after the column definitions whatever {@code CLIENT_DEPRECATE_EOF} says; the pinned capabilities decide only
 * the field layout of OK, EOF and ERR (protocol 4.1).
 *
 * <p>Not thread safe; one statement runs at a time per connection.
 */
public final class ResultTranslator {
    /** Rows held for a portal that is read in chunks ({@code Execute} with {@code max_rows > 0}). */
    public static final class PortalBuffer {
        private final java.util.ArrayDeque<byte[]> rows = new java.util.ArrayDeque<>();
        private final long limitBytes;
        private long bytes;
        private boolean overflowed;
        private boolean complete;
        private long totalRows;
        private long count;
        private boolean hadResultSet;
        /** The RowDescription message, kept when the statement ran with {@code sendRowDescription}. */
        private byte[] header;

        public PortalBuffer(long limitBytes) {
            this.limitBytes = limitBytes;
        }

        boolean add(byte[] dataRow) {
            if (bytes + dataRow.length > limitBytes) {
                overflowed = true;
                return false;
            }
            bytes += dataRow.length;
            rows.add(dataRow);
            totalRows++;
            return true;
        }

        public boolean overflowed() {
            return overflowed;
        }

        /** True once the statement finished and every row is in the buffer. */
        public boolean complete() {
            return complete;
        }

        public int size() {
            return rows.size();
        }

        public byte[] poll() {
            byte[] r = rows.poll();
            if (r != null) {
                bytes -= r.length;
            }
            return r;
        }

        /** The count the statement reported when it finished: affected rows, or the number of rows buffered. */
        public long count() {
            return count;
        }

        /** The captured RowDescription message, or null. */
        public byte[] header() {
            return header;
        }

        /** Whether the statement returned a result set, as opposed to an OK packet. */
        public boolean hadResultSet() {
            return hadResultSet;
        }

        void clear() {
            rows.clear();
            bytes = 0;
            totalRows = 0;
            count = 0;
            hadResultSet = false;
            overflowed = false;
            complete = false;
        }
    }

    /** How to translate one statement. */
    public static final class Exec {
        private final PgCommandTag tag;
        private final short[] resultFormats;
        private final List<PgColumn> described;
        private final boolean sendRowDescription;
        private final PortalBuffer capture;
        /** For the simple protocol: analyzed column types, asked for only when a column type is ambiguous. */
        private final java.util.function.Supplier<List<PgColumn>> resolver;

        /**
         * @param tag                the statement's command tag
         * @param resultFormats      format codes from Bind (empty = all text; one = all columns; else per column)
         * @param described          the column types from Describe, or null to derive them from the MySQL definitions
         * @param sendRowDescription true for the simple protocol; the extended protocol sends it from Describe
         * @param capture            when not null, DataRows are kept here instead of being sent
         */
        public Exec(PgCommandTag tag, short[] resultFormats, List<PgColumn> described, boolean sendRowDescription,
                    PortalBuffer capture) {
            this(tag, resultFormats, described, sendRowDescription, capture, null);
        }

        private Exec(PgCommandTag tag, short[] resultFormats, List<PgColumn> described, boolean sendRowDescription,
                     PortalBuffer capture, java.util.function.Supplier<List<PgColumn>> resolver) {
            this.resolver = resolver;
            this.tag = tag;
            this.resultFormats = resultFormats == null ? new short[0] : resultFormats;
            this.described = described;
            this.sendRowDescription = sendRowDescription;
            this.capture = capture;
        }

        public static Exec simple(PgCommandTag tag) {
            return new Exec(tag, new short[0], null, true, null);
        }

        /**
         * The simple protocol with a resolver: MySQL column definitions cannot tell JSON, ARRAY, MAP or STRUCT from
         * a CHAR column, so when one of those is possible {@code resolver} supplies the analyzed column types
         * (null when unavailable, and the definitions are used).
         */
        public static Exec simple(PgCommandTag tag, java.util.function.Supplier<List<PgColumn>> resolver) {
            return new Exec(tag, new short[0], null, true, null, resolver);
        }

        public static Exec simpleCursor(PgCommandTag tag, PortalBuffer capture,
                                        java.util.function.Supplier<List<PgColumn>> resolver) {
            return new Exec(tag, new short[0], null, true, capture, resolver);
        }
    }

    /** What happened to the statement. */
    public static final class Outcome {
        private final boolean failed;
        private final long rows;
        private final PgError error;

        Outcome(boolean failed, long rows, PgError error) {
            this.failed = failed;
            this.rows = rows;
            this.error = error;
        }

        public boolean failed() {
            return failed;
        }

        public long rows() {
            return rows;
        }

        public PgError error() {
            return error;
        }
    }

    private enum State {
        IDLE, COLDEFS, AWAIT_EOF, ROWS, DONE
    }

    private static final int MYSQL_TINY = 1;
    private static final int MYSQL_SHORT = 2;
    private static final int MYSQL_LONG = 3;
    private static final int MYSQL_FLOAT = 4;
    private static final int MYSQL_DOUBLE = 5;
    private static final int MYSQL_LONGLONG = 8;
    private static final int MYSQL_INT24 = 9;
    private static final int MYSQL_DATE = 10;
    private static final int MYSQL_TIME = 11;
    private static final int MYSQL_DATETIME = 12;
    private static final int MYSQL_TIMESTAMP = 7;
    private static final int MYSQL_DECIMAL = 0;
    private static final int MYSQL_NEWDECIMAL = 246;
    private static final int MYSQL_BLOB_MIN = 249;
    private static final int MYSQL_BLOB_MAX = 252;
    private static final int MYSQL_STRING = 254;
    private static final int CHARSET_BINARY = 63;
    private static final int LARGEINT_LENGTH = 40;

    private final PgOutput out;
    private final PgOutput scratch = new PgOutput((b, o, l) -> {
        throw new IllegalStateException("scratch output is never flushed");
    });
    private LongConsumer rowCounter = n -> { };

    private Exec exec;
    private State state = State.DONE;
    private long rows;
    private boolean failed;
    private boolean suppressed;
    private PgError error;
    private int expectedCols;
    private List<MysqlColumn> mysqlColumns;
    private Col[] cols;

    public ResultTranslator(PgOutput out) {
        this.out = out;
    }

    /** Called with the number of DataRows after each statement, for {@code pg_adapter_rows_total}. */
    public void setRowCounter(LongConsumer counter) {
        this.rowCounter = counter;
    }

    /** Starts a statement. */
    public void begin(Exec e) {
        this.exec = e;
        this.state = State.IDLE;
        this.rows = 0;
        this.failed = false;
        this.suppressed = false;
        this.error = null;
        this.mysqlColumns = null;
        this.cols = null;
        if (e.capture != null) {
            e.capture.clear();
        }
        out.mark();
    }

    /** Whether a statement is in progress. */
    public boolean active() {
        return exec != null && state != State.DONE;
    }

    /**
     * The statement is being executed again (a retry): forget what was translated and drop what was not yet sent.
     * Mirrors {@code MysqlChannel.reset()}.
     */
    public void reset() {
        if (exec == null) {
            return;
        }
        out.rewind();
        scratch.discard();
        state = State.IDLE;
        rows = 0;
        failed = false;
        suppressed = false;
        error = null;
        mysqlColumns = null;
        cols = null;
        if (exec.capture != null) {
            exec.capture.clear();
        }
    }

    /** Translates one MySQL packet (the payload, without the 4-byte header). The buffer is consumed. */
    public void onPacket(ByteBuffer packet) throws IOException {
        byte[] a;
        int off;
        int len = packet.remaining();
        if (packet.hasArray()) {
            a = packet.array();
            off = packet.arrayOffset() + packet.position();
        } else {
            a = new byte[len];
            packet.duplicate().get(a);
            off = 0;
        }
        packet.position(packet.limit());
        onPacket(a, off, len);
    }

    public void onPacket(byte[] a, int off, int len) throws IOException {
        if (exec == null || state == State.DONE || suppressed) {
            return;
        }
        if (len == 0) {
            fail(PgError.error("XX000", "adapter received an empty MySQL packet"));
            return;
        }
        int first = a[off] & 0xFF;
        switch (state) {
            case IDLE:
                if (first == 0x00) {
                    onOk(a, off, len);
                } else if (first == 0xFF) {
                    onErr(a, off, len);
                } else if (first == 0xFE && len < 9) {
                    complete(0);
                } else {
                    startColumns(a, off, len);
                }
                break;
            case COLDEFS:
                addColumn(a, off, len);
                if (mysqlColumns.size() == expectedCols) {
                    state = State.AWAIT_EOF;
                }
                break;
            case AWAIT_EOF:
                if (first == 0xFE && len < 9) {
                    enterRows();
                } else if (first == 0xFF) {
                    onErr(a, off, len);
                } else {
                    // no EOF between the definitions and the rows (CLIENT_DEPRECATE_EOF)
                    enterRows();
                    if (!suppressed) {
                        row(a, off, len);
                    }
                }
                break;
            case ROWS:
                if (first == 0xFF) {
                    onErr(a, off, len);
                } else if (first == 0xFE && len < 9) {
                    complete(rows);
                } else {
                    row(a, off, len);
                }
                break;
            default:
                break;
        }
    }

    /** Ends the statement, after {@code processOnce} returned. */
    public Outcome finish() {
        if (exec != null && state != State.DONE && !suppressed) {
            if (state == State.IDLE) {
                // the processor wrote nothing: a command with no response packet
                complete(0);
            } else {
                fail(PgError.error("XX000", "the result of the statement ended before its last row"));
            }
        }
        state = State.DONE;
        if (rows > 0) {
            rowCounter.accept(rows);
        }
        if (exec != null && exec.capture != null) {
            exec.capture.complete = !failed;
        }
        return new Outcome(failed, rows, error);
    }

    // ---- packets -------------------------------------------------------------------------------------------

    private void onOk(byte[] a, int off, int len) {
        long[] cur = {off + 1L};
        long affected = lenenc(a, cur, off + len);
        complete(affected);
    }

    private void onErr(byte[] a, int off, int len) {
        int code = len >= 3 ? (a[off + 1] & 0xFF) | ((a[off + 2] & 0xFF) << 8) : 0;
        int p = off + 3;
        String mysqlState = null;
        if (p < off + len && a[p] == '#' && p + 6 <= off + len) {
            mysqlState = new String(a, p + 1, 5, StandardCharsets.US_ASCII);
            p += 6;
        }
        String message = new String(a, p, off + len - p, StandardCharsets.UTF_8);
        fail(PgError.fromMysqlError(code, mysqlState, message));
    }

    private void complete(long count) {
        if (exec.capture != null) {
            // a chunked portal sends CommandComplete after its last chunk, so keep the count for the handler
            exec.capture.count = count;
            exec.capture.hadResultSet = cols != null;
        } else {
            out.begin('C').cstring(exec.tag.render(count)).end();
        }
        state = State.DONE;
    }

    private void fail(PgError e) {
        if (exec != null && exec.capture != null) {
            exec.capture.clear();
        }
        e.writeTo(out, 'E');
        failed = true;
        error = e;
        state = State.DONE;
    }

    private void suppress(PgError e) {
        fail(e);
        suppressed = true;
    }

    private void startColumns(byte[] a, int off, int len) {
        long[] cur = {off};
        long n = lenenc(a, cur, off + len);
        if (n <= 0 || n > 65535) {
            fail(PgError.error("XX000", "adapter received an unexpected MySQL packet starting with "
                    + Integer.toHexString(a[off] & 0xFF)));
            return;
        }
        expectedCols = (int) n;
        mysqlColumns = new ArrayList<>(expectedCols);
        state = State.COLDEFS;
    }

    private void addColumn(byte[] a, int off, int len) {
        int end = off + len;
        long[] cur = {off};
        String[] names = new String[6];
        for (int i = 0; i < 6; i++) {
            long l = lenenc(a, cur, end);
            int start = (int) cur[0];
            int n = (int) Math.max(0, Math.min(l, end - start));
            names[i] = new String(a, start, n, StandardCharsets.UTF_8);
            cur[0] = (long) start + n;
        }
        lenenc(a, cur, end);   // the 0x0c length of the fixed part
        int p = (int) cur[0];
        if (p + 12 > end) {
            fail(PgError.error("XX000", "adapter received a truncated MySQL column definition"));
            return;
        }
        int charset = (a[p] & 0xFF) | ((a[p + 1] & 0xFF) << 8);
        long length = (a[p + 2] & 0xFFL) | ((a[p + 3] & 0xFFL) << 8) | ((a[p + 4] & 0xFFL) << 16)
                | ((a[p + 5] & 0xFFL) << 24);
        int type = a[p + 6] & 0xFF;
        int decimals = a[p + 9] & 0xFF;
        mysqlColumns.add(new MysqlColumn(names[4], type, charset, length, decimals, names[3], names[1]));
    }

    private void enterRows() {
        cols = new Col[mysqlColumns.size()];
        List<PgColumn> resolved = null;
        if (exec.described == null && exec.resolver != null) {
            for (MysqlColumn m : mysqlColumns) {
                if (isAmbiguous(m)) {
                    resolved = exec.resolver.get();
                    break;
                }
            }
            if (resolved != null && resolved.size() != cols.length) {
                resolved = null;
            }
        }
        boolean described = exec.described != null && exec.described.size() == cols.length;
        for (int i = 0; i < cols.length; i++) {
            MysqlColumn m = mysqlColumns.get(i);
            PgColumn pc;
            if (described) {
                pc = exec.described.get(i);
            } else if (resolved != null && isAmbiguous(m)) {
                pc = new PgColumn(m.name, resolved.get(i).type(), resolved.get(i).typmod(), 0, (short) 0);
            } else {
                pc = derive(m);
            }
            int fmt = formatOf(i);
            if (fmt == 1 && !PgValues.supportsBinaryResult(pc.type().oid())) {
                suppress(PgError.error("0A000", "binary format is not supported for the type " + pc.type().name()
                        + " of column \"" + pc.name() + "\""));
                return;
            }
            cols[i] = new Col(m.name, pc, fmt);
        }
        if (exec.sendRowDescription) {
            PgOutput o = exec.capture != null ? scratch : out;
            o.begin('T').int2(cols.length);
            for (Col c : cols) {
                o.cstring(c.name).int4(c.column.tableOid()).int2(c.column.attnum()).int4(c.column.type().oid())
                        .int2(c.column.type().len()).int4(c.column.typmod()).int2(c.format);
            }
            o.end();
            if (exec.capture != null) {
                exec.capture.header = scratch.peek();
                scratch.discard();
            }
        }
        state = State.ROWS;
    }

    /** A STRING column that may be JSON, ARRAY, MAP, STRUCT or CHAR: the definition cannot tell. */
    private static boolean isAmbiguous(MysqlColumn m) {
        // DATETIME too: a catalog column declared timestamptz is a DATETIME to StarRocks (see PgDeclaredTypes)
        return m.type == MYSQL_STRING && m.charset != CHARSET_BINARY && m.length != LARGEINT_LENGTH
                || m.type == MYSQL_DATETIME;
    }

    private int formatOf(int i) {
        short[] f = exec.resultFormats;
        if (f.length == 0) {
            return 0;
        }
        if (f.length == 1) {
            return f[0];
        }
        return i < f.length ? f[i] : 0;
    }

    /** The PG type for a MySQL column definition, as far as the definition tells. */
    static PgColumn derive(MysqlColumn m) {
        PgType t;
        int typmod = PgTypes.NO_TYPMOD;
        switch ((int) m.type) {
            case MYSQL_TINY:
                t = m.length == 1 ? PgTypes.BOOL : PgTypes.INT2;
                break;
            case MYSQL_SHORT:
                t = PgTypes.INT2;
                break;
            case MYSQL_LONG:
            case MYSQL_INT24:
                t = PgTypes.INT4;
                break;
            case MYSQL_LONGLONG:
                t = PgTypes.INT8;
                break;
            case MYSQL_FLOAT:
                t = PgTypes.FLOAT4;
                break;
            case MYSQL_DOUBLE:
                t = PgTypes.FLOAT8;
                break;
            case MYSQL_DECIMAL:
            case MYSQL_NEWDECIMAL:
                t = PgTypes.NUMERIC;
                int precision = (int) m.length - 3 - (m.decimals > 0 ? 1 : 0);
                if (precision > 0 && precision <= 76 && m.decimals <= precision) {
                    typmod = ((precision << 16) | m.decimals) + 4;
                }
                break;
            case MYSQL_DATE:
                t = PgTypes.DATE;
                break;
            case MYSQL_DATETIME:
            case MYSQL_TIMESTAMP:
                t = PgTypes.TIMESTAMP;
                break;
            case MYSQL_TIME:
                t = PgTypes.TIME;
                break;
            default:
                if (m.type >= MYSQL_BLOB_MIN && m.type <= MYSQL_BLOB_MAX && m.charset == CHARSET_BINARY) {
                    t = PgTypes.BYTEA;
                } else if (m.type == MYSQL_STRING && m.length == LARGEINT_LENGTH && m.charset != CHARSET_BINARY) {
                    t = PgTypes.NUMERIC;   // LARGEINT is the only 40-byte (not a multiple of 3) utf8 STRING column
                } else {
                    t = PgTypes.TEXT;
                }
                break;
        }
        return new PgColumn(m.name, t, typmod, 0, (short) 0);
    }

    // ---- rows ----------------------------------------------------------------------------------------------

    private void row(byte[] a, int off, int len) throws IOException {
        int end = off + len;
        PgOutput o = exec.capture != null ? scratch : out;
        o.begin('D').int2(cols.length);
        long[] cur = {off};
        for (Col c : cols) {
            int p = (int) cur[0];
            if (p >= end) {
                o.abortMessage();
                suppress(PgError.error("XX000", "adapter received a MySQL row with too few columns"));
                return;
            }
            if ((a[p] & 0xFF) == 0xFB) {
                o.int4(-1);
                cur[0] = p + 1L;
                continue;
            }
            long l = lenenc(a, cur, end);
            int start = (int) cur[0];
            if (l < 0 || start + l > end) {
                o.abortMessage();
                suppress(PgError.error("XX000", "adapter received a malformed MySQL row"));
                return;
            }
            int n = (int) l;
            cur[0] = (long) start + n;
            int oid = c.column.type().oid();
            if (oid == 2278) {   // void (pg_sleep): the value carries no information
                o.int4(-1);
                continue;
            }
            if (c.format == 1) {
                byte[] v;
                try {
                    v = PgValues.toPgBinary(oid, a, start, n);
                } catch (PgSqlException e) {
                    o.abortMessage();
                    suppress(PgError.of(e));
                    return;
                }
                o.int4(v.length).bytes(v);
            } else {
                boolean convert = oid == 16 || oid == 17 || PgTypes.elementOid(oid) != 0;
                byte[] v = convert ? PgValues.toPgText(oid, a, start, n) : null;
                if (v == null) {
                    o.int4(n).bytes(a, start, n);
                } else {
                    o.int4(v.length).bytes(v);
                }
            }
        }
        o.end();
        rows++;
        if (exec.capture != null) {
            byte[] msg = scratch.peek();
            scratch.discard();
            if (!exec.capture.add(msg)) {
                suppress(PgError.error("54000", "the result of the portal exceeds pg_portal_buffer_bytes; "
                        + "fetch it without max_rows or raise the limit"));
            }
        } else {
            out.flushIfLarge();
        }
    }

    /** Reads a length-encoded integer at {@code cur[0]} and advances it. Returns -1 for NULL (0xFB). */
    private static long lenenc(byte[] a, long[] cur, int end) {
        int p = (int) cur[0];
        if (p >= end) {
            return -1;
        }
        int b = a[p] & 0xFF;
        if (b < 0xFB) {
            cur[0] = p + 1L;
            return b;
        }
        if (b == 0xFB) {
            cur[0] = p + 1L;
            return -1;
        }
        int width = b == 0xFC ? 2 : b == 0xFD ? 3 : 8;
        if (p + 1 + width > end) {
            cur[0] = end;
            return -1;
        }
        long v = 0;
        for (int i = width - 1; i >= 0; i--) {
            v = (v << 8) | (a[p + 1 + i] & 0xFFL);
        }
        cur[0] = p + 1L + width;
        return v;
    }

    /** One column definition from the MySQL packet stream. */
    static final class MysqlColumn {
        final String name;
        final long type;
        final int charset;
        final long length;
        final int decimals;
        final String table;
        final String schema;

        MysqlColumn(String name, long type, int charset, long length, int decimals, String table, String schema) {
            this.name = name;
            this.type = type;
            this.charset = charset;
            this.length = length;
            this.decimals = decimals;
            this.table = table;
            this.schema = schema;
        }
    }

    private static final class Col {
        final String name;
        final PgColumn column;
        final int format;

        Col(String name, PgColumn column, int format) {
            this.name = name;
            this.column = column;
            this.format = format;
        }
    }
}
