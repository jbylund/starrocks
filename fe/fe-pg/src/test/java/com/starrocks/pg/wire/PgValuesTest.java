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
        Assertions.assertFalse(PgValues.supportsBinaryResult(1700));
        Assertions.assertFalse(PgValues.supportsBinaryResult(1186));
        Assertions.assertTrue(PgValues.supportsBinaryResult(1114));
    }
}
