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

import com.starrocks.mysql.MysqlCapability;
import com.starrocks.pg.api.PgConfig;
import com.starrocks.pg.api.PgDescription;
import com.starrocks.pg.api.PgSettingsRegistry;
import com.starrocks.pg.api.PgSqlException;
import com.starrocks.pg.api.PgStatementDescriber;
import com.starrocks.pg.wire.adapter.MysqlPackets;
import com.starrocks.type.IntegerType;
import com.starrocks.type.StringType;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** A handler wired to fakes: a statement runner that plays back MySQL packets, and a canned describer. */
public final class HandlerFixture {
    public final ByteArrayOutputStream sunk = new ByteArrayOutputStream();
    public final PgOutput out = new PgOutput((b, o, l) -> sunk.write(b, o, l));
    public final ResultTranslator translator = new ResultTranslator(out);
    public final PgSessionImpl session = new PgSessionImpl(null);
    public final List<String> executed = new ArrayList<>();
    public final MysqlPackets mysql = new MysqlPackets(MysqlCapability.DEFAULT_CAPABILITY);
    public final PgConfig config;
    public PgProtocolHandler handler;
    /** What the fake processor answers for a statement text; the default is a one-column, one-row SELECT. */
    public Function<String, List<ByteBuffer>> script = sql -> oneRow("1");
    public PgStatementDescriber describer = (sql, declared, s) -> new PgDescription(List.of(), null);
    public PgLiteralFormatter.Style style = PgLiteralFormatter.Style.STARROCKS;
    private PgSettingsRegistry settings;

    public HandlerFixture() {
        this(PgConfig.defaults());
    }

    public HandlerFixture(PgConfig config) {
        this.config = config;
        rebuild();
    }

    public void rebuild() {
        settings = new FallbackSettings(config);
        FallbackSplitter splitter = new FallbackSplitter(n -> settings.get(session, n).isPresent());
        handler = new PgProtocolHandler(session, out, translator, sql -> {
            executed.add(sql);
            for (ByteBuffer packet : script.apply(sql)) {
                translator.onPacket(packet);
            }
        }, config, splitter, settings, (sql, declared, s) -> describer.describe(sql, declared, s), style,
                PgMetrics.get());
    }

    public List<ByteBuffer> oneRow(String value) {
        return List.of(mysql.columnCount(1), mysql.columnDef("c", IntegerType.INT), mysql.eof(), mysql.row(value),
                mysql.eof());
    }

    public List<ByteBuffer> rows(String... values) {
        List<ByteBuffer> p = new ArrayList<>();
        p.add(mysql.columnCount(1));
        p.add(mysql.columnDef("c", StringType.STRING));
        p.add(mysql.eof());
        for (String v : values) {
            p.add(mysql.row(v));
        }
        p.add(mysql.eof());
        return p;
    }

    /** Sends the messages, then returns everything flushed to the socket since the last call. */
    public List<Wire.Msg> send(PgFrontendDecoder.Message... messages) throws Exception {
        for (PgFrontendDecoder.Message m : messages) {
            handler.handle(m);
        }
        return flushed();
    }

    public List<Wire.Msg> flushed() throws IOException {
        List<Wire.Msg> msgs = Wire.read(sunk.toByteArray());
        sunk.reset();
        return msgs;
    }

    /** Whatever has been flushed so far, without forcing a flush. */
    public List<Wire.Msg> flushedWithoutForcing() {
        List<Wire.Msg> msgs = Wire.read(sunk.toByteArray());
        sunk.reset();
        return msgs;
    }

    public Map<String, String> settingValues() {
        return session.settingValues();
    }

    public static PgDescription describe(com.starrocks.pg.api.PgType... params) {
        return new PgDescription(List.of(params), null);
    }

    public static PgSqlException error(String state, String message) {
        return new PgSqlException(state, message);
    }
}
