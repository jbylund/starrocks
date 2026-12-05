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
import com.starrocks.pg.api.PgConfig;
import com.starrocks.pg.api.PgDescription;
import com.starrocks.pg.api.PgTypes;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;

/** Byte-level tests of the command dispatch: simple query, the extended protocol, errors and local statements. */
public class PgProtocolHandlerTest {
    private HandlerFixture f;

    @BeforeEach
    public void setUp() {
        f = new HandlerFixture();
    }

    private static String types(List<Wire.Msg> msgs) {
        return Wire.types(msgs);
    }

    // ---- simple query ----------------------------------------------------------------------------------------

    @Test
    public void simpleSelectSendsRowDescriptionRowsCompleteAndReady() throws Exception {
        List<Wire.Msg> m = f.send(Wire.query("select 1"));
        Assertions.assertEquals("TDCZ", types(m));
        Assertions.assertEquals(List.of("select 1"), f.executed);
        Assertions.assertEquals("SELECT 1", m.get(2).cstr(0));
        Assertions.assertEquals('I', m.get(3).body()[0]);
    }

    @Test
    public void everyStatementOfAMultiStatementQueryIsItsOwnComQuery() throws Exception {
        List<Wire.Msg> m = f.send(Wire.query("select 1; select 2;select 3"));
        Assertions.assertEquals("TDCTDCTDCZ", types(m));
        Assertions.assertEquals(List.of("select 1", "select 2", "select 3"), f.executed);
    }

    @Test
    public void localAndExecutableStatementsMixInOneMessage() throws Exception {
        List<Wire.Msg> m = f.send(Wire.query("SET application_name = 'psql'; select 1; show application_name"));
        Assertions.assertEquals("SCTDCTDCZ", types(m));
        Assertions.assertEquals("application_name", m.get(0).cstr(0));
        Assertions.assertEquals("psql", m.get(0).cstr("application_name".length() + 1));
        Assertions.assertEquals("SET", m.get(1).cstr(0));
        Assertions.assertEquals(List.of("select 1"), f.executed, "SET and SHOW never reach ConnectProcessor");
        Assertions.assertEquals("psql", m.get(6).dataRowText(0));
        Assertions.assertEquals("SHOW", m.get(7).cstr(0));
    }

    @Test
    public void firstErrorSkipsTheRestAndOneReadyForQueryEnds() throws Exception {
        f.script = sql -> sql.equals("bad") ? List.of(f.mysql.err("Unknown table 'x'")) : f.oneRow("1");
        List<Wire.Msg> m = f.send(Wire.query("select 1; bad; select 3"));
        Assertions.assertEquals("TDCEZ", types(m));
        Assertions.assertEquals(List.of("select 1", "bad"), f.executed);
        Assertions.assertEquals("42P01", m.get(3).field('C'));
    }

    @Test
    public void sessionStaysUsableAfterAnError() throws Exception {
        f.script = sql -> sql.equals("bad") ? List.of(f.mysql.err("boom")) : f.oneRow("1");
        Assertions.assertEquals("EZ", types(f.send(Wire.query("bad"))));
        Assertions.assertEquals("TDCZ", types(f.send(Wire.query("select 1"))));
    }

    @Test
    public void emptyQueryGetsEmptyQueryResponse() throws Exception {
        Assertions.assertEquals("IZ", types(f.send(Wire.query(""))));
        Assertions.assertEquals("IZ", types(f.send(Wire.query("  ; -- nothing\n"))));
        Assertions.assertTrue(f.executed.isEmpty());
    }

    @Test
    public void okPacketsBecomeCommandComplete() throws Exception {
        f.script = sql -> List.of(f.mysql.ok(3));
        Assertions.assertEquals("INSERT 0 3",
                f.send(Wire.query("insert into t values (1),(2),(3)")).get(0).cstr(0));
        Assertions.assertEquals("UPDATE 3", f.send(Wire.query("update t set a = 1")).get(0).cstr(0));
        Assertions.assertEquals("CREATE TABLE", f.send(Wire.query("create table t (a int)")).get(0).cstr(0));
    }

    // ---- local statements ------------------------------------------------------------------------------------

    @Test
    public void setSendsParameterStatusForChangedReportableSettings() throws Exception {
        List<Wire.Msg> m = f.send(Wire.query("SET DateStyle = 'ISO, DMY'"));
        Assertions.assertEquals("SCZ", types(m));
        Assertions.assertEquals("DateStyle", m.get(0).cstr(0));
        Assertions.assertEquals("ISO, DMY", m.get(0).cstr(10));
        Assertions.assertEquals("ISO, DMY", f.settingValues().get("datestyle"));
        // an unchanged value sends nothing
        Assertions.assertEquals("CZ", types(f.send(Wire.query("SET DateStyle = 'ISO, DMY'"))));
        // a non-reportable setting sends nothing
        Assertions.assertEquals("CZ", types(f.send(Wire.query("SET extra_float_digits = 3"))));
    }

