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

import com.starrocks.pg.api.PgSetting;
import com.starrocks.pg.api.PgSettingsRegistry;
import com.starrocks.pg.api.PgSqlException;
import com.starrocks.pg.api.PgTypes;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Runs the statements the splitter marks {@link com.starrocks.pg.api.Kind#LOCAL}: they never reach
 * {@code ConnectProcessor}. {@code SET}, {@code RESET} and {@code SHOW} go to the settings registry; transaction
 * statements are accepted and ignored with a NOTICE (the connection always reports idle); {@code DISCARD} and
 * {@code DEALLOCATE} drop session state.
 */
final class LocalStatements {
    static final String TX_NOTICE = "fe-pg does not support transactions: the statement is accepted and has no effect";

    private final PgSettingsRegistry settings;
    private final PgSessionImpl session;

    LocalStatements(PgSettingsRegistry settings, PgSessionImpl session) {
        this.settings = settings;
        this.session = session;
    }

    /** What running a local statement produced. */
    static final class Result {
        final String tag;
        final List<String> columns;
        final List<List<String>> rows;
        final boolean notice;

        Result(String tag, List<String> columns, List<List<String>> rows, boolean notice) {
            this.tag = tag;
            this.columns = columns;
            this.rows = rows;
            this.notice = notice;
        }
    }

    private static Result tag(String tag) {
        return new Result(tag, null, null, false);
    }

    /** The result columns a statement would return, for Describe; null when it returns none. */
    List<String> resultColumns(String text) {
        List<String> w = PgSqlScanner.leadingWords(text, 3);
        if (!w.isEmpty() && w.get(0).equals("SHOW")) {
            String arg = showArgument(text);
            if (arg.equalsIgnoreCase("all")) {
                return List.of("name", "setting", "description");
            }
            return List.of(canonicalName(arg));
        }
        return null;
    }

    Result run(String text) throws PgSqlException {
        List<String> w = PgSqlScanner.leadingWords(text, 4);
        if (w.isEmpty()) {
            throw new PgSqlException("42601", "empty statement");
        }
        switch (w.get(0)) {
            case "SET":
                return set(text, w);
            case "RESET":
                return reset(text);
            case "SHOW":
                return show(text);
            case "BEGIN":
                return new Result("BEGIN", null, null, true);
            case "START":
                return new Result("START TRANSACTION", null, null, true);
            case "COMMIT":
            case "END":
                return new Result("COMMIT", null, null, true);
            case "ROLLBACK":
            case "ABORT":
                return new Result("ROLLBACK", null, null, true);
            case "SAVEPOINT":
                return new Result("SAVEPOINT", null, null, true);
            case "RELEASE":
                return new Result("RELEASE", null, null, true);
            case "DISCARD":
                return discard(w);
            case "DEALLOCATE":
                return deallocate(text);
            default:
                throw new PgSqlException("0A000", "unsupported session command: " + w.get(0));
        }
    }

    // ---- SET / RESET / SHOW ------------------------------------------------------------------------------

    private Result set(String text, List<String> w) throws PgSqlException {
        String body = body(text);
        // drop the SET keyword, then SESSION or LOCAL
        String rest = body.substring(3).trim();
        String upper = rest.toUpperCase(Locale.ROOT);
        if (upper.startsWith("SESSION ") || upper.equals("SESSION")) {
            String after = rest.substring(7).trim();
            String ua = after.toUpperCase(Locale.ROOT);
            if (ua.startsWith("CHARACTERISTICS")) {
                return tag("SET");
            }
            if (ua.startsWith("AUTHORIZATION")) {
                rest = "session_authorization TO " + after.substring("AUTHORIZATION".length()).trim();
            } else {
                rest = after;
            }
        } else if (upper.startsWith("LOCAL ")) {
            rest = rest.substring(5).trim();
        }
        upper = rest.toUpperCase(Locale.ROOT);
        if (upper.startsWith("TRANSACTION")) {
            return tag("SET");
        }
        if (upper.startsWith("TIME ZONE")) {
            rest = "TimeZone TO " + rest.substring("TIME ZONE".length()).trim();
        } else if (upper.startsWith("NAMES")) {
            rest = "client_encoding TO " + rest.substring("NAMES".length()).trim();
        }
        int i = 0;
        while (i < rest.length() && (Character.isLetterOrDigit(rest.charAt(i)) || rest.charAt(i) == '_'
                || rest.charAt(i) == '.')) {
            i++;
        }
        String name = rest.substring(0, i);
        String tail = rest.substring(i).trim();
        if (name.isEmpty() || tail.isEmpty()) {
            throw new PgSqlException("42601", "syntax error at or near \"" + (name.isEmpty() ? "SET" : name) + "\"");
        }
        if (tail.startsWith("=")) {
            tail = tail.substring(1).trim();
        } else if (tail.regionMatches(true, 0, "TO", 0, 2) && (tail.length() == 2 || Character.isWhitespace(tail.charAt(2))
                || tail.charAt(2) == '\'')) {
            tail = tail.substring(2).trim();
        } else {
            throw new PgSqlException("42601", "syntax error at or near \"" + tail.split("\\s+")[0] + "\"");
        }
        List<String> values = parseValues(tail);
        if (values.size() == 1 && values.get(0).equalsIgnoreCase("default") && !tail.startsWith("'")) {
            settings.reset(session, name);
        } else {
            settings.set(session, name, String.join(", ", values));
        }
        return tag("SET");
    }

    private Result reset(String text) throws PgSqlException {
        String arg = body(text).substring(5).trim();
        if (arg.isEmpty()) {
            throw new PgSqlException("42601", "syntax error at end of input");
        }
        if (arg.equalsIgnoreCase("time zone")) {
            arg = "TimeZone";
        }
        settings.reset(session, arg);
        return tag("RESET");
    }

    private Result show(String text) throws PgSqlException {
        String arg = showArgument(text);
        if (arg.equalsIgnoreCase("all")) {
            List<List<String>> rows = new ArrayList<>();
            for (PgSetting s : settings.all(session)) {
                rows.add(List.of(s.name(), s.value(), s.description()));
            }
            return new Result("SHOW", List.of("name", "setting", "description"), rows, false);
        }
        String value = settings.get(session, arg).orElseThrow(() ->
                new PgSqlException("42704", "unrecognized configuration parameter \"" + arg + "\""));
        List<List<String>> rows = new ArrayList<>();
        rows.add(List.of(value));
        return new Result("SHOW", List.of(canonicalName(arg)), rows, false);
    }

    private String showArgument(String text) {
        String arg = body(text).substring(4).trim().replaceAll("\\s+", " ");
        if (arg.equalsIgnoreCase("time zone")) {
            return "TimeZone";
        }
        if (arg.equalsIgnoreCase("transaction isolation level")) {
            return "transaction_isolation";
        }
        return arg;
    }

    private String canonicalName(String arg) {
        for (PgSetting s : settings.all(session)) {
            if (s.name().equalsIgnoreCase(arg)) {
                return s.name();
            }
        }
        return arg;
    }

    // ---- DISCARD / DEALLOCATE ----------------------------------------------------------------------------

    private Result discard(List<String> w) throws PgSqlException {
        String what = w.size() > 1 ? w.get(1) : "ALL";
        switch (what) {
            case "ALL":
                settings.reset(session, "all");
                session.discardAll();
                return tag("DISCARD ALL");
            case "PLANS":
                session.prepared().clear();
                return tag("DISCARD PLANS");
            case "SEQUENCES":
            case "TEMP":
            case "TEMPORARY":
                return tag("DISCARD " + what);
            default:
                throw new PgSqlException("42601", "syntax error at or near \"" + what + "\"");
        }
    }

    private Result deallocate(String text) throws PgSqlException {
        String arg = body(text).substring("DEALLOCATE".length()).trim();
        if (arg.regionMatches(true, 0, "PREPARE", 0, 7)) {
            arg = arg.substring(7).trim();
        }
        if (arg.equalsIgnoreCase("all")) {
            session.prepared().clear();
            return tag("DEALLOCATE ALL");
        }
        String name = unquoteIdent(arg);
        if (session.prepared().remove(name) == null) {
            throw new PgSqlException("26000", "prepared statement \"" + name + "\" does not exist");
        }
        return tag("DEALLOCATE");
    }

    // ---- parsing helpers ---------------------------------------------------------------------------------

    private static String body(String text) {
        String s = PgSqlScanner.stripComments(text).trim();
        while (s.endsWith(";")) {
            s = s.substring(0, s.length() - 1).trim();
        }
        return s;
    }

    private static String unquoteIdent(String s) {
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            return s.substring(1, s.length() - 1).replace("\"\"", "\"");
        }
        return s.toLowerCase(Locale.ROOT);
    }

    /** Splits a SET value list at top-level commas and unquotes each value. */
    static List<String> parseValues(String tail) throws PgSqlException {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int i = 0;
        int n = tail.length();
        boolean any = false;
        while (i < n) {
            char c = tail.charAt(i);
            if (c == '\'') {
                int end = PgSqlScanner.skipOpaque(tail, i);
                String lit = tail.substring(i + 1, Math.max(i + 1, end - 1));
                cur.append(lit.replace("''", "'"));
                any = true;
                i = end;
            } else if (c == ',') {
                out.add(cur.toString().trim());
                cur.setLength(0);
                i++;
            } else {
                cur.append(c);
                any = true;
                i++;
            }
        }
        if (any || cur.length() > 0) {
            out.add(cur.toString().trim());
        }
        if (out.isEmpty()) {
            throw new PgSqlException("42601", "syntax error at end of input");
        }
        return out;
    }

    /** Writes the RowDescription and DataRows of a SHOW result. */
    static void writeRows(PgOutput out, Result r) {
        out.begin('T').int2(r.columns.size());
        for (String c : r.columns) {
            out.cstring(c).int4(0).int2(0).int4(PgTypes.TEXT.oid()).int2(PgTypes.TEXT.len()).int4(PgTypes.NO_TYPMOD)
                    .int2(0);
        }
        out.end();
        for (List<String> row : r.rows) {
            out.begin('D').int2(row.size());
            for (String v : row) {
                byte[] b = v.getBytes(StandardCharsets.UTF_8);
                out.int4(b.length).bytes(b);
            }
            out.end();
        }
    }
}
