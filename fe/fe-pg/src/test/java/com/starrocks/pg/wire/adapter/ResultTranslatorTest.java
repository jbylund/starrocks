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
import com.starrocks.pg.api.PgColumn;
import com.starrocks.pg.api.PgCommandTag;
import com.starrocks.pg.api.PgType;
import com.starrocks.pg.api.PgTypes;
import com.starrocks.pg.wire.PgOutput;
import com.starrocks.pg.wire.ResultTranslator;
import com.starrocks.pg.wire.Wire;
import com.starrocks.type.ArrayType;
import com.starrocks.type.BooleanType;
import com.starrocks.type.DateType;
import com.starrocks.type.FloatType;
import com.starrocks.type.IntegerType;
import com.starrocks.type.StringType;
import com.starrocks.type.VarbinaryType;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Every adapter transition: column count, column definitions, EOF, text rows with NULL, OK with affected rows, ERR.
 * The packets come from the real core serializer with the pinned capability flags.
 */
public class ResultTranslatorTest {
    private final ByteArrayOutputStream sunk = new ByteArrayOutputStream();
    private final PgOutput out = new PgOutput((b, o, l) -> sunk.write(b, o, l));
    private final ResultTranslator translator = new ResultTranslator(out);
    private final MysqlPackets mysql = MysqlPackets.pinned();
    private final AtomicLong counted = new AtomicLong();

    @BeforeEach
    public void setUp() {
        translator.setRowCounter(counted::addAndGet);
    }

    private List<Wire.Msg> flushAndRead() throws IOException {
        out.flush();
        return Wire.read(sunk.toByteArray());
    }

    @Test
    public void selectWithTextRowsAndNull() throws Exception {
        translator.begin(ResultTranslator.Exec.simple(PgCommandTag.SELECT));
        translator.onPacket(mysql.columnCount(2));
        translator.onPacket(mysql.columnDef("id", IntegerType.INT));
        translator.onPacket(mysql.columnDef("name", StringType.STRING));
        translator.onPacket(mysql.eof());
        translator.onPacket(mysql.row("1", "alice"));
        translator.onPacket(mysql.row("2", null));
        translator.onPacket(mysql.eof());
        ResultTranslator.Outcome o = translator.finish();

        var msgs = flushAndRead();
        Assertions.assertEquals("TDDC", Wire.types(msgs));
        var t = msgs.get(0);
        Assertions.assertEquals(2, t.int2(0));
        Assertions.assertEquals("id", t.cstr(2));
        // after "id\0": tableOid(4) attnum(2) typeOid(4) typlen(2) typmod(4) format(2)
        Assertions.assertEquals(PgTypes.INT4.oid(), t.int4(2 + 3 + 6));
        Assertions.assertEquals("1", msgs.get(1).dataRowText(0));
        Assertions.assertEquals("alice", msgs.get(1).dataRowText(1));
        Assertions.assertEquals("2", msgs.get(2).dataRowText(0));
        Assertions.assertNull(msgs.get(2).dataRowText(1));
        Assertions.assertEquals("SELECT 2", msgs.get(3).cstr(0));
        Assertions.assertFalse(o.failed());
        Assertions.assertEquals(2, o.rows());
        Assertions.assertEquals(2, counted.get());
    }

    @Test
    public void nullIsMinusOneLength() throws Exception {
        translator.begin(ResultTranslator.Exec.simple(PgCommandTag.SELECT));
        translator.onPacket(mysql.columnCount(1));
        translator.onPacket(mysql.columnDef("x", StringType.STRING));
        translator.onPacket(mysql.eof());
        translator.onPacket(mysql.row((String) null));
        translator.onPacket(mysql.eof());
        translator.finish();
        var row = flushAndRead().get(1);
        Assertions.assertArrayEquals(new byte[] {0, 1, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF}, row.body());
    }

