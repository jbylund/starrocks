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

import com.starrocks.pg.api.Kind;
import com.starrocks.pg.api.PgColumn;
import com.starrocks.pg.api.PgConfig;
import com.starrocks.pg.api.PgDescription;
import com.starrocks.pg.api.PgSettingsRegistry;
import com.starrocks.pg.api.PgSqlException;
import com.starrocks.pg.api.PgStatement;
import com.starrocks.pg.api.PgStatementDescriber;
import com.starrocks.pg.api.PgStatementSplitter;
import com.starrocks.pg.api.PgType;
import com.starrocks.pg.api.PgTypes;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Runs the PG command loop for one authenticated connection: it takes decoded frontend messages and writes the
 * replies, handing executable statements to a {@link StatementRunner} (the adapter's {@code processOnce}) and
 * reading the results back through the {@link ResultTranslator}.
 *
 * <p>Message flow follows the table in the WS2 design doc: simple query runs one {@code COM_QUERY} per statement;
 * the extended protocol keeps prepared statements and portals in {@link PgSessionImpl}, renders bound parameters as
 * literals at Execute, and after an error discards messages until Sync.
 */
public final class PgProtocolHandler {
    /** Runs one statement text through {@code ConnectProcessor}; the packets it writes reach the translator. */
    public interface StatementRunner {
        void run(String sql) throws Exception;
    }

    /** What the caller does after a message. */
    public enum Next {
        CONTINUE,
        CLOSE
    }

    private final PgSessionImpl session;
    private final PgOutput out;
    private final ResultTranslator translator;
    private final StatementRunner runner;
    private final PgConfig config;
    private final PgStatementSplitter splitter;
    private final PgSettingsRegistry settings;
    private final PgStatementDescriber describer;
    private final PgLiteralFormatter.Style style;
    private final PgMetrics metrics;
    private final LocalStatements local;
    private final CursorStatements cursors;

    /** After an error in the extended protocol, everything up to the next Sync is ignored. */
    private boolean ignoreTillSync;
    /** Whether the client opened a transaction block; only decides how long portals live. */
    private boolean inTxBlock;

    public PgProtocolHandler(PgSessionImpl session, PgOutput out, ResultTranslator translator, StatementRunner runner,
                             PgConfig config, PgStatementSplitter splitter, PgSettingsRegistry settings,
                             PgStatementDescriber describer, PgLiteralFormatter.Style style, PgMetrics metrics) {
        this.session = session;
        this.out = out;
        this.translator = translator;
        this.runner = runner;
        this.config = config;
        this.splitter = splitter;
        this.settings = settings;
        this.describer = describer;
        this.style = style;
        this.metrics = metrics;
        this.local = new LocalStatements(settings, session);
        this.cursors = new CursorStatements(session, out, translator, runner, config, this::resolveText);
        session.useSettings(settings);
    }

    /** The settings reported to the client at startup. */
    public Map<String, String> reportableSettings() {
        return settings.reportable(session);
    }

    /** Handles one message. Statement runner failures propagate: they mean the connection is unusable. */
    public Next handle(PgFrontendDecoder.Message m) throws Exception {
        try {
            return dispatch(m);
        } catch (PgInput.ProtocolViolation e) {
            metrics.protocolError();
            out.discard();
            PgError.fatal("08P01", e.getMessage()).writeTo(out, 'E');
            out.flush();
            return Next.CLOSE;
        }
    }

    private Next dispatch(PgFrontendDecoder.Message m) throws Exception {
        char type = m.type();
        if (type == 'X') {
            return Next.CLOSE;
        }
        if (ignoreTillSync && type != 'S') {
            return Next.CONTINUE;
        }
        PgInput in = new PgInput(m.body());
        switch (type) {
            case 'Q':
                simpleQuery(in);
                break;
            case 'P':
                parse(in);
                break;
            case 'B':
                bind(in);
                break;
            case 'D':
                describe(in);
                break;
            case 'E':
                execute(in);
                break;
            case 'C':
                close(in);
                break;
            case 'S':
                sync();
                break;
            case 'H':
                out.flush();
                break;
            case 'F':
                PgError.error("0A000", "the function call protocol is not supported").writeTo(out, 'E');
                readyForQuery();
                break;
            case 'd':
            case 'c':
            case 'f':
                PgError.error("0A000", "COPY is not supported").writeTo(out, 'E');
                out.flush();
                break;
            case 'p':
                throw new PgInput.ProtocolViolation("unexpected password message");
            default:
                throw new PgInput.ProtocolViolation("invalid frontend message type " + (int) type);
        }
        return Next.CONTINUE;
    }

    private void readyForQuery() throws IOException {
        out.begin('Z').int1('I').end();
        out.flush();
    }

    // ---- simple query --------------------------------------------------------------------------------------

    private void simpleQuery(PgInput in) throws Exception {
        String text = in.cstring();
        List<PgStatement> statements;
        try {
            statements = splitter.split(text, session);
        } catch (PgSqlException e) {
            PgError.of(e).writeTo(out, 'E');
            readyForQuery();
            return;
        }
        if (statements.isEmpty()) {
            out.begin('I').end();
            readyForQuery();
            return;
        }
        for (PgStatement stmt : statements) {
            boolean ok;
            if (stmt.kind() == Kind.LOCAL) {
                ok = runLocal(stmt);
            } else {
                translator.begin(ResultTranslator.Exec.simple(stmt.tag(), () -> resolveColumns(stmt)));
                runner.run(stmt.text());
                ok = !translator.finish().failed();
            }
            if (!ok) {
                break;
            }
        }
        readyForQuery();
    }

    private List<PgColumn> resolveColumns(PgStatement stmt) {
        return resolveText(stmt.text());
    }

    /** The analyzed column types of a statement, or null when it cannot be described. */
    private List<PgColumn> resolveText(String text) {
        try {
            return describer.describe(text, new int[0], session).columns();
        } catch (Exception e) {
            return null;
        }
    }

    /** Runs a LOCAL statement and writes its reply. Returns false when it failed. */
    private boolean runLocal(PgStatement stmt) throws Exception {
        return runLocal(stmt, false);
    }

    private boolean runLocal(PgStatement stmt, boolean extended) throws Exception {
        if (CursorStatements.handles(stmt.text())) {
            return cursors.run(stmt.text(), extended);
        }
        Map<String, String> before = settings.reportable(session);
        LocalStatements.Result r;
        try {
            r = local.run(stmt.text());
        } catch (PgSqlException e) {
            PgError.of(e).writeTo(out, 'E');
            return false;
        }
        if (r.notice) {
            new PgError("NOTICE", "00000", LocalStatements.TX_NOTICE, 0).writeTo(out, 'N');
            String t = r.tag;
            if (t.equals("BEGIN") || t.equals("START TRANSACTION")) {
                inTxBlock = true;
            } else if (t.equals("COMMIT") || t.equals("ROLLBACK")) {
                List<String> words = PgSqlScanner.leadingWords(stmt.text(), 2);
                boolean toSavepoint = words.size() > 1 && words.get(0).equals("ROLLBACK") && words.get(1).equals("TO");
                if (!toSavepoint) {
                    inTxBlock = false;
                    session.closeTransactionCursors();
                }
            }
        }
        // ParameterStatus goes out when the setting changes, so before the command completes
        sendChangedParameters(before);
        if (r.rows != null) {
            LocalStatements.writeRows(out, r);
            out.begin('C').cstring(r.tag).end();
        } else {
            out.begin('C').cstring(r.tag).end();
        }
        return true;
    }

    private void sendChangedParameters(Map<String, String> before) {
        Map<String, String> after = settings.reportable(session);
        for (Map.Entry<String, String> e : after.entrySet()) {
            if (!e.getValue().equals(before.get(e.getKey()))) {
                writeParameterStatus(e.getKey(), e.getValue());
            }
        }
    }

    /** ParameterStatus, used at startup and after SET. */
    public void writeParameterStatus(String name, String value) {
        out.begin('S').cstring(name).cstring(value).end();
    }

    // ---- extended protocol ---------------------------------------------------------------------------------

    private void failExtended(PgError error) {
        error.writeTo(out, 'E');
        ignoreTillSync = true;
    }

    private void parse(PgInput in) throws IOException {
        String name = in.cstring();
        String query = in.cstring();
        int n = in.uint2();
        int[] declared = new int[n];
        for (int i = 0; i < n; i++) {
            declared[i] = in.int4();
        }
        if (!name.isEmpty() && session.prepared().containsKey(name)) {
            failExtended(PgError.error("42P05", "prepared statement \"" + name + "\" already exists"));
            return;
        }
        List<PgStatement> statements;
        try {
            statements = splitter.split(query, session);
        } catch (PgSqlException e) {
            failExtended(PgError.of(e));
            return;
        }
        if (statements.size() > 1) {
            failExtended(PgError.error("42601", "cannot insert multiple commands into a prepared statement"));
            return;
        }
        PgStatement stmt = statements.isEmpty() ? null : statements.get(0);
        int params = Math.max(stmt == null ? 0 : stmt.paramCount(), n);
        if (params > 65535) {
            failExtended(PgError.error("54000", "too many parameters"));
            return;
        }
        int[] types = Arrays.copyOf(declared, params);
        session.prepared().put(name, new PgSessionImpl.Prepared(name, query, stmt, types, params));
        out.begin('1').end();
    }

    private PgDescription descriptionOf(PgSessionImpl.Prepared p) throws PgSqlException {
        if (p.description == null) {
            PgDescription d;
            if (p.statement == null) {
                d = new PgDescription(unknownParams(p), null);
            } else if (p.statement.kind() == Kind.LOCAL) {
                List<String> cols = local.resultColumns(p.statement.text());
                List<PgColumn> pc = null;
                if (cols != null) {
                    pc = new ArrayList<>();
                    for (String c : cols) {
                        pc.add(PgColumn.of(c, PgTypes.TEXT));
                    }
                }
                d = new PgDescription(unknownParams(p), pc);
            } else {
                d = describer.describe(p.statement.text(), p.declaredTypes, session);
            }
            List<PgType> pt = new ArrayList<>(d.parameterTypes());
            while (pt.size() < p.paramCount) {
                pt.add(PgTypes.UNKNOWN);
            }
            p.description = new PgDescription(pt, d.columns());
        }
        return p.description;
    }

    private List<PgType> unknownParams(PgSessionImpl.Prepared p) {
        List<PgType> t = new ArrayList<>();
        for (int i = 0; i < p.paramCount; i++) {
            PgType declared = p.declaredTypes[i] == 0 ? null : PgTypes.byOid(p.declaredTypes[i]);
            t.add(declared == null ? PgTypes.UNKNOWN : declared);
        }
        return t;
    }

    private void bind(PgInput in) throws IOException {
        String portalName = in.cstring();
        String stmtName = in.cstring();
        int nFormats = in.uint2();
        short[] paramFormats = new short[nFormats];
        for (int i = 0; i < nFormats; i++) {
            paramFormats[i] = in.sint2();
        }
        int nParams = in.uint2();
        byte[][] values = new byte[nParams][];
        for (int i = 0; i < nParams; i++) {
            int len = in.int4();
            values[i] = len < 0 ? null : in.bytes(len);
        }
        int nResult = in.uint2();
        short[] resultFormats = new short[nResult];
        for (int i = 0; i < nResult; i++) {
            resultFormats[i] = in.sint2();
        }
        PgSessionImpl.Prepared p = session.prepared().get(stmtName);
        if (p == null) {
            failExtended(PgError.error("26000", "prepared statement \"" + stmtName + "\" does not exist"));
            return;
        }
        if (nFormats != 0 && nFormats != 1 && nFormats != nParams) {
            failExtended(PgError.error("08P01", "bind message has " + nFormats + " parameter formats but "
                    + nParams + " parameters"));
            return;
        }
        if (nParams != p.paramCount) {
            failExtended(PgError.error("08P01", "bind message supplies " + nParams + " parameters, but prepared "
                    + "statement \"" + stmtName + "\" requires " + p.paramCount));
            return;
        }
        for (short f : paramFormats) {
            if (f != 0 && f != 1) {
                failExtended(PgError.error("08P01", "unsupported format code: " + f));
                return;
            }
        }
        for (short f : resultFormats) {
            if (f != 0 && f != 1) {
                failExtended(PgError.error("08P01", "unsupported format code: " + f));
                return;
            }
        }
        List<String> literals = new ArrayList<>(nParams);
        try {
            PgDescription desc = null;
            for (int i = 0; i < nParams; i++) {
                boolean binary = (nFormats == 0 ? 0 : nFormats == 1 ? paramFormats[0] : paramFormats[i]) == 1;
                int oid = p.declaredTypes[i];
                if (oid == 0 && binary && values[i] != null) {
                    if (desc == null) {
                        desc = descriptionOf(p);
                    }
                    oid = desc.parameterTypes().get(i).oid();
                    if (oid == PgTypes.UNKNOWN.oid()) {
                        throw new PgSqlException("0A000", "cannot decode binary parameter $" + (i + 1)
                                + " of unknown type");
                    }
                }
                if (values[i] == null) {
                    literals.add(PgLiteralFormatter.nullLiteral(oid, style));
                } else {
                    literals.add(PgLiteralFormatter.literal(oid, PgValues.decodeParam(oid, binary, values[i]), style));
                }
            }
            checkBinaryResults(p, resultFormats);
        } catch (PgSqlException e) {
            failExtended(PgError.of(e));
            return;
        }
        if (!portalName.isEmpty() && session.portals().containsKey(portalName)) {
            failExtended(PgError.error("42P03", "cursor \"" + portalName + "\" already exists"));
            return;
        }
        session.portals().put(portalName, new PgSessionImpl.Portal(portalName, p, literals, resultFormats));
        out.begin('2').end();
    }

    /** Refuses binary result columns of a type fe-pg cannot encode, when the columns are already known. */
    private void checkBinaryResults(PgSessionImpl.Prepared p, short[] formats) throws PgSqlException {
        boolean anyBinary = false;
        for (short f : formats) {
            anyBinary |= f == 1;
        }
        if (!anyBinary || p.description == null || p.description.columns() == null) {
            return;
        }
        List<PgColumn> cols = p.description.columns();
        for (int i = 0; i < cols.size(); i++) {
            int f = formats.length == 1 ? formats[0] : i < formats.length ? formats[i] : 0;
            if (f == 1 && !PgValues.supportsBinaryResult(cols.get(i).type().oid())) {
                throw new PgSqlException("0A000", "binary format is not supported for the type "
                        + cols.get(i).type().name() + " of column \"" + cols.get(i).name() + "\"");
            }
        }
    }

    private void describe(PgInput in) throws IOException {
        int kind = in.int1();
        String name = in.cstring();
        try {
            if (kind == 'S') {
                PgSessionImpl.Prepared p = session.prepared().get(name);
                if (p == null) {
                    failExtended(PgError.error("26000", "prepared statement \"" + name + "\" does not exist"));
                    return;
                }
                byte[] header = fetchHeader(p);
                if (header != null) {
                    out.begin('t').int2(0).end();
                    out.bytes(header);
                    return;
                }
                PgDescription d = descriptionOf(p);
                out.begin('t').int2(d.parameterTypes().size());
                for (PgType t : d.parameterTypes()) {
                    out.int4(t.oid());
                }
                out.end();
                writeRowDescription(d.columns(), new short[0]);
            } else if (kind == 'P') {
                PgSessionImpl.Portal portal = session.portals().get(name);
                if (portal == null && cursors.exists(name)) {
                    // a cursor made by SQL DECLARE is a portal: Describe returns its RowDescription
                    byte[] cursorHeader = cursors.headerOfCursor(name);
                    if (cursorHeader != null) {
                        out.bytes(cursorHeader);
                    } else {
                        out.begin('n').end();
                    }
                    return;
                }
                if (portal == null) {
                    failExtended(PgError.error("34000", "portal \"" + name + "\" does not exist"));
                    return;
                }
                byte[] header = fetchHeader(portal.prepared);
                if (header != null) {
                    out.bytes(header);
                    return;
                }
                PgDescription d = descriptionOf(portal.prepared);
                checkBinaryResults(portal.prepared, portal.resultFormats);
                writeRowDescription(d.columns(), portal.resultFormats);
            } else {
                throw new PgInput.ProtocolViolation("invalid DESCRIBE message subtype " + kind);
            }
        } catch (PgSqlException e) {
            failExtended(PgError.of(e));
        }
    }

    /** For a FETCH statement: the RowDescription of its cursor, else null. */
    private byte[] fetchHeader(PgSessionImpl.Prepared p) {
        if (p.statement == null || p.statement.kind() != Kind.LOCAL || !CursorStatements.isFetch(p.statement.text())) {
            return null;
        }
        return cursors.headerOf(p.statement.text());
    }

    private void writeRowDescription(List<PgColumn> columns, short[] formats) {
        if (columns == null) {
            out.begin('n').end();
            return;
        }
        out.begin('T').int2(columns.size());
        for (int i = 0; i < columns.size(); i++) {
            PgColumn c = columns.get(i);
            int f = formats.length == 0 ? 0 : formats.length == 1 ? formats[0] : i < formats.length ? formats[i] : 0;
            out.cstring(c.name()).int4(c.tableOid()).int2(c.attnum()).int4(c.type().oid()).int2(c.type().len())
                    .int4(c.typmod()).int2(f);
        }
        out.end();
    }

    private void execute(PgInput in) throws Exception {
        String name = in.cstring();
        int maxRows = in.int4();
        PgSessionImpl.Portal portal = session.portals().get(name);
        if (portal == null) {
            failExtended(PgError.error("34000", "portal \"" + name + "\" does not exist"));
            return;
        }
        PgStatement stmt = portal.prepared.statement;
        if (stmt == null) {
            out.begin('I').end();
            return;
        }
        if (stmt.kind() == Kind.LOCAL) {
            if (!runLocal(stmt, true)) {
                ignoreTillSync = true;
            }
            return;
        }
        if (portal.buffer != null) {
            serveChunk(portal, maxRows);
            return;
        }
        if (portal.done) {
            out.begin('C').cstring(stmt.tag().render(0)).end();
            return;
        }
        String sql;
        try {
            sql = PgLiteralFormatter.render(stmt.text(), portal.literals);
        } catch (PgSqlException e) {
            failExtended(PgError.of(e));
            return;
        }
        List<PgColumn> described = portal.prepared.description == null ? null : portal.prepared.description.columns();
        if (maxRows > 0) {
            portal.buffer = new ResultTranslator.PortalBuffer(config.getLong(PgConfig.PG_PORTAL_BUFFER_BYTES));
        }
        translator.begin(new ResultTranslator.Exec(stmt.tag(), portal.resultFormats, described, false, portal.buffer));
        runner.run(sql);
        ResultTranslator.Outcome o = translator.finish();
        if (o.failed()) {
            portal.buffer = null;
            ignoreTillSync = true;
            return;
        }
        if (portal.buffer != null) {
            serveChunk(portal, maxRows);
        } else {
            portal.done = true;
        }
    }

    /** Sends up to {@code maxRows} buffered rows, then PortalSuspended or CommandComplete. */
    private void serveChunk(PgSessionImpl.Portal portal, int maxRows) throws IOException {
        ResultTranslator.PortalBuffer buf = portal.buffer;
        int limit = maxRows > 0 ? maxRows : Integer.MAX_VALUE;
        int sent = 0;
        byte[] row;
        while (sent < limit && (row = buf.poll()) != null) {
            out.bytes(row);
            sent++;
            out.flushIfLarge();
        }
        if (buf.size() > 0) {
            out.begin('s').end();
        } else {
            long count = buf.hadResultSet() ? sent : buf.count();
            out.begin('C').cstring(portal.prepared.statement.tag().render(count)).end();
            portal.buffer = null;
            portal.done = true;
        }
    }

    private void close(PgInput in) throws IOException {
        int kind = in.int1();
        String name = in.cstring();
        if (kind == 'S') {
            session.prepared().remove(name);
        } else if (kind == 'P') {
            if (session.portals().remove(name) == null) {
                cursors.drop(name);
            }
        } else {
            throw new PgInput.ProtocolViolation("invalid CLOSE message subtype " + kind);
        }
        out.begin('3').end();
    }

    private void sync() throws IOException {
        ignoreTillSync = false;
        if (!inTxBlock) {
            session.portals().clear();
        }
        readyForQuery();
    }
}