    @Test
    public void resetReportsTheDefaultAgain() throws Exception {
        f.send(Wire.query("SET application_name = 'x'"));
        List<Wire.Msg> m = f.send(Wire.query("RESET application_name"));
        Assertions.assertEquals("SCZ", types(m));
        Assertions.assertEquals("", m.get(0).cstr("application_name".length() + 1));
        Assertions.assertEquals("RESET", m.get(1).cstr(0));
        Assertions.assertEquals("SCZ", types(f.send(Wire.query("SET application_name = 'y'"))));
        Assertions.assertEquals("SCZ", types(f.send(Wire.query("SET application_name TO DEFAULT"))));
    }

    @Test
    public void setTimeZoneAndNamesAndSessionCharacteristics() throws Exception {
        Assertions.assertEquals("SCZ", types(f.send(Wire.query("SET TIME ZONE 'Europe/Paris'"))));
        Assertions.assertEquals("Europe/Paris", f.settingValues().get("timezone"));
        Assertions.assertEquals("CZ", types(f.send(Wire.query("SET NAMES 'UTF8'"))));
        Assertions.assertEquals("CZ", types(f.send(Wire.query("SET SESSION CHARACTERISTICS AS TRANSACTION READ ONLY"))));
        Assertions.assertEquals("CZ", types(f.send(Wire.query("SET search_path TO a, b"))));
        Assertions.assertEquals("a, b", f.settingValues().get("search_path"));
    }

    @Test
    public void badSettingsFailWithPgSqlStates() throws Exception {
        Assertions.assertEquals("42704", f.send(Wire.query("SET nonsense = 1")).get(0).field('C'));
        Assertions.assertEquals("55P02", f.send(Wire.query("SET server_version = '9'")).get(0).field('C'));
        Assertions.assertEquals("22023", f.send(Wire.query("SET client_encoding = 'LATIN1'")).get(0).field('C'));
        Assertions.assertEquals("TDCZ", types(f.send(Wire.query("SHOW nonsense_setting"))),
                "an unknown name is not a local SHOW, so it reaches the processor");
    }

    @Test
    public void showReturnsOneRowWithTheSettingName() throws Exception {
        List<Wire.Msg> m = f.send(Wire.query("SHOW server_version"));
        Assertions.assertEquals("TDCZ", types(m));
        Assertions.assertEquals("server_version", m.get(0).cstr(2));
        Assertions.assertEquals("18.4", m.get(1).dataRowText(0));
        m = f.send(Wire.query("SHOW TIME ZONE"));
        Assertions.assertEquals("TimeZone", m.get(0).cstr(2));
        Assertions.assertEquals("SHOW", m.get(2).cstr(0));
    }

    @Test
    public void showAllListsEverySetting() throws Exception {
        List<Wire.Msg> m = f.send(Wire.query("SHOW ALL"));
        Assertions.assertEquals('T', m.get(0).type());
        Assertions.assertEquals(3, m.get(0).int2(0));
        Assertions.assertTrue(m.size() > 10);
    }

    @Test
    public void transactionStatementsAreNoOpsWithANotice() throws Exception {
        for (String sql : new String[] {"BEGIN", "START TRANSACTION", "COMMIT", "ROLLBACK", "END"}) {
            List<Wire.Msg> m = f.send(Wire.query(sql));
            Assertions.assertEquals("NCZ", types(m), sql);
            Assertions.assertEquals("NOTICE", m.get(0).field('S'));
            Assertions.assertEquals('I', m.get(2).body()[0], "status stays idle");
        }
        Assertions.assertTrue(f.executed.isEmpty());
        Assertions.assertEquals("COMMIT", f.send(Wire.query("END")).get(1).cstr(0));
    }

    @Test
    public void discardAllResetsSettingsAndDropsPreparedStatements() throws Exception {
        f.send(Wire.query("SET application_name = 'x'"));
        f.send(Wire.parse("s", "select 1"), Wire.sync());
        List<Wire.Msg> m = f.send(Wire.query("DISCARD ALL"));
        Assertions.assertEquals("SCZ", types(m), "application_name goes back to its default");
        Assertions.assertEquals("DISCARD ALL", m.get(1).cstr(0));
        Assertions.assertEquals("26000", f.send(Wire.bind("", "s", new String[0]), Wire.sync()).get(0).field('C'));
    }