    @Test
    public void zeroRowResultStillSendsRowDescription() throws Exception {
        translator.begin(ResultTranslator.Exec.simple(PgCommandTag.SELECT));
        translator.onPacket(mysql.columnCount(1));
        translator.onPacket(mysql.columnDef("x", IntegerType.BIGINT));
        translator.onPacket(mysql.eof());
        translator.onPacket(mysql.eof());
        translator.finish();
        var msgs = flushAndRead();
        Assertions.assertEquals("TC", Wire.types(msgs));
        Assertions.assertEquals("SELECT 0", msgs.get(1).cstr(0));
    }

    @Test
    public void typesFromColumnDefinitions() throws Exception {
        translator.begin(ResultTranslator.Exec.simple(PgCommandTag.SELECT));
        translator.onPacket(mysql.columnCount(9));
        translator.onPacket(mysql.columnDef("b", BooleanType.BOOLEAN));
        translator.onPacket(mysql.columnDef("t", IntegerType.TINYINT));
        translator.onPacket(mysql.columnDef("s", IntegerType.SMALLINT));
        translator.onPacket(mysql.columnDef("i", IntegerType.INT));
        translator.onPacket(mysql.columnDef("l", IntegerType.BIGINT));
        translator.onPacket(mysql.columnDef("f", FloatType.DOUBLE));
        translator.onPacket(mysql.columnDef("d", DateType.DATE));
        translator.onPacket(mysql.columnDef("v", VarbinaryType.VARBINARY));
        translator.onPacket(mysql.columnDef("a", new ArrayType(IntegerType.INT)));
        translator.onPacket(mysql.eof());
        translator.onPacket(mysql.eof());
        translator.finish();
        var t = flushAndRead().get(0);
        int p = 2;
        int[] expected = {16, 21, 21, 23, 20, 701, 1082, 17, 25};
        for (int i = 0; i < expected.length; i++) {
            String name = t.cstr(p);
            p += name.length() + 1;
            Assertions.assertEquals(expected[i], t.int4(p + 6), "column " + name);
            p += 18;
        }
    }

    @Test
    public void booleanBecomesTAndF() throws Exception {
        translator.begin(ResultTranslator.Exec.simple(PgCommandTag.SELECT));
        translator.onPacket(mysql.columnCount(2));
        translator.onPacket(mysql.columnDef("b", BooleanType.BOOLEAN));
        translator.onPacket(mysql.columnDef("n", IntegerType.TINYINT));
        translator.onPacket(mysql.eof());
        translator.onPacket(mysql.row("1", "1"));
        translator.onPacket(mysql.row("0", "0"));
        translator.onPacket(mysql.eof());
        translator.finish();
        var msgs = flushAndRead();
        Assertions.assertEquals("t", msgs.get(1).dataRowText(0));
        Assertions.assertEquals("1", msgs.get(1).dataRowText(1), "a TINYINT of 1 stays 1");
        Assertions.assertEquals("f", msgs.get(2).dataRowText(0));
        Assertions.assertEquals("0", msgs.get(2).dataRowText(1));
    }

    @Test
    public void binaryColumnBecomesHex() throws Exception {
        translator.begin(ResultTranslator.Exec.simple(PgCommandTag.SELECT));
        translator.onPacket(mysql.columnCount(1));
        translator.onPacket(mysql.columnDef("v", VarbinaryType.VARBINARY));
        translator.onPacket(mysql.eof());
        translator.onPacket(mysql.rowBytes(new byte[] {0, (byte) 0xDE, (byte) 0xAD, 'a'}));
        translator.onPacket(mysql.eof());
        translator.finish();
        Assertions.assertEquals("\\x00dead61", flushAndRead().get(1).dataRowText(0));
    }

    @Test
    public void okPacketGivesCommandCompleteWithAffectedRows() throws Exception {
        translator.begin(ResultTranslator.Exec.simple(PgCommandTag.INSERT));
        translator.onPacket(mysql.ok(5));
        Assertions.assertFalse(translator.finish().failed());
        Assertions.assertEquals("INSERT 0 5", flushAndRead().get(0).cstr(0));
    }

