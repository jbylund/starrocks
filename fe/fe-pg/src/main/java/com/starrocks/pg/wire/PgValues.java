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

import com.starrocks.pg.api.PgSqlException;
import com.starrocks.pg.api.PgTypes;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

/**
 * Value conversions at the wire boundary.
 *
 * <ul>
 *   <li>Results, text format: MySQL text to PG text ({@code 1} to {@code t}, raw bytes to {@code \x} hex).</li>
 *   <li>Results, binary format: MySQL text to PG binary for bool, int2, int4, int8, float4, float8, date and
 *       timestamp, plus the string types, whose binary form is the UTF-8 bytes.</li>
 *   <li>Parameters: PG binary or text to a canonical text value for {@link PgLiteralFormatter}.</li>
 * </ul>
 */
public final class PgValues {
    private static final LocalDate PG_EPOCH_DATE = LocalDate.of(2000, 1, 1);
    private static final LocalDateTime PG_EPOCH = LocalDateTime.of(2000, 1, 1, 0, 0);
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private PgValues() {
    }

    /** Whether a result column of this type can be sent in binary format. */
    public static boolean supportsBinaryResult(int oid) {
        switch (oid) {
            case 16:    // bool
            case 21:    // int2
            case 23:    // int4
            case 20:    // int8
            case 700:   // float4
            case 701:   // float8
            case 1082:  // date
            case 1114:  // timestamp
            case 25:    // text
            case 1043:  // varchar
            case 1042:  // bpchar
            case 19:    // name
            case 114:   // json
            case 17:    // bytea
            case 705:   // unknown
            case 1700:  // numeric
            case 3802:  // jsonb: a version byte, then the text
                return true;
            default:
                return false;
        }
    }

    /** Converts a MySQL text value to its PG text form. Returns {@code null} when the value goes through unchanged. */
    public static byte[] toPgText(int oid, byte[] src, int off, int len) {
        if (oid == PgTypes.BOOL.oid()) {
            if (len == 1 && src[off] == '1') {
                return new byte[] {'t'};
            }
            if (len == 1 && src[off] == '0') {
                return new byte[] {'f'};
            }
            if (len == 4 && equalsIgnoreCase(src, off, "true")) {
                return new byte[] {'t'};
            }
            if (len == 5 && equalsIgnoreCase(src, off, "false")) {
                return new byte[] {'f'};
            }
        } else if (PgTypes.elementOid(oid) != 0) {
            String text = new String(src, off, len, StandardCharsets.UTF_8);
            return arrayText(text, PgTypes.elementOid(oid)).getBytes(StandardCharsets.UTF_8);
        } else if (oid == PgTypes.BYTEA.oid()) {
            byte[] out = new byte[2 + 2 * len];
            out[0] = '\\';
            out[1] = 'x';
            for (int i = 0; i < len; i++) {
                int b = src[off + i] & 0xFF;
                out[2 + 2 * i] = (byte) HEX[b >> 4];
                out[3 + 2 * i] = (byte) HEX[b & 15];
            }
            return out;
        }
        return null;
    }