    @Test
    public void deallocateDropsOneOrAllStatements() throws Exception {
        f.send(Wire.parse("a", "select 1"), Wire.parse("b", "select 2"), Wire.sync());
        Assertions.assertEquals("DEALLOCATE", f.send(Wire.query("DEALLOCATE a")).get(0).cstr(0));
        Assertions.assertEquals("26000", f.send(Wire.query("DEALLOCATE a")).get(0).field('C'));
        Assertions.assertEquals("DEALLOCATE ALL", f.send(Wire.query("DEALLOCATE ALL")).get(0).cstr(0));
        Assertions.assertTrue(f.session.prepared().isEmpty());
    }

    // ---- extended protocol -----------------------------------------------------------------------------------

    @Test
    public void parseBindExecuteSyncRunsOneComQueryWithTypedLiterals() throws Exception {
        List<Wire.Msg> m = f.send(Wire.parse("s1", "select $1, $2", 23), Wire.bind("", "s1", new String[] {"5", "it's"}),
                Wire.execute("", 0), Wire.sync());
        Assertions.assertEquals("12DCZ", types(m));
        Assertions.assertEquals(List.of("select '5'::int, 'it''s'"), f.executed);
        Assertions.assertEquals("SELECT 1", m.get(3).cstr(0));
    }

    @Test
    public void pgStyleLiteralsWhenTheRealDialectIsPresent() throws Exception {
        f.style = PgLiteralFormatter.Style.PG;
        f.rebuild();
        f.send(Wire.parse("s1", "select $1", 23), Wire.bind("", "s1", new String[] {"5"}), Wire.execute("", 0),
                Wire.sync());
        Assertions.assertEquals(List.of("select '5'::int4"), f.executed);
    }

    @Test
    public void nullParameterBecomesNull() throws Exception {
        f.send(Wire.parse("s", "select $1, $2", 23, 0), Wire.bind("", "s", new String[] {null, null}),
                Wire.execute("", 0), Wire.sync());
        Assertions.assertEquals(List.of("select CAST(NULL AS int), NULL"), f.executed);
    }

    @Test
    public void binaryParametersAreDecoded() throws Exception {
        f.send(Wire.parse("s", "select $1, $2", 23, 701),
                Wire.bindBinary("", "s", new byte[][] {ByteBuffer.allocate(4).putInt(7).array(),
                        ByteBuffer.allocate(8).putDouble(2.5).array()}, new int[] {1}),
                Wire.execute("", 0), Wire.sync());
        Assertions.assertEquals(List.of("select '7'::int, '2.5'::double"), f.executed);
    }

    @Test
    public void describeStatementSendsParameterDescriptionAndRowDescription() throws Exception {
        f.describer = (sql, declared, s) -> new PgDescription(List.of(PgTypes.INT4, PgTypes.UNKNOWN),
                List.of(PgColumn.of("a", PgTypes.INT8), PgColumn.of("b", PgTypes.TEXT)));
        List<Wire.Msg> m = f.send(Wire.parse("s", "select a, b from t where x = $1 and y = $2"),
                Wire.describe('S', "s"), Wire.sync());
        Assertions.assertEquals("1tTZ", types(m));
        Wire.Msg pd = m.get(1);
        Assertions.assertEquals(2, pd.int2(0));
        Assertions.assertEquals(23, pd.int4(2));
        Assertions.assertEquals(705, pd.int4(6));
        Wire.Msg rd = m.get(2);
        Assertions.assertEquals(2, rd.int2(0));
        Assertions.assertEquals("a", rd.cstr(2));
        Assertions.assertEquals(20, rd.int4(2 + 2 + 6));
    }

    @Test
    public void describeOfAStatementWithoutResultIsNoData() throws Exception {
        List<Wire.Msg> m = f.send(Wire.parse("s", "insert into t values (1)"), Wire.describe('S', "s"), Wire.sync());
        Assertions.assertEquals("1tnZ", types(m));
        Assertions.assertEquals(0, m.get(1).int2(0));
    }

    @Test
    public void describePortalCarriesTheRequestedFormats() throws Exception {
        f.describer = (sql, declared, s) -> new PgDescription(List.of(),
                List.of(PgColumn.of("a", PgTypes.INT4), PgColumn.of("b", PgTypes.TEXT)));
        List<Wire.Msg> m = f.send(Wire.parse("s", "select a, b from t"), Wire.bind("p", "s", new String[0], 1, 0),
                Wire.describe('P', "p"), Wire.sync());
        Assertions.assertEquals("12TZ", types(m));
        Wire.Msg rd = m.get(2);
        // format codes are the last int16 of each field: "a\0" + 18 bytes, "b\0" + 18 bytes
        Assertions.assertEquals(1, rd.int2(2 + 2 + 16));
        Assertions.assertEquals(0, rd.int2(2 + 2 + 18 + 2 + 16));
    }