    @Test
    public void okPacketPerTagStyle() throws Exception {
        String[][] cases = { {"UPDATE", "UPDATE 3"}, {"DELETE", "DELETE 3"}, {"CREATE TABLE", "CREATE TABLE"},
                {"SET", "SET"}};
        for (String[] c : cases) {
            sunk.reset();
            translator.begin(ResultTranslator.Exec.simple(PgCommandTag.of(c[0])));
            translator.onPacket(mysql.ok(3));
            translator.finish();
            Assertions.assertEquals(c[1], flushAndRead().get(0).cstr(0));
        }
    }

    @Test
    public void errPacketMapsByErrorNumber() throws Exception {
        translator.begin(ResultTranslator.Exec.simple(PgCommandTag.SELECT));
        translator.onPacket(mysql.err(ErrorCode.ERR_BAD_TABLE_ERROR, "Unknown table 'db.t'"));
        ResultTranslator.Outcome o = translator.finish();
        var e = flushAndRead().get(0);
        Assertions.assertEquals('E', e.type());
        Assertions.assertEquals("42P01", e.field('C'));
        Assertions.assertEquals("Unknown table 'db.t'", e.field('M'));
        Assertions.assertTrue(o.failed());
        Assertions.assertEquals("42P01", o.error().sqlState());
    }

    @Test
    public void errPacketWithoutNumberMapsByMessageAndMarker() throws Exception {
        String[][] cases = {
                {"Getting syntax error at line 1, column 7. Detail message: Unexpected input 'FORM'", "42601"},
                {"Getting analyzing error. Detail message: Unknown table 'x'", "42P01"},
                {"Column 'zz' cannot be resolved", "42703"},
                {"Access denied for user 'u' to database 'd'", "42501"},
                {"Query exceeded time limit of 1 seconds, timeout", "57014"},
                {"something odd", "XX000"},
        };
        for (String[] c : cases) {
            sunk.reset();
            translator.begin(ResultTranslator.Exec.simple(PgCommandTag.SELECT));
            translator.onPacket(mysql.err(c[0]));
            translator.finish();
            Assertions.assertEquals(c[1], flushAndRead().get(0).field('C'), c[0]);
        }
        sunk.reset();
        translator.begin(ResultTranslator.Exec.simple(PgCommandTag.SELECT));
        translator.onPacket(mysql.err("[pg:42601@15] syntax error at or near \"FORM\""));
        translator.finish();
        var e = flushAndRead().get(0);
        Assertions.assertEquals("42601", e.field('C'));
        Assertions.assertEquals("15", e.field('P'));
        Assertions.assertEquals("syntax error at or near \"FORM\"", e.field('M'));
    }

    @Test
    public void errorAfterRowsKeepsTheRowsAndEndsTheStatement() throws Exception {
        translator.begin(ResultTranslator.Exec.simple(PgCommandTag.SELECT));
        translator.onPacket(mysql.columnCount(1));
        translator.onPacket(mysql.columnDef("x", IntegerType.INT));
        translator.onPacket(mysql.eof());
        translator.onPacket(mysql.row("1"));
        translator.onPacket(mysql.err("Memory limit exceeded"));
        ResultTranslator.Outcome o = translator.finish();
        Assertions.assertEquals("TDE", Wire.types(flushAndRead()));
        Assertions.assertTrue(o.failed());
    }

    @Test
    public void statementWithNoPacketsStillCompletes() throws Exception {
        translator.begin(ResultTranslator.Exec.simple(PgCommandTag.SET));
        translator.finish();
        Assertions.assertEquals("SET", flushAndRead().get(0).cstr(0));
    }

    @Test
    public void truncatedResultBecomesAnError() throws Exception {
        translator.begin(ResultTranslator.Exec.simple(PgCommandTag.SELECT));
        translator.onPacket(mysql.columnCount(1));
        translator.onPacket(mysql.columnDef("x", IntegerType.INT));
        translator.onPacket(mysql.eof());
        translator.onPacket(mysql.row("1"));
        ResultTranslator.Outcome o = translator.finish();
        Assertions.assertTrue(o.failed());
        Assertions.assertEquals("XX000", o.error().sqlState());
    }