    private static boolean equalsIgnoreCase(byte[] src, int off, String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.toLowerCase((char) src[off + i]) != s.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    /** Encodes a MySQL text value in PG binary format for {@code oid}; the caller checked {@link #supportsBinaryResult}. */
    public static byte[] toPgBinary(int oid, byte[] src, int off, int len) throws PgSqlException {
        String text = new String(src, off, len, StandardCharsets.UTF_8);
        try {
            switch (oid) {
                case 16:
                    return new byte[] {(byte) (text.equals("1") || text.equalsIgnoreCase("true")
                            || text.equals("t") ? 1 : 0)};
                case 21:
                    return ByteBuffer.allocate(2).putShort((short) Long.parseLong(text)).array();
                case 23:
                    return ByteBuffer.allocate(4).putInt((int) Long.parseLong(text)).array();
                case 20:
                    return ByteBuffer.allocate(8).putLong(Long.parseLong(text)).array();
                case 700:
                    return ByteBuffer.allocate(4).putFloat(parseFloat(text)).array();
                case 701:
                    return ByteBuffer.allocate(8).putDouble(parseDouble(text)).array();
                case 1082:
                    return ByteBuffer.allocate(4)
                            .putInt((int) ChronoUnit.DAYS.between(PG_EPOCH_DATE, LocalDate.parse(text))).array();
                case 1114:
                    return ByteBuffer.allocate(8).putLong(ChronoUnit.MICROS.between(PG_EPOCH, parseTimestamp(text)))
                            .array();
                case 1700:
                    return encodeNumeric(text);
                case 3802: {
                    byte[] jb = new byte[len + 1];
                    jb[0] = 1;
                    System.arraycopy(src, off, jb, 1, len);
                    return jb;
                }
                default:
                    // text, varchar, bpchar, name, json, bytea, unknown: the binary form is the raw bytes
                    byte[] out = new byte[len];
                    System.arraycopy(src, off, out, 0, len);
                    return out;
            }
        } catch (RuntimeException e) {
            throw new PgSqlException("22P03", "cannot encode value \"" + abbreviate(text) + "\" as "
                    + typeName(oid) + " in binary format");
        }
    }

    /**
     * Converts StarRocks array text ({@code ["a","b"]}, {@code [1,NULL]}, nested {@code [[1],[2]]}) to PG array
     * text ({@code {a,b}}), quoting elements as {@code array_out} does. Text that is not an array comes back as is.
     */
    public static String arrayText(String src, int elementOid) {
        String t = src.trim();
        if (!t.startsWith("[") || !t.endsWith("]")) {
            return src;
        }
        int[] pos = {0};
        StringBuilder out = new StringBuilder();
        try {
            writeArray(t, pos, out, elementOid);
        } catch (RuntimeException e) {
            return src;
        }
        return pos[0] == t.length() ? out.toString() : src;
    }

    private static void writeArray(String t, int[] pos, StringBuilder out, int elementOid) {
        pos[0]++;   // [
        out.append('{');
        skipSpaces(t, pos);
        boolean first = true;
        if (t.charAt(pos[0]) == ']') {
            pos[0]++;
            out.append('}');
            return;
        }
        while (true) {
            if (!first) {
                out.append(',');
            }
            first = false;
            skipSpaces(t, pos);
            char c = t.charAt(pos[0]);
            if (c == '[') {
                writeArray(t, pos, out, elementOid);
            } else if (c == '"') {
                writeElement(out, readQuoted(t, pos), false);
            } else if (c == '\'') {
                // an ARRAY<JSON> element: StarRocks prints the JSON text in single quotes, escaping \ and '
                writeElement(out, readSingleQuoted(t, pos), false);
            } else {
                int start = pos[0];
                while (t.charAt(pos[0]) != ',' && t.charAt(pos[0]) != ']') {
                    pos[0]++;
                }
                String token = t.substring(start, pos[0]).trim();
                if (token.equals("NULL") || token.equals("null")) {
                    out.append("NULL");
                } else {
                    writeElement(out, elementOid == 16 ? boolText(token) : token, false);
                }
            }
            skipSpaces(t, pos);
            char d = t.charAt(pos[0]++);
            if (d == ']') {
                out.append('}');
                return;
            }
            if (d != ',') {
                throw new IllegalArgumentException("bad array text");
            }
        }
    }

    private static String boolText(String token) {
        return token.equals("1") || token.equalsIgnoreCase("true") ? "t"
                : token.equals("0") || token.equalsIgnoreCase("false") ? "f" : token;
    }

    private static void skipSpaces(String t, int[] pos) {
        while (Character.isWhitespace(t.charAt(pos[0]))) {
            pos[0]++;
        }
    }

    /** Reads a JSON-style quoted string starting at the opening quote. */
    private static String readQuoted(String t, int[] pos) {
        StringBuilder sb = new StringBuilder();
        pos[0]++;
        while (true) {
            char c = t.charAt(pos[0]++);
            if (c == '"') {
                return sb.toString();
            }
            if (c == '\\') {
                char n = t.charAt(pos[0]++);
                switch (n) {
                    case 'n':
                        sb.append('\n');
                        break;
                    case 't':
                        sb.append('\t');
                        break;
                    case 'r':
                        sb.append('\r');
                        break;
                    default:
                        sb.append(n);
                        break;
                }
            } else {
                sb.append(c);
            }
        }
    }

    /** Reads a single-quoted string starting at the opening quote; a backslash escapes the next character. */
    private static String readSingleQuoted(String t, int[] pos) {
        StringBuilder sb = new StringBuilder();
        pos[0]++;
        while (true) {
            char c = t.charAt(pos[0]++);
            if (c == '\'') {
                return sb.toString();
            }
            if (c == '\\') {
                c = t.charAt(pos[0]++);
            }
            sb.append(c);
        }
    }

    /** One array element: quoted when {@code array_out} would quote it. */
    private static void writeElement(StringBuilder out, String v, boolean unused) {
        boolean quote = v.isEmpty() || v.equalsIgnoreCase("NULL");
        for (int i = 0; i < v.length() && !quote; i++) {
            char c = v.charAt(i);
            quote = c == ',' || c == '{' || c == '}' || c == '"' || c == '\\' || Character.isWhitespace(c);
        }
        if (!quote) {
            out.append(v);
            return;
        }
        out.append('"');
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (c == '"' || c == '\\') {
                out.append('\\');
            }
            out.append(c);
        }
        out.append('"');
    }