    @Test
    public void executeUsesDescribedTypesAndSendsNoSecondRowDescription() throws Exception {
        f.describer = (sql, declared, s) -> new PgDescription(List.of(), List.of(PgColumn.of("c", PgTypes.INT4)));
        List<Wire.Msg> m = f.send(Wire.parse("s", "select 1"), Wire.describe('S', "s"), Wire.bind("", "s", new String[0]),
                Wire.execute("", 0), Wire.sync());
        Assertions.assertEquals("1tT2DCZ", types(m));
    }

    @Test
    public void errorInTheMiddleDiscardsUntilSyncThenRecovers() throws Exception {
        List<Wire.Msg> m = f.send(Wire.parse("s", "select 1"), Wire.bind("", "nope", new String[0]),
                Wire.execute("", 0), Wire.describe('S', "s"), Wire.flush(), Wire.sync());
        Assertions.assertEquals("1EZ", types(m), "Execute, Describe and Flush after the error are discarded");
        Assertions.assertEquals("26000", m.get(1).field('C'));
        Assertions.assertTrue(f.executed.isEmpty());
        // and the connection works again
        m = f.send(Wire.bind("", "s", new String[0]), Wire.execute("", 0), Wire.sync());
        Assertions.assertEquals("2DCZ", types(m));
    }

    @Test
    public void failingStatementInExtendedProtocolIsAnErrorThenSyncRecovers() throws Exception {
        f.script = sql -> List.of(f.mysql.err("Unknown table 't'"));
        List<Wire.Msg> m = f.send(Wire.parse("s", "select * from t"), Wire.bind("", "s", new String[0]),
                Wire.execute("", 0), Wire.execute("", 0), Wire.sync());
        Assertions.assertEquals("12EZ", types(m));
        Assertions.assertEquals("42P01", m.get(2).field('C'));
        Assertions.assertEquals(1, f.executed.size(), "the second Execute was discarded");
    }

    @Test
    public void unknownStatementAndPortalAndParameterCountErrors() throws Exception {
        Assertions.assertEquals("26000", f.send(Wire.bind("", "ghost", new String[0]), Wire.sync()).get(0).field('C'));
        Assertions.assertEquals("34000", f.send(Wire.execute("ghost", 0), Wire.sync()).get(0).field('C'));
        Assertions.assertEquals("34000", f.send(Wire.describe('P', "ghost"), Wire.sync()).get(0).field('C'));
        Assertions.assertEquals("26000", f.send(Wire.describe('S', "ghost"), Wire.sync()).get(0).field('C'));
        f.send(Wire.parse("s", "select $1"), Wire.sync());
        Wire.Msg e = f.send(Wire.bind("", "s", new String[] {"1", "2"}), Wire.sync()).get(0);
        Assertions.assertEquals("08P01", e.field('C'));
    }

    @Test
    public void parseRejectsMultipleStatementsAndDuplicateNames() throws Exception {
        Assertions.assertEquals("42601", f.send(Wire.parse("s", "select 1; select 2"), Wire.sync()).get(0).field('C'));
        f.send(Wire.parse("dup", "select 1"), Wire.sync());
        Assertions.assertEquals("42P05", f.send(Wire.parse("dup", "select 2"), Wire.sync()).get(0).field('C'));
        // the unnamed statement is replaced silently
        Assertions.assertEquals("11Z", types(f.send(Wire.parse("", "select 1"), Wire.parse("", "select 2"), Wire.sync())));
    }

    @Test
    public void emptyParseGivesEmptyQueryResponseOnExecute() throws Exception {
        List<Wire.Msg> m = f.send(Wire.parse("", ""), Wire.bind("", "", new String[0]), Wire.execute("", 0), Wire.sync());
        Assertions.assertEquals("12IZ", types(m));
    }

    @Test
    public void closeStatementAndPortalAlwaysAnswerCloseComplete() throws Exception {
        f.send(Wire.parse("s", "select 1"), Wire.bind("p", "s", new String[0]), Wire.flush());
        Assertions.assertEquals("33Z", types(f.send(Wire.close('S', "s"), Wire.close('P', "p"), Wire.sync())));
        Assertions.assertEquals("3Z", types(f.send(Wire.close('S', "never-existed"), Wire.sync())));
        Assertions.assertTrue(f.session.prepared().isEmpty());
    }

