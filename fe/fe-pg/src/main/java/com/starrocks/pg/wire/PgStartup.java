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

import com.starrocks.common.DdlException;
import com.starrocks.pg.api.PgConfig;
import com.starrocks.pg.api.PgServices;
import com.starrocks.pg.api.PgSettingsRegistry;
import com.starrocks.pg.api.PgSqlException;
import com.starrocks.pg.api.PgStatementDescriber;
import com.starrocks.pg.api.PgStatementSplitter;
import com.starrocks.pg.compat.CompatMetadata;
import com.starrocks.pg.compat.CompatSessions;
import com.starrocks.pg.compat.CompatWireStartup;
import com.starrocks.pg.wire.adapter.PgChannel;
import com.starrocks.pg.wire.adapter.PgConnectContext;
import com.starrocks.pg.wire.adapter.PgReadListener;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.xnio.StreamConnection;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import javax.net.ssl.SSLEngine;

/**
 * The connection lifecycle up to the query loop: SSLRequest and TLS, the startup packet, cleartext authentication,
 * registration, session setup and the {@code AuthenticationOk ... ReadyForQuery} reply. Runs on an XNIO worker
 * thread with blocking reads, as {@code AcceptListener} does for MySQL.
 */
public final class PgStartup {
    private static final Logger LOG = LogManager.getLogger(PgStartup.class);

    static final int PROTOCOL_3_0 = 196608;
    static final int SSL_REQUEST = 80877103;
    static final int GSSENC_REQUEST = 80877104;
    static final int CANCEL_REQUEST = 80877102;
    static final int MAX_STARTUP_BYTES = 10000;
    static final int MAX_PASSWORD_BYTES = 1 << 20;

    private final PgConfig config;
    private final PgTls tls;
    private final PgMetrics metrics = PgMetrics.get();

    public PgStartup(PgConfig config, PgTls tls) {
        this.config = config;
        this.tls = tls;
    }

    /** Serves a freshly accepted connection until the read listener takes over. */
    public void serve(StreamConnection connection) {
        PgConnectContext ctx = new PgConnectContext(connection);
        boolean ready = false;
        try {
            CompatWireStartup.bindGlobalState(ctx);
            ctx.setConnectionId(CompatSessions.nextConnectionId());
            ctx.resetConnectionStartTime();
            ctx.setThreadLocalInfo();
            ready = startup(connection, ctx);
        } catch (Throwable t) {
            metrics.startupFailed();
            LOG.warn("PG connection from {} failed during startup", ctx.pgChannel().remoteAddress(), t);
        } finally {
            if (!ready) {
                ctx.cleanup();
            }
        }
    }

    private boolean startup(StreamConnection connection, PgConnectContext ctx) throws Exception {
        PgChannel channel = ctx.pgChannel();
        PgOutput out = channel.output();
        boolean tlsActive = false;
        byte[] packet;
        while (true) {
            packet = readStartupPacket(channel);
            if (packet == null) {
                metrics.startupFailed();
                return false;
            }
            PgInput in = new PgInput(packet);
            int code = in.int4();
            if (code == SSL_REQUEST) {
                if (tlsActive) {
                    return fatal(channel, out, "08P01", "TLS is already active");
                }
                SSLEngine engine = tls != null ? tls.newEngine() : PgChannel.feKeystoreEngine();
                if (engine == null) {
                    channel.writeNow(new byte[] {'N'});
                    continue;
                }
                channel.writeNow(new byte[] {'S'});
                if (!channel.enableTls(engine)) {
                    metrics.startupFailed();
                    return false;
                }
                tlsActive = true;
                continue;
            }
            if (code == GSSENC_REQUEST) {
                channel.writeNow(new byte[] {'N'});
                continue;
            }
            if (code == CANCEL_REQUEST) {
                cancel(in);
                return false;
            }
            return startPacket(connection, ctx, channel, out, code, in, tlsActive);
        }
    }

    /** Reads one startup-phase packet (int32 length, then the rest), or null when the client left. */
    static byte[] readStartupPacket(PgChannel channel) throws IOException {
        byte[] lenBytes = channel.readFully(4);
        if (lenBytes == null) {
            return null;
        }
        int len = ((lenBytes[0] & 0xFF) << 24) | ((lenBytes[1] & 0xFF) << 16) | ((lenBytes[2] & 0xFF) << 8)
                | (lenBytes[3] & 0xFF);
        if (len < 8 || len > MAX_STARTUP_BYTES) {
            throw new IOException("invalid length of startup packet: " + len);
        }
        return channel.readFully(len - 4);
    }

