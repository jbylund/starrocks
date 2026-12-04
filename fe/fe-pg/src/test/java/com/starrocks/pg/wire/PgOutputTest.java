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

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Random;

public class PgOutputTest {
    private final ByteArrayOutputStream sunk = new ByteArrayOutputStream();
    private final PgOutput out = new PgOutput((b, o, l) -> sunk.write(b, o, l));

    @Test
    public void messagesHaveTypeAndLength() throws IOException {
        out.begin('Z').int1('I').end();
        out.flush();
        Assertions.assertArrayEquals(new byte[] {'Z', 0, 0, 0, 5, 'I'}, sunk.toByteArray());
    }

    @Test
    public void authenticationOkAndCleartextRequest() throws IOException {
        out.begin('R').int4(0).end();
        out.begin('R').int4(3).end();
        out.flush();
        Assertions.assertArrayEquals(new byte[] {'R', 0, 0, 0, 8, 0, 0, 0, 0, 'R', 0, 0, 0, 8, 0, 0, 0, 3},
                sunk.toByteArray());
    }

    @Test
    public void parameterStatusAndBackendKeyData() throws IOException {
        out.begin('S').cstring("server_version").cstring("14.0").end();
        out.begin('K').int4(7).int4(0x01020304).end();
        out.flush();
        List<Wire.Msg> msgs = Wire.read(sunk.toByteArray());
        Assertions.assertEquals("SK", Wire.types(msgs));
        Assertions.assertEquals("server_version", msgs.get(0).cstr(0));
        Assertions.assertEquals("14.0", msgs.get(0).cstr(15));
        Assertions.assertEquals(7, msgs.get(1).int4(0));
        Assertions.assertEquals(0x01020304, msgs.get(1).int4(4));
    }

    @Test
    public void errorResponseFields() throws IOException {
        PgError.error("42P01", "relation \"t\" does not exist").writeTo(out, 'E');
        out.flush();
        Wire.Msg m = Wire.read(sunk.toByteArray()).get(0);
        Assertions.assertEquals('E', m.type());
        Assertions.assertEquals("ERROR", m.field('S'));
        Assertions.assertEquals("42P01", m.field('C'));
        Assertions.assertEquals("relation \"t\" does not exist", m.field('M'));
        Assertions.assertNull(m.field('P'));
        Assertions.assertEquals(0, m.body()[m.body().length - 1]);
    }

    @Test
    public void errorResponseCarriesPosition() throws IOException {
        new PgError("ERROR", "42601", "syntax error", 15).writeTo(out, 'E');
        out.flush();
        Assertions.assertEquals("15", Wire.read(sunk.toByteArray()).get(0).field('P'));
    }

    @Test
    public void markRewindDropsUnflushedBytesButNotAfterFlush() throws IOException {
        out.begin('1').end();
        out.mark();
        out.begin('2').end();
        Assertions.assertTrue(out.rewind());
        out.flush();
        Assertions.assertEquals("1", Wire.types(Wire.read(sunk.toByteArray())));
        sunk.reset();
        out.mark();
        out.begin('3').end();
        out.flush();
        Assertions.assertFalse(out.rewind(), "bytes already sent cannot be taken back");
    }

    @Test
    public void abortMessageKeepsEarlierMessages() throws IOException {
        out.begin('1').end();
        out.begin('D').int2(3);
        out.abortMessage();
        out.flush();
        Assertions.assertEquals("1", Wire.types(Wire.read(sunk.toByteArray())));
    }

    @Test
    public void flushIfLargeSendsOnlyPastTheThreshold() throws IOException {
        out.begin('D').bytes(new byte[100]).end();
        out.flushIfLarge();
        Assertions.assertEquals(0, sunk.size());
        out.begin('D').bytes(new byte[PgOutput.AUTO_FLUSH_BYTES]).end();
        out.flushIfLarge();
        Assertions.assertTrue(sunk.size() > PgOutput.AUTO_FLUSH_BYTES);
    }

    @Test
    public void decoderSplitsMessagesAcrossArbitraryChunks() {
        byte[] stream = new Wire.Buf().i1('Q').i4(4 + 9).cstr("select 1").i1('S').i4(4).i1('X').i4(4).done();
        for (int chunk = 1; chunk <= stream.length; chunk++) {
            PgFrontendDecoder d = new PgFrontendDecoder(1024);
            StringBuilder types = new StringBuilder();
            for (int i = 0; i < stream.length; i += chunk) {
                d.feed(ByteBuffer.wrap(stream, i, Math.min(chunk, stream.length - i)));
                PgFrontendDecoder.Message m;
                while ((m = d.poll()) != null) {
                    types.append(m.type());
                }
            }
            Assertions.assertEquals("QSX", types.toString(), "chunk size " + chunk);
            Assertions.assertEquals(0, d.pending());
        }
    }

    @Test
    public void decoderRejectsBadLengths() {
        PgFrontendDecoder d = new PgFrontendDecoder(100);
        d.feed(new byte[] {'Q', 0, 0, 0, 3});
        Assertions.assertThrows(PgInput.ProtocolViolation.class, d::poll);
        PgFrontendDecoder big = new PgFrontendDecoder(100);
        big.feed(new byte[] {'Q', 0x7f, (byte) 0xff, (byte) 0xff, (byte) 0xff});
        Assertions.assertThrows(PgInput.ProtocolViolation.class, big::poll);
    }

    /** Stands in for the fuzz target on the message reader: random bytes never fail with anything else. */
    @Test
    public void decoderAndReaderSurviveRandomBytes() {
        Random rnd = new Random(42);
        for (int round = 0; round < 2000; round++) {
            byte[] junk = new byte[rnd.nextInt(64)];
            rnd.nextBytes(junk);
            PgFrontendDecoder d = new PgFrontendDecoder(64);
            try {
                d.feed(junk);
                PgFrontendDecoder.Message m;
                while ((m = d.poll()) != null) {
                    PgInput in = new PgInput(m.body());
                    in.cstring();
                    in.int4();
                }
            } catch (PgInput.ProtocolViolation expected) {
                // the only allowed failure
            }
        }
    }

    @Test
    public void inputRejectsMalformedBodies() {
        Assertions.assertThrows(PgInput.ProtocolViolation.class, () -> new PgInput(new byte[] {'a', 'b'}).cstring());
        Assertions.assertThrows(PgInput.ProtocolViolation.class, () -> new PgInput(new byte[] {1, 2}).int4());
        Assertions.assertThrows(PgInput.ProtocolViolation.class,
                () -> new PgInput(new byte[] {(byte) 0xC3, 0x28, 0}).cstring());
        Assertions.assertEquals("é", new PgInput(new byte[] {(byte) 0xC3, (byte) 0xA9, 0}).cstring());
    }
}