    @Test
    public void flushSendsWhatIsBufferedWithoutReadyForQuery() throws Exception {
        f.handler.handle(Wire.parse("s", "select 1"));
        Assertions.assertEquals("", types(f.flushedWithoutForcing()), "nothing is sent before Flush or Sync");
        f.handler.handle(Wire.flush());
        Assertions.assertEquals("1", types(f.flushedWithoutForcing()));
    }

    @Test
    public void executingALocalStatementThroughTheExtendedProtocol() throws Exception {
        List<Wire.Msg> m = f.send(Wire.parse("s", "SET application_name = 'p'"), Wire.bind("", "s", new String[0]),
                Wire.execute("", 0), Wire.sync());
        Assertions.assertEquals("12SCZ", types(m));
        Assertions.assertTrue(f.executed.isEmpty());
    }

    @Test
    public void describeOfShowReturnsItsColumn() throws Exception {
        List<Wire.Msg> m = f.send(Wire.parse("s", "SHOW application_name"), Wire.describe('S', "s"), Wire.sync());
        Assertions.assertEquals("1tTZ", types(m));
        Assertions.assertEquals("application_name", m.get(2).cstr(2));
    }

    @Test
    public void aFailingDescriberIsAnErrorResponseAndTheSessionRecovers() throws Exception {
        f.describer = (sql, declared, s) -> {
            throw HandlerFixture.error("42P01", "relation \"t\" does not exist");
        };
        List<Wire.Msg> m = f.send(Wire.parse("s", "select * from t"), Wire.describe('S', "s"), Wire.sync());
        Assertions.assertEquals("1EZ", types(m));
        Assertions.assertEquals("42P01", m.get(1).field('C'));
    }

    // ---- partial fetch ---------------------------------------------------------------------------------------

    @Test
    public void maxRowsSuspendsThePortalAndLaterExecutesContinue() throws Exception {
        f.script = sql -> f.rows("a", "b", "c", "d", "e");
        f.send(Wire.parse("s", "select c from t"), Wire.bind("p", "s", new String[0]), Wire.flush());
        List<Wire.Msg> m = f.send(Wire.execute("p", 2), Wire.flush());
        Assertions.assertEquals("DDs", types(m));
        Assertions.assertEquals("a", m.get(0).dataRowText(0));
        Assertions.assertEquals("b", m.get(1).dataRowText(0));
        m = f.send(Wire.execute("p", 2), Wire.flush());
        Assertions.assertEquals("DDs", types(m));
        Assertions.assertEquals("c", m.get(0).dataRowText(0));
        m = f.send(Wire.execute("p", 2), Wire.sync());
        Assertions.assertEquals("DCZ", types(m));
        Assertions.assertEquals("SELECT 1", m.get(1).cstr(0), "the tag counts the rows of the last call");
        Assertions.assertEquals(1, f.executed.size(), "the statement ran once");
    }

    @Test
    public void maxRowsLargerThanTheResultCompletesAtOnce() throws Exception {
        f.script = sql -> f.rows("a", "b");
        List<Wire.Msg> m = f.send(Wire.parse("s", "select c from t"), Wire.bind("p", "s", new String[0]),
                Wire.execute("p", 10), Wire.flush());
        Assertions.assertEquals("12DDC", types(m));
        Assertions.assertEquals("SELECT 2", m.get(4).cstr(0));
    }

    @Test
    public void portalOverTheBufferLimitFailsWith54000() throws Exception {
        f = new HandlerFixture(PgConfig.of(Map.of(PgConfig.PG_PORTAL_BUFFER_BYTES, "40")));
        f.script = sql -> f.rows("0123456789", "0123456789", "0123456789", "0123456789");
        List<Wire.Msg> m = f.send(Wire.parse("s", "select c from t"), Wire.bind("p", "s", new String[0]),
                Wire.execute("p", 1), Wire.sync());
        Assertions.assertEquals("12EZ", types(m));
        Assertions.assertEquals("54000", m.get(2).field('C'));
    }

    @Test
    public void maxRowsOnAStatementWithoutRowsCompletesWithItsTag() throws Exception {
        f.script = sql -> List.of(f.mysql.ok(4));
        List<Wire.Msg> m = f.send(Wire.parse("s", "insert into t select 1"), Wire.bind("p", "s", new String[0]),
                Wire.execute("p", 1), Wire.sync());
        Assertions.assertEquals("12CZ", types(m));
        Assertions.assertEquals("INSERT 0 4", m.get(2).cstr(0));
    }