    private void cancel(PgInput in) {
        int pid = in.int4();
        int key = in.int4();
        metrics.cancelRequested();
        Optional<com.starrocks.qe.ConnectContext> target = CompatSessions.getContext(pid);
        if (target.isPresent() && target.get() instanceof PgConnectContext pg && pg.secretMatches(key)) {
            pg.kill(false, "canceling statement due to user request");
        } else {
            LOG.info("Ignored a PG cancel request for process {}: no such connection or wrong key", pid);
        }
    }

    private boolean startPacket(StreamConnection connection, PgConnectContext ctx, PgChannel channel, PgOutput out,
                                int code, PgInput in, boolean tlsActive) throws Exception {
        int major = code >>> 16;
        int minor = code & 0xFFFF;
        if (major != 3) {
            return fatal(channel, out, "0A000", "unsupported frontend protocol " + major + "." + minor
                    + ": server supports 3.0");
        }
        Map<String, String> params = new LinkedHashMap<>();
        List<String> unrecognized = new java.util.ArrayList<>();
        while (in.remaining() > 1) {
            String name = in.cstring();
            if (name.isEmpty()) {
                break;
            }
            String value = in.cstring();
            if (name.startsWith("_pq_.")) {
                unrecognized.add(name);
            } else {
                params.put(name, value);
            }
        }
        if (minor != 0 || !unrecognized.isEmpty()) {
            out.begin('v').int4(0).int4(unrecognized.size());
            for (String n : unrecognized) {
                out.cstring(n);
            }
            out.end();
        }
        String user = params.get("user");
        if (user == null || user.isEmpty()) {
            return fatal(channel, out, "28000", "no PostgreSQL user name specified in startup packet");
        }
        String encoding = params.get("client_encoding");
        if (encoding != null && !isUtf8(encoding)) {
            return fatal(channel, out, "22023", "invalid value for parameter \"client_encoding\": \"" + encoding
                    + "\"; only UTF8 is supported");
        }
        Optional<PgError> refusal = tlsRefusal(config, tlsActive);
        if (refusal.isPresent()) {
            metrics.authFailed();
            return fatal(channel, out, refusal.get().sqlState(), refusal.get().message());
        }
        // libpq never sends an empty password, so an account without a password is let in without the prompt,
        // exactly as the MySQL port does. Any other account is asked for a cleartext password.
        Optional<String> authFailure = CompatWireStartup.authenticatePassword(ctx, user, "", channel.getRemoteIp());
        if (authFailure.isPresent()) {
            out.begin('R').int4(3).end();
            out.flush();
            String password = readPassword(channel);
            if (password == null) {
                metrics.startupFailed();
                return false;
            }
            authFailure = CompatWireStartup.authenticatePassword(ctx, user, password, channel.getRemoteIp());
        }
        if (authFailure.isPresent()) {
            metrics.authFailed();
            LOG.info("PG login failed for user {} from {}: {}", user, channel.remoteAddress(),
                    authFailure.get());
            return fatal(channel, out, "28P01", "password authentication failed for user \"" + user + "\"");
        }
        ctx.pinCapabilities();
        Optional<String> refused = CompatSessions.register(ctx);
        if (refused.isPresent()) {
            return fatal(channel, out, "53300", refused.get());
        }
        connection.setCloseListener(c -> {
            CompatSessions.unregister(ctx);
            metrics.connectionClosed();
        });
        metrics.connectionOpened();

        PgSessionImpl session = ctx.session();
        session.setUser(user);
        PgSettingsRegistry settings = PgServices.settings().orElseGet(() -> new FallbackSettings(config));
        PgStatementSplitter splitter = PgServices.splitter().orElseGet(
                () -> new FallbackSplitter(name -> settings.get(session, name).isPresent()));
        PgLiteralFormatter.Style style = PgServices.splitter().isPresent()
                ? PgLiteralFormatter.Style.PG : PgLiteralFormatter.Style.STARROCKS;
        PgStatementDescriber describer = PgServices.describer().orElseGet(() -> new FallbackDescriber(style));

        try {
            CompatSessions.modifySystemVariable(ctx, "sql_dialect", "postgres");
            selectDatabase(ctx, params, session);
        } catch (PgSqlException | DdlException e) {
            metrics.startupFailed();
            return fatal(channel, out, e instanceof PgSqlException p ? p.sqlState() : "3D000", e.getMessage());
        }

        PgReadListener listener = PgReadListener.create(ctx, config);
        channel.translator().setRowCounter(metrics::adapterRows);
        PgProtocolHandler handler = new PgProtocolHandler(session, out, channel.translator(), listener, config,
                splitter, settings, describer, style, metrics);
        listener.setHandler(handler);

        if (startupSearchPath(params) == null) {
            // the default search path ("$user", public) picks the first existing schema as the current database;
            // an explicit search_path in the startup packet is applied afterwards and wins
            try {
                settings.reset(session, "search_path");
            } catch (PgSqlException e) {
                LOG.info("PG default search_path was not applied for user {}: {}", user, e.getMessage());
            }
        }
        try {
            applyStartupSettings(settings, session, params);
        } catch (PgSqlException e) {
            return fatal(channel, out, e.sqlState(), e.getMessage());
        }

        out.begin('R').int4(0).end();
        for (Map.Entry<String, String> e : handler.reportableSettings().entrySet()) {
            handler.writeParameterStatus(e.getKey(), e.getValue());
        }
        out.begin('K').int4(ctx.getConnectionId()).int4(ctx.secret()).end();
        out.begin('Z').int1('I').end();
        out.flush();

        ctx.setStartTime();
        channel.startReading(listener);
        return true;
    }

