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

import com.starrocks.pg.api.PgCommandTag;
import com.starrocks.pg.api.PgConfig;
import com.starrocks.pg.api.PgSqlException;

import java.io.IOException;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SQL-level cursors: {@code DECLARE}, {@code FETCH}, {@code MOVE} and {@code CLOSE}. A cursor is a named, buffered
 * result: DECLARE runs the query once through the statement runner, with the same buffering and
 * {@code pg_portal_buffer_bytes} limit as a portal that is read in chunks. Only forward movement is supported.
 */
final class CursorStatements {
    private static final Pattern DECLARE = Pattern.compile(
            "^\\s*declare\\s+(\"[^\"]+\"|[A-Za-z_][\\w$]*)\\s+(.*?)\\bcursor\\b\\s*((?:with|without)\\s+hold)?\\s*for\\s+(.*)$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern FETCH = Pattern.compile(
            "^\\s*(fetch|move)\\s+(?:(next|forward\\s+all|forward\\s+\\d+|forward|all|\\d+)\\s+)?"
                    + "(?:(?:from|in)\\s+)?(\"[^\"]+\"|[A-Za-z_][\\w$]*)\\s*;?\\s*$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern BACKWARD = Pattern.compile(
            "^\\s*(fetch|move)\\s+(prior|first|last|absolute|relative|backward|-\\d+)\\b.*$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern CLOSE = Pattern.compile(
            "^\\s*close\\s+(all|\"[^\"]+\"|[A-Za-z_][\\w$]*)\\s*;?\\s*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern OPTIONS = Pattern.compile(
            "^(?:\\s*(?:insensitive|asensitive|(?:no\\s+)?scroll))*\\s*$", Pattern.CASE_INSENSITIVE);

    private final PgSessionImpl session;
    private final PgOutput out;
    private final ResultTranslator translator;
    private final PgProtocolHandler.StatementRunner runner;
    private final PgConfig config;
    private final java.util.function.Function<String, java.util.List<com.starrocks.pg.api.PgColumn>> resolver;

    CursorStatements(PgSessionImpl session, PgOutput out, ResultTranslator translator,
                     PgProtocolHandler.StatementRunner runner, PgConfig config,
                     java.util.function.Function<String, java.util.List<com.starrocks.pg.api.PgColumn>> resolver) {
        this.resolver = resolver;
        this.session = session;
        this.out = out;
        this.translator = translator;
        this.runner = runner;
        this.config = config;
    }

    /** Whether the statement is one of the cursor statements. */
    static boolean handles(String text) {
        String w = PgSqlScanner.leadingWords(text, 1).stream().findFirst().orElse("");
        return w.equals("DECLARE") || w.equals("FETCH") || w.equals("MOVE") || w.equals("CLOSE");
    }

    /** Whether this is {@code FETCH} (which returns rows). */
    static boolean isFetch(String text) {
        return PgSqlScanner.leadingWords(text, 1).stream().findFirst().orElse("").equals("FETCH");
    }

    private static String name(String raw) {
        // a quoted identifier keeps its case, an unquoted one is folded to lower case
        return raw.startsWith("\"") ? raw.substring(1, raw.length() - 1) : raw.toLowerCase(Locale.ROOT);
    }

    /**
     * The RowDescription of the cursor a FETCH names, for Describe; null when the cursor is unknown.
     */
    byte[] headerOf(String text) {
        Matcher m = FETCH.matcher(PgSqlScanner.stripComments(text));
        if (!m.matches()) {
            return null;
        }
        PgSessionImpl.Cursor c = session.cursors().get(name(m.group(3)));
        return c == null ? null : c.buffer.header();
    }

    /** The RowDescription of the cursor with this exact name, or null when there is none. */
    byte[] headerOfCursor(String name) {
        PgSessionImpl.Cursor c = session.cursors().get(name);
        return c == null ? null : c.buffer.header();
    }

    boolean exists(String name) {
        return session.cursors().containsKey(name);
    }

    boolean drop(String name) {
        return session.cursors().remove(name) != null;
    }