    @Test
    public void portalsDieAtSyncUnlessInATransactionBlock() throws Exception {
        f.send(Wire.parse("s", "select 1"), Wire.bind("p", "s", new String[0]), Wire.sync());
        Assertions.assertEquals("34000", f.send(Wire.execute("p", 0), Wire.sync()).get(0).field('C'));
        f.send(Wire.query("BEGIN"));
        f.send(Wire.bind("p", "s", new String[0]), Wire.sync());
        Assertions.assertEquals("DCZ", types(f.send(Wire.execute("p", 0), Wire.sync())));
    }

    // ---- binary results --------------------------------------------------------------------------------------

    @Test
    public void binaryResultOfAnUnsupportedTypeIsRefusedAtBind() throws Exception {
        f.describer = (sql, declared, s) -> new PgDescription(List.of(), List.of(PgColumn.of("n", PgTypes.INTERVAL)));
        f.send(Wire.parse("s", "select n from t"), Wire.describe('S', "s"), Wire.flush());
        List<Wire.Msg> m = f.send(Wire.bind("", "s", new String[0], 1), Wire.sync());
        Assertions.assertEquals("EZ", types(m));
        Assertions.assertEquals("0A000", m.get(0).field('C'));
    }

    @Test
    public void binaryResultOfSupportedTypesIsEncoded() throws Exception {
        f.describer = (sql, declared, s) -> new PgDescription(List.of(), List.of(PgColumn.of("c", PgTypes.INT4)));
        f.send(Wire.parse("s", "select 1"), Wire.describe('S', "s"), Wire.flush());
        List<Wire.Msg> m = f.send(Wire.bind("", "s", new String[0], 1), Wire.execute("", 0), Wire.sync());
        Assertions.assertEquals("2DCZ", types(m));
        Assertions.assertArrayEquals(new byte[] {0, 0, 0, 1}, m.get(1).dataRowBytes(0));
    }

    // ---- protocol-level --------------------------------------------------------------------------------------

    @Test
    public void terminateClosesTheConnection() throws Exception {
        Assertions.assertEquals(PgProtocolHandler.Next.CLOSE, f.handler.handle(Wire.terminate()));
    }

    @Test
    public void functionCallAndCopyDataAreNotSupported() throws Exception {
        List<Wire.Msg> m = f.send(Wire.msg('F', new byte[8]));
        Assertions.assertEquals("EZ", types(m));
        Assertions.assertEquals("0A000", m.get(0).field('C'));
        m = f.send(Wire.msg('d', new byte[3]));
        Assertions.assertEquals("E", types(m));
        Assertions.assertEquals("0A000", m.get(0).field('C'));
    }

    @Test
    public void unknownMessageTypeIsAFatalProtocolViolation() throws Exception {
        PgProtocolHandler.Next next = f.handler.handle(Wire.msg('!', new byte[0]));
        Assertions.assertEquals(PgProtocolHandler.Next.CLOSE, next);
        Wire.Msg e = f.flushed().get(0);
        Assertions.assertEquals("FATAL", e.field('S'));
        Assertions.assertEquals("08P01", e.field('C'));
    }

    @Test
    public void malformedMessageBodiesAreFatal() throws Exception {
        Assertions.assertEquals(PgProtocolHandler.Next.CLOSE, f.handler.handle(Wire.msg('Q', new byte[] {'a', 'b'})));
        Assertions.assertEquals("08P01", f.flushed().get(0).field('C'));
        Assertions.assertEquals(PgProtocolHandler.Next.CLOSE, f.handler.handle(Wire.msg('B', new byte[] {0, 0, 0})));
        Assertions.assertEquals("08P01", f.flushed().get(0).field('C'));
    }

    @Test
    public void passwordMessageAfterAuthenticationIsAViolation() throws Exception {
        Assertions.assertEquals(PgProtocolHandler.Next.CLOSE, f.handler.handle(Wire.msg('p', new byte[] {'x', 0})));
    }

    @Test
    public void retriedStatementDoesNotDuplicateOutput() throws Exception {
        // the processor sends part of a result, then StmtExecutor retries: MysqlChannel.reset() before the rerun
        f.script = sql -> {
            translatorReset(f);
            return f.oneRow("9");
        };
        List<Wire.Msg> m = f.send(Wire.query("select 9"));
        Assertions.assertEquals("TDCZ", types(m));
    }

    private static void translatorReset(HandlerFixture f) {
        f.translator.reset();
    }

    // ---- savepoints and cursors ----------------------------------------------------------------------------

