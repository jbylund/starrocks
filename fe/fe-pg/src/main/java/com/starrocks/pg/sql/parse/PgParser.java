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

package com.starrocks.pg.sql.parse;

import com.google.protobuf.InvalidProtocolBufferException;
import com.starrocks.pg.api.PgConfig;
import com.starrocks.pg.api.PgSqlException;
import com.starrocks.pg.sql.proto.PgQuery;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Parses PG text into libpg_query trees: size cap, error mapping, statement slicing and the per-thread parse cache.
 *
 * <p>The splitter parses each query string once and caches every statement's tree under its text. The dialect
 * parser asks for the same text on the same thread, so a statement is parsed once on the PG FE. An entry is
 * removed when it is taken, and the cache is small, so nothing large stays pinned to a connection thread.
 *
 * <p>Errors carry SQLSTATE and position: {@code 42601} with PG's cursor position for syntax errors, {@code 58000}
 * when the native library is missing, {@code 54000} for a statement over {@code pg_max_statement_bytes} and
 * {@code 54001} for input nested too deeply.
 */
public final class PgParser {
    private static final int CACHE_ENTRIES = 8;
    private static final int CACHE_MAX_TEXT_CHARS = 1 << 20;

    private static final ThreadLocal<Map<String, Statement>> CACHE = ThreadLocal.withInitial(
            () -> new LinkedHashMap<>(16, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Statement> eldest) {
                    return size() > CACHE_ENTRIES;
                }
            });

    /** One statement of a query string: its own text and its parse tree. */
    public record Statement(String text, PgQuery.Node node) {
    }

    private PgParser() {
    }

    /** Parses a query string into its statements. Comments and empty statements produce none. */
    public static List<Statement> parse(String sql) throws PgSqlException {
        byte[] bytes = checkedBytes(sql);
        PgQuery.ParseResult result = parseBytes(bytes);
        List<Statement> statements = new ArrayList<>(result.getStmtsCount());
        for (PgQuery.RawStmt raw : result.getStmtsList()) {
            int start = raw.getStmtLocation();
            int len = raw.getStmtLen() == 0 ? bytes.length - start : raw.getStmtLen();
            String text = new String(bytes, start, len, StandardCharsets.UTF_8).strip();
            statements.add(new Statement(text, raw.getStmt()));
        }
        return statements;
    }

    /** Like {@link #parse}, and remembers each statement for {@link #take(String)} on this thread. */
    public static List<Statement> parseAndCache(String sql) throws PgSqlException {
        List<Statement> statements = parse(sql);
        Map<String, Statement> cache = CACHE.get();
        for (Statement s : statements) {
            if (s.text().length() <= CACHE_MAX_TEXT_CHARS) {
                cache.put(s.text(), s);
            }
        }
        return statements;
    }

    /** The cached statement with this exact text, removed from the cache, or null. */
    public static Statement take(String text) {
        return CACHE.get().remove(text.strip());
    }

    /** Drops this thread's cache; for tests. */
    public static void clearCache() {
        CACHE.get().clear();
    }

    /** The highest {@code $n} in the text, 0 when there is none. Uses the PG scanner, so strings and comments are skipped. */
    public static int paramCount(String sql) throws PgSqlException {
        if (sql.indexOf('$') < 0) {
            return 0;
        }
        byte[] bytes = checkedBytes(sql);
        PgQuery.ScanResult scan;
        try {
            scan = PgQueryNative.scan(bytes);
        } catch (PgQueryException e) {
            throw syntaxError(e);
        } catch (InvalidProtocolBufferException | StackOverflowError e) {
            throw new PgSqlException("54001", "statement too complex", 0, e);
        }
        int max = 0;
        for (PgQuery.ScanToken t : scan.getTokensList()) {
            if (t.getToken() == PgQuery.Token.PARAM) {
                max = Math.max(max, Integer.parseInt(new String(bytes, t.getStart() + 1, t.getEnd() - t.getStart() - 1,
                        StandardCharsets.UTF_8)));
            }
        }
        return max;
    }

    private static byte[] checkedBytes(String sql) throws PgSqlException {
        if (!PgQueryNative.isAvailable()) {
            throw new PgSqlException("58000", "the PostgreSQL SQL dialect is not available on this platform ("
                    + PgQueryNative.platform() + "): " + PgQueryNative.loadFailure());
        }
        byte[] bytes = sql.getBytes(StandardCharsets.UTF_8);
        long max = PgConfig.get().getLong(PgConfig.PG_MAX_STATEMENT_BYTES);
        if (bytes.length > max) {
            throw new PgSqlException("54000", "statement is too large: " + bytes.length + " bytes, the limit is "
                    + max + " (pg_max_statement_bytes)");
        }
        return bytes;
    }

    private static PgQuery.ParseResult parseBytes(byte[] bytes) throws PgSqlException {
        try {
            return PgQueryNative.parse(bytes);
        } catch (PgQueryException e) {
            throw syntaxError(e);
        } catch (InvalidProtocolBufferException | StackOverflowError e) {
            throw new PgSqlException("54001", "statement is nested too deeply", 0, e);
        }
    }

    private static PgSqlException syntaxError(PgQueryException e) {
        return new PgSqlException("42601", e.getMessage(), e.cursorPos(), e);
    }
}