    @Test
    public void resetDropsOutputOfTheFailedAttemptThenRetryDelivers() throws Exception {
        translator.begin(ResultTranslator.Exec.simple(PgCommandTag.SELECT));
        translator.onPacket(mysql.columnCount(1));
        translator.onPacket(mysql.columnDef("x", IntegerType.INT));
        translator.onPacket(mysql.eof());
        translator.onPacket(mysql.row("1"));
        translator.reset();    // StmtExecutor retries: MysqlChannel.reset()
        translator.onPacket(mysql.columnCount(1));
        translator.onPacket(mysql.columnDef("x", IntegerType.INT));
        translator.onPacket(mysql.eof());
        translator.onPacket(mysql.row("7"));
        translator.onPacket(mysql.eof());
        translator.finish();
        var msgs = flushAndRead();
        Assertions.assertEquals("TDC", Wire.types(msgs));
        Assertions.assertEquals("7", msgs.get(1).dataRowText(0));
        Assertions.assertEquals("SELECT 1", msgs.get(2).cstr(0));
    }

    @Test
    public void rowsAreOptionalWithoutEofBetweenDefinitionsAndRows() throws Exception {
        // the CLIENT_DEPRECATE_EOF layout: no EOF after the definitions; the final packet is still FE-led
        translator.begin(ResultTranslator.Exec.simple(PgCommandTag.SELECT));
        translator.onPacket(mysql.columnCount(1));
        translator.onPacket(mysql.columnDef("x", IntegerType.INT));
        translator.onPacket(mysql.row("5"));
        translator.onPacket(mysql.eof());
        translator.finish();
        Assertions.assertEquals("TDC", Wire.types(flushAndRead()));
    }

    @Test
    public void describedTypesWinAndExtendedProtocolSendsNoRowDescription() throws Exception {
        List<PgColumn> described = List.of(PgColumn.of("b", PgTypes.BOOL));
        translator.begin(new ResultTranslator.Exec(PgCommandTag.SELECT, new short[0], described, false, null));
        translator.onPacket(mysql.columnCount(1));
        translator.onPacket(mysql.columnDef("b", BooleanType.BOOLEAN));
        translator.onPacket(mysql.eof());
        translator.onPacket(mysql.row("1"));
        translator.onPacket(mysql.eof());
        translator.finish();
        var msgs = flushAndRead();
        Assertions.assertEquals("DC", Wire.types(msgs));
        Assertions.assertEquals("t", msgs.get(0).dataRowText(0));
    }

    @Test
    public void binaryResultFormats() throws Exception {
        List<PgColumn> described = List.of(PgColumn.of("b", PgTypes.BOOL), PgColumn.of("s", PgTypes.INT2),
                PgColumn.of("i", PgTypes.INT4), PgColumn.of("l", PgTypes.INT8), PgColumn.of("f", PgTypes.FLOAT4),
                PgColumn.of("d", PgTypes.FLOAT8), PgColumn.of("dt", PgTypes.DATE), PgColumn.of("ts", PgTypes.TIMESTAMP),
                PgColumn.of("t", PgTypes.TEXT));
        translator.begin(new ResultTranslator.Exec(PgCommandTag.SELECT, new short[] {1}, described, false, null));
        translator.onPacket(mysql.columnCount(9));
        for (PgColumn c : described) {
            translator.onPacket(mysql.columnDef(c.name(), StringType.STRING));
        }
        translator.onPacket(mysql.eof());
        translator.onPacket(mysql.row("1", "-2", "70000", "9000000000", "1.5", "2.25", "2000-01-02",
                "2000-01-01 00:00:01.5", "héllo"));
        translator.onPacket(mysql.eof());
        translator.finish();
        var row = flushAndRead().get(0);
        Assertions.assertArrayEquals(new byte[] {1}, row.dataRowBytes(0));
        Assertions.assertArrayEquals(new byte[] {(byte) 0xFF, (byte) 0xFE}, row.dataRowBytes(1));
        Assertions.assertArrayEquals(new byte[] {0, 1, 0x11, 0x70}, row.dataRowBytes(2));
        Assertions.assertArrayEquals(java.nio.ByteBuffer.allocate(8).putLong(9000000000L).array(), row.dataRowBytes(3));
        Assertions.assertArrayEquals(java.nio.ByteBuffer.allocate(4).putFloat(1.5f).array(), row.dataRowBytes(4));
        Assertions.assertArrayEquals(java.nio.ByteBuffer.allocate(8).putDouble(2.25).array(), row.dataRowBytes(5));
        Assertions.assertArrayEquals(new byte[] {0, 0, 0, 1}, row.dataRowBytes(6), "one day after 2000-01-01");
        Assertions.assertArrayEquals(java.nio.ByteBuffer.allocate(8).putLong(1_500_000L).array(), row.dataRowBytes(7));
        Assertions.assertArrayEquals("héllo".getBytes(StandardCharsets.UTF_8), row.dataRowBytes(8));
    }