    @Test
    public void savepointsAreNoOpsWithANotice() throws Exception {
        for (String sql : new String[] {"SAVEPOINT x", "RELEASE SAVEPOINT x", "RELEASE x", "ROLLBACK TO SAVEPOINT x",
                "ROLLBACK TO x"}) {
            List<Wire.Msg> m = f.send(Wire.query(sql));
            Assertions.assertEquals("NCZ", types(m), sql);
        }
        Assertions.assertTrue(f.executed.isEmpty());
    }

    @Test
    public void cursorDeclareFetchMoveClose() throws Exception {
        f.script = sql -> f.rows("a", "b", "c", "d", "e");
        List<Wire.Msg> m = f.send(Wire.query("BEGIN; DECLARE c1 CURSOR WITHOUT HOLD FOR select c from t"));
        Assertions.assertEquals("NCCZ", types(m));
        Assertions.assertEquals("DECLARE CURSOR", m.get(2).cstr(0));
        Assertions.assertEquals(List.of("select c from t"), f.executed);

        m = f.send(Wire.query("FETCH 2 FROM c1"));
        Assertions.assertEquals("TDDCZ", types(m));
        Assertions.assertEquals("a", m.get(1).dataRowText(0));
        Assertions.assertEquals("b", m.get(2).dataRowText(0));
        Assertions.assertEquals("FETCH 2", m.get(3).cstr(0));

        m = f.send(Wire.query("MOVE FORWARD 1 IN c1"));
        Assertions.assertEquals("CZ", types(m));
        Assertions.assertEquals("MOVE 1", m.get(0).cstr(0));

        m = f.send(Wire.query("FETCH NEXT c1"));
        Assertions.assertEquals("TDCZ", types(m));
        Assertions.assertEquals("d", m.get(1).dataRowText(0));
        Assertions.assertEquals("FETCH 1", m.get(2).cstr(0));

        m = f.send(Wire.query("fetch forward all from c1"));
        Assertions.assertEquals("TDCZ", types(m));
        Assertions.assertEquals("FETCH 1", m.get(2).cstr(0));
        m = f.send(Wire.query("FETCH ALL c1"));
        Assertions.assertEquals("TCZ", types(m), "an exhausted cursor still describes its columns");
        Assertions.assertEquals("FETCH 0", m.get(1).cstr(0));

        m = f.send(Wire.query("CLOSE c1"));
        Assertions.assertEquals("CLOSE CURSOR", m.get(0).cstr(0));
        Assertions.assertEquals("34000", f.send(Wire.query("FETCH 1 FROM c1")).get(0).field('C'));
        Assertions.assertEquals("34000", f.send(Wire.query("CLOSE c1")).get(0).field('C'));
        Assertions.assertEquals(1, f.executed.size(), "the query ran once");
    }

    @Test
    public void cursorsCloseAtCommitUnlessWithHold() throws Exception {
        f.script = sql -> f.rows("a", "b");
        f.send(Wire.query("BEGIN; DECLARE c1 CURSOR FOR select 1; DECLARE c2 CURSOR WITH HOLD FOR select 2"));
        f.send(Wire.query("SAVEPOINT s; ROLLBACK TO s"));
        Assertions.assertEquals("TDCZ", types(f.send(Wire.query("FETCH 1 FROM c1"))), "ROLLBACK TO keeps cursors");
        f.send(Wire.query("COMMIT"));
        Assertions.assertEquals("34000", f.send(Wire.query("FETCH 1 FROM c1")).get(0).field('C'));
        Assertions.assertEquals("TDCZ", types(f.send(Wire.query("FETCH 1 FROM c2"))));
        f.send(Wire.query("DISCARD ALL"));
        Assertions.assertEquals("34000", f.send(Wire.query("FETCH 1 FROM c2")).get(0).field('C'));
        f.send(Wire.query("DECLARE c3 CURSOR FOR select 3"));
        Assertions.assertEquals("CLOSE CURSOR ALL", f.send(Wire.query("CLOSE ALL")).get(0).cstr(0));
        Assertions.assertEquals("34000", f.send(Wire.query("FETCH 1 FROM c3")).get(0).field('C'));
    }