    /** Cleartext password authentication is refused on a plain connection while {@code pg_require_tls} is true. */
    static Optional<PgError> tlsRefusal(PgConfig config, boolean tlsActive) {
        if (config.requireTls() && !tlsActive) {
            return Optional.of(PgError.fatal("28000", "connection requires TLS: password authentication is refused "
                    + "on a plain connection (pg_require_tls=true); connect with sslmode=require"));
        }
        return Optional.empty();
    }

    private static boolean isUtf8(String enc) {
        String e = enc.toLowerCase(Locale.ROOT).replace("-", "").replace("_", "");
        return e.equals("utf8") || e.equals("unicode");
    }

    private static String readPassword(PgChannel channel) throws IOException {
        byte[] header = channel.readFully(5);
        if (header == null) {
            return null;
        }
        if (header[0] != 'p') {
            throw new IOException("expected password message, got type " + (header[0] & 0xFF));
        }
        int len = ((header[1] & 0xFF) << 24) | ((header[2] & 0xFF) << 16) | ((header[3] & 0xFF) << 8)
                | (header[4] & 0xFF);
        if (len < 5 || len > MAX_PASSWORD_BYTES) {
            throw new IOException("invalid password message length " + len);
        }
        byte[] body = channel.readFully(len - 4);
        if (body == null) {
            return null;
        }
        int end = body.length;
        if (end > 0 && body[end - 1] == 0) {
            end--;
        }
        return new String(body, 0, end, StandardCharsets.UTF_8);
    }

    /** The PG database is the StarRocks catalog (D6); {@code search_path} in {@code options} names the schema. */
    private void selectDatabase(PgConnectContext ctx, Map<String, String> params, PgSessionImpl session)
            throws DdlException {
        String database = params.get("database");
        String user = params.get("user");
        List<String> catalogs = new java.util.ArrayList<>(CompatMetadata.listCatalogs());
        if (catalogs.stream().noneMatch("default_catalog"::equalsIgnoreCase)) {
            catalogs.add("default_catalog");   // the internal catalog is not in CatalogMgr.getCatalogs()
        }
        String catalog = null;
        if (database != null && !database.isEmpty()) {
            for (String c : catalogs) {
                if (c.equalsIgnoreCase(database)) {
                    catalog = c;
                }
            }
            if (catalog == null && !database.equalsIgnoreCase("postgres") && !database.equals(user)) {
                throw new DdlException("database \"" + database + "\" does not exist");
            }
        }
        if (catalog != null) {
            ctx.changeCatalog(catalog);
        }
        session.setDatabase(ctx.getCurrentCatalog());
        String schema = startupSearchPath(params);
        if (schema != null) {
            ctx.changeCatalogDb(schema);
        }
    }

    static String startupSearchPath(Map<String, String> params) {
        String sp = params.get("search_path");
        String options = params.get("options");
        if (sp == null && options != null) {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("(?:-c\\s*|--)search_path=([^\\s]+)").matcher(options);
            if (m.find()) {
                sp = m.group(1);
            }
        }
        if (sp == null) {
            return null;
        }
        String first = sp.split(",")[0].trim().replace("\"", "");
        return first.isEmpty() || first.equalsIgnoreCase("public") || first.startsWith("$") ? null : first;
    }

    private void applyStartupSettings(PgSettingsRegistry settings, PgSessionImpl session, Map<String, String> params)
            throws PgSqlException {
        for (Map.Entry<String, String> e : params.entrySet()) {
            String name = e.getKey();
            if (name.equals("user") || name.equals("database") || name.equals("options") || name.equals("replication")
                    || name.equals("client_encoding") || name.equals("search_path")) {
                continue;
            }
            try {
                settings.set(session, name, e.getValue());
            } catch (PgSqlException ex) {
                if (!ex.sqlState().equals("42704")) {
                    throw ex;
                }
                LOG.debug("Ignored unknown startup parameter {}", name);
            }
        }
    }

    private boolean fatal(PgChannel channel, PgOutput out, String sqlState, String message) throws IOException {
        out.discard();
        PgError.fatal(sqlState, message).writeTo(out, 'E');
        out.flush();
        return false;
    }
}