    @Test
    public void unsupportedBinaryTypeIsRefusedWith0A000() throws Exception {
        List<PgColumn> described = List.of(PgColumn.of("n", PgTypes.INTERVAL));
        translator.begin(new ResultTranslator.Exec(PgCommandTag.SELECT, new short[] {1}, described, false, null));
        translator.onPacket(mysql.columnCount(1));
        translator.onPacket(mysql.columnDef("n", StringType.STRING));
        translator.onPacket(mysql.eof());
        translator.onPacket(mysql.row("1.5"));
        translator.onPacket(mysql.eof());
        ResultTranslator.Outcome o = translator.finish();
        var msgs = flushAndRead();
        Assertions.assertEquals("E", Wire.types(msgs));
        Assertions.assertEquals("0A000", msgs.get(0).field('C'));
        Assertions.assertTrue(o.failed());
    }

    @Test
    public void portalCaptureKeepsRowsAndTheCountInsteadOfSending() throws Exception {
        ResultTranslator.PortalBuffer buffer = new ResultTranslator.PortalBuffer(1 << 20);
        translator.begin(new ResultTranslator.Exec(PgCommandTag.SELECT, new short[0], null, false, buffer));
        translator.onPacket(mysql.columnCount(1));
        translator.onPacket(mysql.columnDef("x", IntegerType.INT));
        translator.onPacket(mysql.eof());
        translator.onPacket(mysql.row("1"));
        translator.onPacket(mysql.row("2"));
        translator.onPacket(mysql.eof());
        translator.finish();
        Assertions.assertEquals(0, flushAndRead().size(), "nothing is sent until the handler serves a chunk");
        Assertions.assertEquals(2, buffer.size());
        Assertions.assertTrue(buffer.hadResultSet());
        Assertions.assertEquals(2, buffer.count());
        Assertions.assertTrue(buffer.complete());
    }

    @Test
    public void portalCaptureOverTheByteLimitFailsWith54000() throws Exception {
        ResultTranslator.PortalBuffer buffer = new ResultTranslator.PortalBuffer(30);
        translator.begin(new ResultTranslator.Exec(PgCommandTag.SELECT, new short[0], null, false, buffer));
        translator.onPacket(mysql.columnCount(1));
        translator.onPacket(mysql.columnDef("x", StringType.STRING));
        translator.onPacket(mysql.eof());
        for (int i = 0; i < 10; i++) {
            translator.onPacket(mysql.row("0123456789"));
        }
        translator.onPacket(mysql.eof());
        ResultTranslator.Outcome o = translator.finish();
        Assertions.assertTrue(o.failed());
        Assertions.assertEquals("54000", o.error().sqlState());
    }

    @Test
    public void largeResultIsFlushedInPieces() throws Exception {
        translator.begin(ResultTranslator.Exec.simple(PgCommandTag.SELECT));
        translator.onPacket(mysql.columnCount(1));
        translator.onPacket(mysql.columnDef("x", StringType.STRING));
        translator.onPacket(mysql.eof());
        String big = "x".repeat(10_000);
        for (int i = 0; i < 20; i++) {
            translator.onPacket(mysql.row(big));
        }
        Assertions.assertTrue(sunk.size() > 0, "rows went out before the statement ended");
        translator.onPacket(mysql.eof());
        translator.finish();
        Assertions.assertEquals(22, flushAndRead().size());
    }