    @Test
    public void cursorErrors() throws Exception {
        f.script = sql -> f.rows("a");
        f.send(Wire.query("DECLARE c1 CURSOR FOR select 1"));
        Assertions.assertEquals("42P03", f.send(Wire.query("DECLARE c1 CURSOR FOR select 1")).get(0).field('C'));
        Assertions.assertEquals("0A000", f.send(Wire.query("DECLARE c9 BINARY CURSOR FOR select 1")).get(0).field('C'));
        for (String sql : new String[] {"FETCH BACKWARD 1 FROM c1", "FETCH PRIOR FROM c1", "FETCH LAST FROM c1",
                "FETCH ABSOLUTE 1 FROM c1", "FETCH -1 FROM c1", "MOVE FIRST IN c1"}) {
            Assertions.assertEquals("0A000", f.send(Wire.query(sql)).get(0).field('C'), sql);
        }
        Assertions.assertEquals("42601", f.send(Wire.query("DECLARE c2 CURSOR")).get(0).field('C'));
        // a failing inner query: the error comes from the processor and no cursor is made
        f.script = sql -> List.of(f.mysql.err("Unknown table 'x'"));
        Assertions.assertEquals("42P01", f.send(Wire.query("DECLARE c3 CURSOR FOR select * from x")).get(0).field('C'));
        Assertions.assertEquals("34000", f.send(Wire.query("FETCH 1 FROM c3")).get(0).field('C'));
    }

    @Test
    public void cursorOverTheBufferLimitFailsWith54000() throws Exception {
        f = new HandlerFixture(PgConfig.of(Map.of(PgConfig.PG_PORTAL_BUFFER_BYTES, "40")));
        f.script = sql -> f.rows("0123456789", "0123456789", "0123456789", "0123456789");
        List<Wire.Msg> m = f.send(Wire.query("DECLARE c1 CURSOR FOR select c from t"));
        Assertions.assertEquals("EZ", types(m));
        Assertions.assertEquals("54000", m.get(0).field('C'));
    }

    @Test
    public void cursorsOverTheExtendedProtocolDescribeFromTheCursor() throws Exception {
        f.script = sql -> f.rows("a", "b", "c");
        f.send(Wire.parse("d", "DECLARE c1 CURSOR FOR select c from t"), Wire.bind("", "d", new String[0]),
                Wire.execute("", 0), Wire.sync());
        List<Wire.Msg> m = f.send(Wire.parse("f", "FETCH FORWARD 2 FROM c1"), Wire.describe('S', "f"),
                Wire.bind("", "f", new String[0]), Wire.describe('P', ""), Wire.execute("", 0), Wire.sync());
        Assertions.assertEquals("1tT2TDDCZ", types(m));
        Assertions.assertEquals("a", m.get(5).dataRowText(0));
        Assertions.assertEquals("FETCH 2", m.get(7).cstr(0));
    }

    @Test
    public void showTransactionIsolationUsesTheCanonicalColumnName() throws Exception {
        for (String sql : new String[] {"SHOW transaction isolation level", "SHOW  TRANSACTION   ISOLATION LEVEL",
                "show transaction_isolation", "SHOW TRANSACTION_ISOLATION"}) {
            List<Wire.Msg> m = f.send(Wire.query(sql));
            Assertions.assertEquals("TDCZ", types(m), sql);
            Assertions.assertEquals("transaction_isolation", m.get(0).cstr(2), sql);
        }
    }

    @Test
    public void describeAndCloseOfAPortalNameReachSqlCursors() throws Exception {
        f.script = sql -> f.rows("a", "b", "c");
        // psycopg 3 server-side cursor: DECLARE, Describe Portal on the cursor name, then SQL FETCH
        f.send(Wire.query("BEGIN"));
        f.send(Wire.parse("", "DECLARE \"Srv1\" CURSOR FOR select c from t"), Wire.bind("", "", new String[0]),
                Wire.execute("", 0), Wire.sync());
        List<Wire.Msg> m = f.send(Wire.describe('P', "Srv1"), Wire.sync());
        Assertions.assertEquals("TZ", types(m));
        Assertions.assertEquals(1, m.get(0).int2(0));
        Assertions.assertEquals("c", m.get(0).cstr(2));
        Assertions.assertEquals("34000", f.send(Wire.describe('P', "srv1"), Wire.sync()).get(0).field('C'),
                "a quoted cursor name keeps its case");
        m = f.send(Wire.parse("", "FETCH FORWARD 2 FROM \"Srv1\""), Wire.bind("", "", new String[0]),
                Wire.describe('P', ""), Wire.execute("", 0), Wire.sync());
        Assertions.assertEquals("12TDDCZ", types(m));
        Assertions.assertEquals("FETCH 2", m.get(5).cstr(0));
        // Close with kind P drops the cursor
        Assertions.assertEquals("3Z", types(f.send(Wire.close('P', "Srv1"), Wire.sync())));
        Assertions.assertEquals("34000", f.send(Wire.describe('P', "Srv1"), Wire.sync()).get(0).field('C'));
        Assertions.assertEquals("34000", f.send(Wire.query("FETCH 1 FROM \"Srv1\"")).get(0).field('C'));
    }
}
