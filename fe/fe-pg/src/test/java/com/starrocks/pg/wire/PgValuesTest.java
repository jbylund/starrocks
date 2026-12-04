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
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

public class PgValuesTest {
    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    public void booleanTextForms() {
        Assertions.assertArrayEquals(b("t"), PgValues.toPgText(16, b("1"), 0, 1));
        Assertions.assertArrayEquals(b("f"), PgValues.toPgText(16, b("0"), 0, 1));
        Assertions.assertArrayEquals(b("t"), PgValues.toPgText(16, b("true"), 0, 4));
        Assertions.assertNull(PgValues.toPgText(21, b("1"), 0, 1), "an int2 is not rewritten");
    }

    @Test
    public void byteaTextIsHex() {
        Assertions.assertArrayEquals(b("\\x00ff"), PgValues.toPgText(17, new byte[] {0, (byte) 0xFF}, 0, 2));
        Assertions.assertArrayEquals(b("\\x"), PgValues.toPgText(17, new byte[0], 0, 0));
    }

    @Test
    public void binaryParamsDecodeToText() throws PgSqlException {
        Assertions.assertEquals("true", PgValues.decodeParam(16, true, new byte[] {1}));
        Assertions.assertEquals("-2", PgValues.decodeParam(21, true, new byte[] {(byte) 0xFF, (byte) 0xFE}));
        Assertions.assertEquals("70000", PgValues.decodeParam(23, true, ByteBuffer.allocate(4).putInt(70000).array()));
        Assertions.assertEquals("9000000000",
                PgValues.decodeParam(20, true, ByteBuffer.allocate(8).putLong(9000000000L).array()));
        Assertions.assertEquals("1.5", PgValues.decodeParam(701, true, ByteBuffer.allocate(8).putDouble(1.5).array()));
        Assertions.assertEquals("2000-01-02", PgValues.decodeParam(1082, true, new byte[] {0, 0, 0, 1}));
        Assertions.assertEquals("2000-01-01 00:00:01.500000",
                PgValues.decodeParam(1114, true, ByteBuffer.allocate(8).putLong(1_500_000L).array()));
        Assertions.assertEquals("2000-01-01 00:00:02",
                PgValues.decodeParam(1114, true, ByteBuffer.allocate(8).putLong(2_000_000L).array()));
        Assertions.assertEquals("héllo", PgValues.decodeParam(25, true, b("héllo")));
        Assertions.assertEquals("\\xdead", PgValues.decodeParam(17, true, new byte[] {(byte) 0xDE, (byte) 0xAD}));
    }

    @Test
    public void binaryNumericDecodes() throws PgSqlException {
        // 12345.67: ndigits 3, weight 1, sign 0, dscale 2, digits 1 2345 6700
        ByteBuffer n = ByteBuffer.allocate(8 + 6).putShort((short) 3).putShort((short) 1).putShort((short) 0)
                .putShort((short) 2).putShort((short) 1).putShort((short) 2345).putShort((short) 6700);
        Assertions.assertEquals("12345.67", PgValues.decodeParam(1700, true, n.array()));
        ByteBuffer neg = ByteBuffer.allocate(8 + 2).putShort((short) 1).putShort((short) 0).putShort((short) 0x4000)
                .putShort((short) 0).putShort((short) 7);
        Assertions.assertEquals("-7", PgValues.decodeParam(1700, true, neg.array()));
    }

    @Test
    public void badBinaryParamsAreRejected() {
        Assertions.assertEquals("22P03", Assertions.assertThrows(PgSqlException.class,
                () -> PgValues.decodeParam(23, true, new byte[] {1, 2})).sqlState());
        Assertions.assertEquals("0A000", Assertions.assertThrows(PgSqlException.class,
                () -> PgValues.decodeParam(1186, true, new byte[16])).sqlState());
    }

    @Test
    public void textParamsMustBeValidUtf8WithoutNul() {
        Assertions.assertEquals("22021", Assertions.assertThrows(PgSqlException.class,
                () -> PgValues.decodeParam(25, false, new byte[] {(byte) 0xC3, 0x28})).sqlState());
        Assertions.assertEquals("22021", Assertions.assertThrows(PgSqlException.class,
                () -> PgValues.decodeParam(25, false, new byte[] {'a', 0, 'b'})).sqlState());
    }