    /** PG {@code numeric_send}: ndigits, weight, sign, dscale, then base-10000 digits. */
    static byte[] encodeNumeric(String text) {
        String t = text.trim();
        if (t.equalsIgnoreCase("nan")) {
            return ByteBuffer.allocate(8).putShort((short) 0).putShort((short) 0).putShort((short) 0xC000)
                    .putShort((short) 0).array();
        }
        BigDecimal v = new BigDecimal(t);
        if (v.scale() < 0) {
            v = v.setScale(0);
        }
        int dscale = v.scale();
        boolean negative = v.signum() < 0;
        String plain = v.abs().toPlainString();
        int dot = plain.indexOf('.');
        String ip = dot < 0 ? plain : plain.substring(0, dot);
        String fp = dot < 0 ? "" : plain.substring(dot + 1);
        if (ip.equals("0")) {
            ip = "";
        }
        while (ip.length() % 4 != 0) {
            ip = "0" + ip;
        }
        while (fp.length() % 4 != 0) {
            fp = fp + "0";
        }
        String all = ip + fp;
        int groups = all.length() / 4;
        int weight = ip.length() / 4 - 1;
        int first = 0;
        while (first < groups && all.startsWith("0000", first * 4)) {
            first++;
            weight--;
        }
        int last = groups;
        while (last > first && all.startsWith("0000", (last - 1) * 4)) {
            last--;
        }
        int n = last - first;
        if (n == 0) {
            weight = 0;
            negative = false;
        }
        ByteBuffer out = ByteBuffer.allocate(8 + 2 * n);
        out.putShort((short) n).putShort((short) weight).putShort((short) (negative ? 0x4000 : 0))
                .putShort((short) dscale);
        for (int i = first; i < last; i++) {
            out.putShort((short) Integer.parseInt(all.substring(i * 4, i * 4 + 4)));
        }
        return out.array();
    }

    private static float parseFloat(String s) {
        return (float) parseDouble(s);
    }

    private static double parseDouble(String s) {
        String t = s.trim().toLowerCase(java.util.Locale.ROOT);
        switch (t) {
            case "nan":
                return Double.NaN;
            case "inf":
            case "infinity":
            case "+inf":
                return Double.POSITIVE_INFINITY;
            case "-inf":
            case "-infinity":
                return Double.NEGATIVE_INFINITY;
            default:
                return Double.parseDouble(t);
        }
    }

    static LocalDateTime parseTimestamp(String text) {
        String t = text.trim().replace(' ', 'T');
        if (t.indexOf('T') < 0) {
            return LocalDate.parse(t).atStartOfDay();
        }
        return LocalDateTime.parse(t);
    }

    private static String typeName(int oid) {
        com.starrocks.pg.api.PgType t = PgTypes.byOid(oid);
        return t == null ? "oid " + oid : t.name();
    }

    private static String abbreviate(String s) {
        return s.length() <= 40 ? s : s.substring(0, 40) + "...";
    }