    /**
     * Runs the statement. {@code extended} suppresses the RowDescription of FETCH (Describe sends it).
     * Returns false when an error was written.
     */
    boolean run(String text, boolean extended) throws Exception {
        String body = PgSqlScanner.stripComments(text).trim();
        try {
            switch (PgSqlScanner.leadingWords(body, 1).get(0)) {
                case "DECLARE":
                    return declare(body);
                case "CLOSE":
                    close(body);
                    return true;
                default:
                    fetch(body, extended);
                    return true;
            }
        } catch (PgSqlException e) {
            PgError.of(e).writeTo(out, 'E');
            return false;
        }
    }

    private boolean declare(String body) throws Exception {
        Matcher m = DECLARE.matcher(body);
        if (!m.matches()) {
            throw new PgSqlException("42601", "syntax error in DECLARE CURSOR");
        }
        String name = name(m.group(1));
        String options = m.group(2);
        if (options.toLowerCase(Locale.ROOT).contains("binary")) {
            throw new PgSqlException("0A000", "binary cursors are not supported");
        }
        if (!OPTIONS.matcher(options.replaceAll("(?i)\\bbinary\\b", "")).matches()) {
            throw new PgSqlException("42601", "syntax error at or near \"" + options.trim() + "\"");
        }
        boolean hold = m.group(3) != null && m.group(3).toLowerCase(Locale.ROOT).startsWith("with");
        String query = m.group(4).trim().replaceAll(";\\s*$", "");
        if (query.isEmpty()) {
            throw new PgSqlException("42601", "syntax error at end of input");
        }
        if (session.cursors().containsKey(name)) {
            throw new PgSqlException("42P03", "cursor \"" + name + "\" already exists");
        }
        ResultTranslator.PortalBuffer buffer = new ResultTranslator.PortalBuffer(
                config.getLong(PgConfig.PG_PORTAL_BUFFER_BYTES));
        translator.begin(ResultTranslator.Exec.simpleCursor(PgCommandTag.SELECT, buffer, () -> resolver.apply(query)));
        runner.run(query);
        if (translator.finish().failed()) {
            return false;
        }
        if (!buffer.hadResultSet()) {
            throw new PgSqlException("42601", "the DECLARE CURSOR query must return rows");
        }
        session.cursors().put(name, new PgSessionImpl.Cursor(name, hold, buffer));
        out.begin('C').cstring("DECLARE CURSOR").end();
        return true;
    }

    private void fetch(String body, boolean extended) throws IOException, PgSqlException {
        if (BACKWARD.matcher(body).matches()) {
            throw new PgSqlException("0A000", "only forward cursor movement is supported");
        }
        Matcher m = FETCH.matcher(body);
        if (!m.matches()) {
            throw new PgSqlException("42601", "syntax error in " + body.split("\\s+")[0].toUpperCase(Locale.ROOT));
        }
        boolean move = m.group(1).equalsIgnoreCase("move");
        String dir = m.group(2) == null ? "next" : m.group(2).toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        long limit;
        if (dir.equals("next") || dir.equals("forward")) {
            limit = 1;
        } else if (dir.equals("all") || dir.equals("forward all")) {
            limit = Long.MAX_VALUE;
        } else {
            limit = Long.parseLong(dir.startsWith("forward ") ? dir.substring(8) : dir);
        }
        PgSessionImpl.Cursor c = session.cursors().get(name(m.group(3)));
        if (c == null) {
            throw new PgSqlException("34000", "cursor \"" + name(m.group(3)) + "\" does not exist");
        }
        if (!move && !extended && c.buffer.header() != null) {
            out.bytes(c.buffer.header());
        }
        long n = 0;
        byte[] row;
        while (n < limit && (row = c.buffer.poll()) != null) {
            if (!move) {
                out.bytes(row);
                out.flushIfLarge();
            }
            n++;
        }
        out.begin('C').cstring((move ? "MOVE " : "FETCH ") + n).end();
    }

    private void close(String body) throws PgSqlException {
        Matcher m = CLOSE.matcher(body);
        if (!m.matches()) {
            throw new PgSqlException("42601", "syntax error in CLOSE");
        }
        if (m.group(1).equalsIgnoreCase("all")) {
            session.cursors().clear();
            out.begin('C').cstring("CLOSE CURSOR ALL").end();
            return;
        }
        String name = name(m.group(1));
        if (session.cursors().remove(name) == null) {
            throw new PgSqlException("34000", "cursor \"" + name + "\" does not exist");
        }
        out.begin('C').cstring("CLOSE CURSOR").end();
    }
}