    @Test
    public void binaryResultEncodingRejectsUnparsableValues() {
        Assertions.assertThrows(PgSqlException.class, () -> PgValues.toPgBinary(23, b("abc"), 0, 3));
        Assertions.assertFalse(PgValues.supportsBinaryResult(1186));
        Assertions.assertFalse(PgValues.supportsBinaryResult(1186));
        Assertions.assertTrue(PgValues.supportsBinaryResult(1114));
    }

    private static byte[] numeric(int weight, int sign, int dscale, int... digits) {
        ByteBuffer b = ByteBuffer.allocate(8 + 2 * digits.length);
        b.putShort((short) digits.length).putShort((short) weight).putShort((short) sign).putShort((short) dscale);
        for (int d : digits) {
            b.putShort((short) d);
        }
        return b.array();
    }

    @Test
    public void numericBinaryMatchesPostgresBytes() throws Exception {
        Assertions.assertTrue(PgValues.supportsBinaryResult(1700));
        Assertions.assertArrayEquals(numeric(0, 0, 0), PgValues.encodeNumeric("0"));
        Assertions.assertArrayEquals(numeric(0, 0, 2), PgValues.encodeNumeric("0.00"));
        Assertions.assertArrayEquals(numeric(0, 0, 0, 1), PgValues.encodeNumeric("1"));
        Assertions.assertArrayEquals(numeric(0, 0x4000, 0, 1), PgValues.encodeNumeric("-1"));
        Assertions.assertArrayEquals(numeric(-1, 0, 1, 5000), PgValues.encodeNumeric("0.5"));
        Assertions.assertArrayEquals(numeric(1, 0, 4, 1, 2345, 6789), PgValues.encodeNumeric("12345.6789"));
        Assertions.assertArrayEquals(numeric(5, 0, 0, 1), PgValues.encodeNumeric("100000000000000000000"));
        Assertions.assertArrayEquals(numeric(5, 0, 0, 1), PgValues.encodeNumeric("1E+20"));
        Assertions.assertArrayEquals(numeric(-1, 0, 4, 1), PgValues.encodeNumeric("0.0001"));
        Assertions.assertArrayEquals(numeric(0, 0, 0, 100), PgValues.encodeNumeric("100"));
        Assertions.assertArrayEquals(numeric(1, 0, 0, 1), PgValues.encodeNumeric("10000"));
        Assertions.assertArrayEquals(numeric(0, 0, 1, 1, 5000), PgValues.encodeNumeric("1.5"));
        Assertions.assertArrayEquals(numeric(0, 0xC000, 0), PgValues.encodeNumeric("NaN"));
    }

    @Test
    public void numericBinaryRoundTrips() throws Exception {
        String[] values = {"0", "1", "-1", "0.5", "12345.6789", "100000000000000000000", "0.0001", "100", "10000",
                "-0.0001", "99999999.99999999", "123456789012345678901234567890.123456789", "0.10", "7.00"};
        for (String v : values) {
            byte[] bin = PgValues.toPgBinary(1700, v.getBytes(java.nio.charset.StandardCharsets.UTF_8), 0, v.length());
            Assertions.assertEquals(v, PgValues.decodeParam(1700, true, bin), v);
        }
    }

    @Test
    public void numericBinaryMatchesBytesCapturedFromPostgres14() {
        // captured with psycopg 3 in binary mode: select '<v>'::numeric against the reference Postgres
        String[][] captured = { {"0", "0000000000000000"}, {"1", "00010000000000000001"},
                {"-1", "00010000400000000001"}, {"0.5", "0001ffff000000011388"},
                {"12345.6789", "0003000100000004000109291a85"}, {"100000000000000000000", "00010005000000000001"},
                {"0.0001", "0001ffff000000040001"}, {"100", "00010000000000000064"},
                {"10000", "00010001000000000001"}, {"0.10", "0001ffff0000000203e8"}, {"0.00", "0000000000000002"},
                {"NaN", "00000000c0000000"}, {"-0.0001", "0001ffff400000040001"},
                {"1.5", "000200000000000100011388"}};
        for (String[] c : captured) {
            StringBuilder hex = new StringBuilder();
            for (byte b : PgValues.encodeNumeric(c[0])) {
                hex.append(String.format("%02x", b));
            }
            Assertions.assertEquals(c[1], hex.toString(), c[0]);
        }
    }