    @Test
    public void pinnedConfigurationHasProtocol41AndNoDeprecateEof() {
        MysqlCapability pinned = MysqlCapability.DEFAULT_CAPABILITY;
        Assertions.assertTrue(pinned.isProtocol41());
        Assertions.assertFalse(pinned.isDeprecateEof());
        Assertions.assertFalse(pinned.isSessionTrack());
        // EOF is 5 bytes (FE, warnings, status) and OK carries the status and warning words
        Assertions.assertEquals(5, mysql.eof().remaining());
    }

    @Test
    public void simpleProtocolAsksTheResolverForAmbiguousColumns() throws Exception {
        List<PgColumn> resolved = List.of(PgColumn.of("a", PgTypes.TEXT), PgColumn.of("j", PgTypes.JSON));
        translator.begin(ResultTranslator.Exec.simple(PgCommandTag.SELECT, () -> resolved));
        translator.onPacket(mysql.columnCount(2));
        translator.onPacket(mysql.columnDef("a", StringType.STRING));
        translator.onPacket(mysql.columnDef("j", com.starrocks.type.JsonType.JSON));
        translator.onPacket(mysql.eof());
        translator.onPacket(mysql.row("x", "{\"k\": 1}"));
        translator.onPacket(mysql.eof());
        translator.finish();
        var msgs = flushAndRead();
        Assertions.assertEquals("TDC", Wire.types(msgs));
        var t = msgs.get(0);
        Assertions.assertEquals(2, t.int2(0));
        // field "a": name\0 + tableOid(4) attnum(2) typeOid(4) ...; field "j" follows after 18 more bytes
        Assertions.assertEquals(25, t.int4(2 + 2 + 6), "a stays text");
        Assertions.assertEquals(114, t.int4(2 + 2 + 18 + 2 + 6), "j is reported as json");
    }

    @Test
    public void simpleProtocolWithoutAmbiguousColumnsNeverCallsTheResolver() throws Exception {
        translator.begin(ResultTranslator.Exec.simple(PgCommandTag.SELECT, () -> {
            throw new AssertionError("resolver must not run");
        }));
        translator.onPacket(mysql.columnCount(1));
        translator.onPacket(mysql.columnDef("n", com.starrocks.type.IntegerType.INT));
        translator.onPacket(mysql.eof());
        translator.onPacket(mysql.row("1"));
        translator.onPacket(mysql.eof());
        translator.finish();
        Assertions.assertEquals("TDC", Wire.types(flushAndRead()));
    }

    @Test
    public void arrayColumnsAreSentAsPgArrayText() throws Exception {
        PgType textArray = PgTypes.byName("_text");
        List<PgColumn> described = List.of(PgColumn.of("t", textArray));
        translator.begin(new ResultTranslator.Exec(PgCommandTag.SELECT, new short[0], described, false, null));
        translator.onPacket(mysql.columnCount(1));
        translator.onPacket(mysql.columnDef("t", new com.starrocks.type.ArrayType(StringType.STRING)));
        translator.onPacket(mysql.eof());
        translator.onPacket(mysql.row("[\"a\",\"b c\",NULL,\"\"]"));
        translator.onPacket(mysql.eof());
        translator.finish();
        var row = flushAndRead().get(0);
        Assertions.assertEquals("{a,\"b c\",NULL,\"\"}", new String(row.dataRowBytes(0), StandardCharsets.UTF_8));
    }

    @Test
    public void binaryArrayIsRefused() throws Exception {
        List<PgColumn> described = List.of(PgColumn.of("t", PgTypes.byName("_int4")));
        translator.begin(new ResultTranslator.Exec(PgCommandTag.SELECT, new short[] {1}, described, false, null));
        translator.onPacket(mysql.columnCount(1));
        translator.onPacket(mysql.columnDef("t", new com.starrocks.type.ArrayType(com.starrocks.type.IntegerType.INT)));
        translator.onPacket(mysql.eof());
        translator.onPacket(mysql.row("[1,2]"));
        translator.onPacket(mysql.eof());
        translator.finish();
        Assertions.assertEquals("0A000", flushAndRead().get(0).field('C'));
    }
}