    /**
     * Decodes a Bind parameter into a text value for the literal formatter.
     *
     * @param oid    the parameter type (0 or 705 when not known)
     * @param binary whether the client sent binary format
     * @return the value as text, never {@code null}
     */
    public static String decodeParam(int oid, boolean binary, byte[] value) throws PgSqlException {
        if (!binary) {
            String s = new String(value, StandardCharsets.UTF_8);
            if (!java.util.Arrays.equals(s.getBytes(StandardCharsets.UTF_8), value)) {
                throw new PgSqlException("22021", "invalid byte sequence for encoding \"UTF8\"");
            }
            if (s.indexOf('\0') >= 0) {
                throw new PgSqlException("22021", "invalid byte sequence for encoding \"UTF8\": 0x00");
            }
            return s;
        }
        ByteBuffer b = ByteBuffer.wrap(value);
        try {
            switch (oid) {
                case 16:
                    expect(value, 1);
                    return b.get() != 0 ? "true" : "false";
                case 21:
                    expect(value, 2);
                    return Short.toString(b.getShort());
                case 23:
                    expect(value, 4);
                    return Integer.toString(b.getInt());
                case 20:
                    expect(value, 8);
                    return Long.toString(b.getLong());
                case 26:
                    expect(value, 4);
                    return Long.toString(b.getInt() & 0xFFFFFFFFL);
                case 700:
                    expect(value, 4);
                    return formatFloat(b.getFloat());
                case 701:
                    expect(value, 8);
                    return formatFloat(b.getDouble());
                case 1700:
                    return decodeNumeric(b);
                case 1082:
                    expect(value, 4);
                    return PG_EPOCH_DATE.plusDays(b.getInt()).toString();
                case 1114:
                case 1184:
                    expect(value, 8);
                    return formatTimestamp(PG_EPOCH.plus(b.getLong(), ChronoUnit.MICROS));
                case 1083:
                    expect(value, 8);
                    return formatTime(LocalTime.ofNanoOfDay(b.getLong() * 1000L));
                case 17:
                    return "\\x" + hex(value);
                case 2950:
                    expect(value, 16);
                    return new UUID(b.getLong(), b.getLong()).toString();
                case 3802:
                    if (value.length == 0 || value[0] != 1) {
                        throw new PgSqlException("22P03", "unsupported jsonb version number");
                    }
                    return new String(value, 1, value.length - 1, StandardCharsets.UTF_8);
                case 25:
                case 1043:
                case 1042:
                case 19:
                case 114:
                case 18:
                    return new String(value, StandardCharsets.UTF_8);
                default:
                    throw new PgSqlException("0A000", "binary format is not supported for parameters of type "
                            + typeName(oid));
            }
        } catch (java.nio.BufferUnderflowException | java.time.DateTimeException e) {
            throw new PgSqlException("22P03", "incorrect binary data format");
        }
    }

    private static void expect(byte[] value, int n) throws PgSqlException {
        if (value.length != n) {
            throw new PgSqlException("22P03", "incorrect binary data format");
        }
    }

    private static String formatFloat(double d) {
        if (Double.isNaN(d)) {
            return "NaN";
        }
        if (Double.isInfinite(d)) {
            return d > 0 ? "Infinity" : "-Infinity";
        }
        return Double.toString(d);
    }

    private static String formatTimestamp(LocalDateTime t) {
        String date = t.toLocalDate().toString();
        return date + " " + formatTime(t.toLocalTime());
    }

    private static String formatTime(LocalTime t) {
        StringBuilder sb = new StringBuilder(String.format("%02d:%02d:%02d", t.getHour(), t.getMinute(), t.getSecond()));
        int micros = t.getNano() / 1000;
        if (micros != 0) {
            sb.append('.').append(String.format("%06d", micros));
        }
        return sb.toString();
    }

    /** PG binary numeric: int16 ndigits, weight, sign, dscale, then ndigits base-10000 digits. */
    private static String decodeNumeric(ByteBuffer b) throws PgSqlException {
        int ndigits = b.getShort();
        int weight = b.getShort();
        int sign = b.getShort() & 0xFFFF;
        int dscale = b.getShort();
        if (sign == 0xC000) {
            return "NaN";
        }
        BigInteger unscaled = BigInteger.ZERO;
        for (int i = 0; i < ndigits; i++) {
            unscaled = unscaled.multiply(BigInteger.valueOf(10000)).add(BigInteger.valueOf(b.getShort()));
        }
        // value = unscaled * 10000^(weight - ndigits + 1)
        int exp10 = 4 * (weight - ndigits + 1);
        BigDecimal v = new BigDecimal(unscaled).scaleByPowerOfTen(exp10);
        if (sign == 0x4000) {
            v = v.negate();
        } else if (sign != 0) {
            throw new PgSqlException("22P03", "incorrect binary data format");
        }
        return v.setScale(Math.max(dscale, 0), java.math.RoundingMode.HALF_UP).toPlainString();
    }

    private static String hex(byte[] value) {
        StringBuilder sb = new StringBuilder(value.length * 2);
        for (byte x : value) {
            sb.append(HEX[(x >> 4) & 15]).append(HEX[x & 15]);
        }
        return sb.toString();
    }
}
