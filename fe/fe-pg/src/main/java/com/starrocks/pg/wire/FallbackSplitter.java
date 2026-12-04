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
import com.starrocks.pg.api.PgCommandTag;
import com.starrocks.pg.api.PgSession;
import com.starrocks.pg.api.PgSqlException;
import com.starrocks.pg.api.PgStatement;
import com.starrocks.pg.api.PgStatementSplitter;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The splitter WS2 uses until WS3's lands. It splits at semicolons outside quotes, dollar quotes and comments,
 * classifies by the leading keywords, derives the command tag and counts {@code $n}.
 *
 * <p>LOCAL: {@code SET}, {@code RESET}, {@code SHOW <setting>}, the transaction statements, {@code DISCARD} and
 * {@code DEALLOCATE}. {@code SHOW} with anything that is not a single known setting, such as {@code SHOW TABLES},
 * is EXECUTE.
 */
public final class FallbackSplitter implements PgStatementSplitter {
    private static final Set<String> MODIFIERS = Set.of("OR", "REPLACE", "TEMP", "TEMPORARY", "UNIQUE", "EXTERNAL",
            "IF", "NOT", "EXISTS", "UNLOGGED", "RECURSIVE", "ROLE", "DYNAMIC");
    private static final Set<String> LOCAL_ONE = Set.of("SET", "RESET", "BEGIN", "COMMIT", "END", "ROLLBACK", "ABORT",
            "SAVEPOINT", "RELEASE", "DISCARD", "DEALLOCATE", "DECLARE", "FETCH", "MOVE", "CLOSE");

    private final Predicate<String> knownSetting;

    /** @param knownSetting whether a name is a PG setting, for telling {@code SHOW x} from {@code SHOW TABLES} */
    public FallbackSplitter(Predicate<String> knownSetting) {
        this.knownSetting = knownSetting;
    }

    @Override
    public List<PgStatement> split(String pgSql, PgSession session) throws PgSqlException {
        List<PgStatement> out = new ArrayList<>();
        for (String text : PgSqlScanner.splitStatements(pgSql)) {
            out.add(classify(text));
        }
        return out;
    }

    PgStatement classify(String text) {
        List<String> w = PgSqlScanner.leadingWords(text, 8);
        int params = PgSqlScanner.countParams(text);
        if (w.isEmpty()) {
            return new PgStatement(text, Kind.EXECUTE, PgCommandTag.SELECT, params);
        }
        String first = w.get(0);
        if (LOCAL_ONE.contains(first) || first.equals("START") && w.size() > 1 && w.get(1).equals("TRANSACTION")) {
            return new PgStatement(text, Kind.LOCAL, localTag(w), params);
        }
        if (first.equals("SHOW") && isLocalShow(text, w)) {
            return new PgStatement(text, Kind.LOCAL, PgCommandTag.SHOW, params);
        }
        return new PgStatement(text, Kind.EXECUTE, executeTag(w), params);
    }

    private boolean isLocalShow(String text, List<String> w) {
        String body = PgSqlScanner.stripComments(text).trim();
        body = body.replaceAll(";\\s*$", "").trim();
        String arg = body.length() > 4 ? body.substring(4).trim() : "";
        if (arg.isEmpty()) {
            return false;
        }
        if (arg.equalsIgnoreCase("all") || arg.replaceAll("\\s+", " ").equalsIgnoreCase("time zone")
                || arg.replaceAll("\\s+", " ").equalsIgnoreCase("transaction isolation level")) {
            return true;
        }
        if (!arg.matches("[A-Za-z_][A-Za-z0-9_.]*")) {
            return false;
        }
        return knownSetting.test(arg);
    }

    private static PgCommandTag localTag(List<String> w) {
        String first = w.get(0);
        switch (first) {
            case "SET":
                return PgCommandTag.SET;
            case "RESET":
                return PgCommandTag.of("RESET");
            case "BEGIN":
                return PgCommandTag.BEGIN;
            case "START":
                return PgCommandTag.of("START TRANSACTION");
            case "COMMIT":
            case "END":
                return PgCommandTag.COMMIT;
            case "ROLLBACK":
            case "ABORT":
                return PgCommandTag.ROLLBACK;
            case "DISCARD":
                return PgCommandTag.of("DISCARD " + (w.size() > 1 ? w.get(1) : "ALL"));
            case "DEALLOCATE":
                return w.size() > 1 && (w.get(1).equals("ALL")
                        || w.size() > 2 && w.get(1).equals("PREPARE") && w.get(2).equals("ALL"))
                        ? PgCommandTag.of("DEALLOCATE ALL") : PgCommandTag.DEALLOCATE;
            case "DECLARE":
                return PgCommandTag.of("DECLARE CURSOR");
            case "CLOSE":
                return PgCommandTag.of("CLOSE CURSOR");
            default:
                return PgCommandTag.of(first);
        }
    }

    static PgCommandTag executeTag(List<String> w) {
        String first = w.get(0);
        switch (first) {
            case "SELECT":
            case "WITH":
            case "VALUES":
            case "TABLE":
                return PgCommandTag.SELECT;
            case "INSERT":
                return PgCommandTag.INSERT;
            case "UPDATE":
                return PgCommandTag.UPDATE;
            case "DELETE":
                return PgCommandTag.DELETE;
            case "TRUNCATE":
                return PgCommandTag.of("TRUNCATE TABLE");
            case "CREATE":
            case "DROP":
            case "ALTER":
                int i = 1;
                while (i < w.size() && MODIFIERS.contains(w.get(i))) {
                    i++;
                }
                if (i >= w.size()) {
                    return PgCommandTag.of(first);
                }
                String obj = w.get(i);
                if (obj.equals("MATERIALIZED") && i + 1 < w.size()) {
                    obj = obj + " " + w.get(i + 1);
                }
                return PgCommandTag.of(first + " " + obj);
            default:
                return PgCommandTag.of(first.toUpperCase(Locale.ROOT));
        }
    }
}
