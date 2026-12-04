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

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Test helpers: builders for frontend messages and a reader for backend bytes. */
public final class Wire {
    private Wire() {
    }

    /** One backend message. */
    public record Msg(char type, byte[] body) {
        public String cstr(int offset) {
            int end = offset;
            while (body[end] != 0) {
                end++;
            }
            return new String(body, offset, end - offset, StandardCharsets.UTF_8);
        }

        public int int4(int offset) {
            return ((body[offset] & 0xFF) << 24) | ((body[offset + 1] & 0xFF) << 16) | ((body[offset + 2] & 0xFF) << 8)
                    | (body[offset + 3] & 0xFF);
        }

        public int int2(int offset) {
            return ((body[offset] & 0xFF) << 8) | (body[offset + 1] & 0xFF);
        }

        /** The value of an ErrorResponse or NoticeResponse field, such as 'C' or 'M'. */
        public String field(char code) {
            int i = 0;
            while (i < body.length && body[i] != 0) {
                char c = (char) body[i];
                int end = i + 1;
                while (body[end] != 0) {
                    end++;
                }
                if (c == code) {
                    return new String(body, i + 1, end - i - 1, StandardCharsets.UTF_8);
                }
                i = end + 1;
            }
            return null;
        }

        /** The text of column {@code col} of a DataRow, or null for NULL. */
        public String dataRowText(int col) {
            int n = int2(0);
            int p = 2;
            for (int i = 0; i < n; i++) {
                int len = int4(p);
                p += 4;
                if (i == col) {
                    return len < 0 ? null : new String(body, p, len, StandardCharsets.UTF_8);
                }
                p += Math.max(len, 0);
            }
            throw new IllegalArgumentException("no column " + col);
        }

        public byte[] dataRowBytes(int col) {
            int n = int2(0);
            int p = 2;
            for (int i = 0; i < n; i++) {
                int len = int4(p);
                p += 4;
                if (i == col) {
                    if (len < 0) {
                        return null;
                    }
                    byte[] b = new byte[len];
                    System.arraycopy(body, p, b, 0, len);
                    return b;
                }
                p += Math.max(len, 0);
            }
            throw new IllegalArgumentException("no column " + col);
        }
    }

    public static List<Msg> read(byte[] bytes) {
        List<Msg> out = new ArrayList<>();
        int p = 0;
        while (p < bytes.length) {
            char type = (char) bytes[p];
            int len = ((bytes[p + 1] & 0xFF) << 24) | ((bytes[p + 2] & 0xFF) << 16) | ((bytes[p + 3] & 0xFF) << 8)
                    | (bytes[p + 4] & 0xFF);
            byte[] body = new byte[len - 4];
            System.arraycopy(bytes, p + 5, body, 0, len - 4);
            out.add(new Msg(type, body));
            p += 1 + len;
        }
        return out;
    }

    /** The message types as a string, such as {@code TDDCZ}. */
    public static String types(List<Msg> msgs) {
        StringBuilder sb = new StringBuilder();
        for (Msg m : msgs) {
            sb.append(m.type());
        }
        return sb.toString();
    }

    // ---- frontend message builders -----------------------------------------------------------------------

    public static final class Buf {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        public Buf i1(int v) {
            out.write(v);
            return this;
        }

        public Buf i2(int v) {
            out.write(v >> 8);
            out.write(v);
            return this;
        }

        public Buf i4(int v) {
            i2(v >> 16);
            i2(v);
            return this;
        }

        public Buf cstr(String s) {
            byte[] b = s.getBytes(StandardCharsets.UTF_8);
            out.write(b, 0, b.length);
            out.write(0);
            return this;
        }

        public Buf bytes(byte[] b) {
            out.write(b, 0, b.length);
            return this;
        }

        public byte[] done() {
            return out.toByteArray();
        }
    }

    public static PgFrontendDecoder.Message msg(char type, byte[] body) {
        return new PgFrontendDecoder.Message(type, body);
    }

    public static PgFrontendDecoder.Message query(String sql) {
        return msg('Q', new Buf().cstr(sql).done());
    }

    public static PgFrontendDecoder.Message parse(String name, String sql, int... oids) {
        Buf b = new Buf().cstr(name).cstr(sql).i2(oids.length);
        for (int o : oids) {
            b.i4(o);
        }
        return msg('P', b.done());
    }

    /** A Bind with text parameters (null = SQL NULL) and the given result formats. */
    public static PgFrontendDecoder.Message bind(String portal, String stmt, String[] params, int... resultFormats) {
        Buf b = new Buf().cstr(portal).cstr(stmt).i2(0).i2(params.length);
        for (String p : params) {
            if (p == null) {
                b.i4(-1);
            } else {
                byte[] v = p.getBytes(StandardCharsets.UTF_8);
                b.i4(v.length).bytes(v);
            }
        }
        b.i2(resultFormats.length);
        for (int f : resultFormats) {
            b.i2(f);
        }
        return msg('B', b.done());
    }

    public static PgFrontendDecoder.Message bindBinary(String portal, String stmt, byte[][] params, int[] paramFormats,
                                                int... resultFormats) {
        Buf b = new Buf().cstr(portal).cstr(stmt).i2(paramFormats.length);
        for (int f : paramFormats) {
            b.i2(f);
        }
        b.i2(params.length);
        for (byte[] p : params) {
            if (p == null) {
                b.i4(-1);
            } else {
                b.i4(p.length).bytes(p);
            }
        }
        b.i2(resultFormats.length);
        for (int f : resultFormats) {
            b.i2(f);
        }
        return msg('B', b.done());
    }

    public static PgFrontendDecoder.Message describe(char kind, String name) {
        return msg('D', new Buf().i1(kind).cstr(name).done());
    }

    public static PgFrontendDecoder.Message execute(String portal, int maxRows) {
        return msg('E', new Buf().cstr(portal).i4(maxRows).done());
    }

    public static PgFrontendDecoder.Message close(char kind, String name) {
        return msg('C', new Buf().i1(kind).cstr(name).done());
    }

    public static PgFrontendDecoder.Message sync() {
        return msg('S', new byte[0]);
    }

    public static PgFrontendDecoder.Message flush() {
        return msg('H', new byte[0]);
    }

    public static PgFrontendDecoder.Message terminate() {
        return msg('X', new byte[0]);
    }
}