    @Test
    public void arrayTextFollowsArrayOut() {
        Assertions.assertEquals("{a,b}", PgValues.arrayText("[\"a\",\"b\"]", 25));
        Assertions.assertEquals("{1,2,3}", PgValues.arrayText("[1,2,3]", 23));
        Assertions.assertEquals("{1,NULL}", PgValues.arrayText("[1,NULL]", 23));
        Assertions.assertEquals("{}", PgValues.arrayText("[]", 23));
        Assertions.assertEquals("{{1,2},{3,4}}", PgValues.arrayText("[[1,2],[3,4]]", 23));
        Assertions.assertEquals("{{a,NULL},{}}", PgValues.arrayText("[[\"a\",NULL],[]]", 25));
        // quoting: empty, the string NULL, separators, braces, quotes, backslashes and whitespace
        Assertions.assertEquals("{\"\",\"NULL\",\"a b\",\"x,y\",\"q\\\"r\",\"b\\\\s\",\"{}\",\"t\tab\"}",
                PgValues.arrayText("[\"\",\"NULL\",\"a b\",\"x,y\",\"q\\\"r\",\"b\\\\s\",\"{}\",\"t\\tab\"]", 25));
        Assertions.assertEquals("{\"2020-01-01 10:00:00\"}", PgValues.arrayText("[2020-01-01 10:00:00]", 1114));
        Assertions.assertEquals("{t,f,NULL}", PgValues.arrayText("[1,0,NULL]", 16));
        // not an array, or malformed: unchanged
        Assertions.assertEquals("plain", PgValues.arrayText("plain", 25));
        Assertions.assertEquals("[1,2", PgValues.arrayText("[1,2", 23));
        Assertions.assertEquals("[\"a\" \"b\"]", PgValues.arrayText("[\"a\" \"b\"]", 25));
    }

    @Test
    public void arrayTypesRouteThroughToPgText() {
        byte[] src = "[\"x\",\"y z\"]".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] out = PgValues.toPgText(1009, src, 0, src.length);
        Assertions.assertEquals("{x,\"y z\"}", new String(out, java.nio.charset.StandardCharsets.UTF_8));
        Assertions.assertFalse(PgValues.supportsBinaryResult(1009));
    }

    @Test
    public void jsonArrayElementsLoseStarRocksSingleQuotes() {
        Assertions.assertEquals("{\"{\\\"t\\\": \\\"open\\\"}\",\"{\\\"t\\\": \\\"click\\\"}\"}",
                PgValues.arrayText("['{\"t\": \"open\"}','{\"t\": \"click\"}']", 114));
        // nested ARRAY<ARRAY<JSON>>
        Assertions.assertEquals("{{\"{\\\"k\\\": 1}\"},{\"{\\\"k\\\": 2}\"}}",
                PgValues.arrayText("[['{\"k\": 1}'],['{\"k\": 2}']]", 114));
        // a quote and a backslash inside the JSON text: StarRocks writes \' and \\
        Assertions.assertEquals("{\"{\\\"k\\\": \\\"it's\\\"}\"}",
                PgValues.arrayText("['{\"k\": \"it\\'s\"}']", 114));
        Assertions.assertEquals("{\"{\\\"b\\\": \\\"q\\\\\\\"r\\\"}\"}",
                PgValues.arrayText("['{\"b\": \"q\\\\\"r\"}']", 114));
        Assertions.assertEquals("{NULL}", PgValues.arrayText("[NULL]", 114));
    }

    @Test
    public void jsonbBinaryIsAVersionByteThenTheText() throws Exception {
        Assertions.assertTrue(PgValues.supportsBinaryResult(3802));
        Assertions.assertFalse(PgValues.supportsBinaryResult(199), "json[] has no binary encoding in v1");
        Assertions.assertFalse(PgValues.supportsBinaryResult(3807), "jsonb[] has no binary encoding in v1");
        byte[] text = "{\"a\": 1}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] bin = PgValues.toPgBinary(3802, text, 0, text.length);
        Assertions.assertEquals(1, bin[0]);
        Assertions.assertArrayEquals(text, java.util.Arrays.copyOfRange(bin, 1, bin.length));
        Assertions.assertEquals("{\"a\": 1}", PgValues.decodeParam(3802, true, bin));
        // json (114) is the same bytes as its text
        Assertions.assertArrayEquals(text, PgValues.toPgBinary(114, text, 0, text.length));
    }
}
