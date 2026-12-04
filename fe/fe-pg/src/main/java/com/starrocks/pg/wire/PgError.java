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

import com.starrocks.common.ErrorCode;
import com.starrocks.pg.api.PgSqlException;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * An error as it is sent in {@code ErrorResponse}, and the mapping from StarRocks errors to PG SQLSTATEs.
 *
 * <p>The mapping order is: the {@code [pg:SSSSS@N]} marker in the message (the convention from the fe-pg brief),
 * then the StarRocks error number, then well-known message texts (many analyzer errors arrive with no error number),
 * then the MySQL SQLSTATE, then {@code XX000}.
 */
public final class PgError {
    public static final String SEVERITY_ERROR = "ERROR";
    public static final String SEVERITY_FATAL = "FATAL";

    /** The marker WS3 and WS4 put in exception messages to carry a SQLSTATE across the MySQL ERR packet. */
    private static final Pattern MARKER = Pattern.compile("\\[pg:([0-9A-Z]{5})(?:@(\\d+))?\\]");

    private static final Map<Integer, String> BY_CODE = new HashMap<>();
    private static final Map<String, String> BY_MYSQL_STATE = new HashMap<>();

    private static final String[][] MESSAGE_PATTERNS = {
            {"(?i)getting syntax error|syntax error|mismatched input|no viable alternative|extraneous input"
                    + "|unexpected input|token recognition error|missing .* at", "42601"},
            {"(?i)unknown table|table .* (does not exist|doesn't exist|is not found|not exist)"
                    + "|can't find table|cannot find table", "42P01"},
            {"(?i)unknown column|column .* cannot be resolved|cannot be resolved|can't find column", "42703"},
            {"(?i)unknown database|database .* (does not exist|not exist|doesn't exist)", "3F000"},
            {"(?i)access denied|permission denied|no privilege|does not have the privilege|not authorized"
                    + "|lacks the privilege|privilege .* required", "42501"},
            {"(?i)query (was )?cancel+ed|cancel+ed|cancel+ing|reach(ed)? (its )?timeout|query timeout|timeout",
                    "57014"},
            {"(?i)no matching function|unknown function|function .* not found", "42883"},
            {"(?i)no database selected", "3D000"},
            {"(?i)column .* is ambiguous|ambiguous column", "42702"},
            {"(?i)division by zero|divide by zero", "22012"},
            {"(?i)already exists", "42P07"},
            {"(?i)too many connections", "53300"},
    };
    private static final Pattern[] COMPILED = new Pattern[MESSAGE_PATTERNS.length];

    static {
        for (ErrorCode code : ErrorCode.values()) {
            String name = code.name();
            if (name.contains("ACCESS_DENIED")) {
                BY_CODE.put(code.getCode(), "42501");
            }
        }
        BY_CODE.put(ErrorCode.ERR_BAD_TABLE_ERROR.getCode(), "42P01");
        BY_CODE.put(ErrorCode.ERR_BAD_FIELD_ERROR.getCode(), "42703");
        BY_CODE.put(ErrorCode.ERR_BAD_DB_ERROR.getCode(), "3F000");
        BY_CODE.put(ErrorCode.ERR_NO_DB_ERROR.getCode(), "3D000");
        BY_CODE.put(ErrorCode.ERR_TABLE_EXISTS_ERROR.getCode(), "42P07");
        BY_CODE.put(ErrorCode.ERR_DB_CREATE_EXISTS.getCode(), "42P06");
        BY_CODE.put(ErrorCode.ERR_DUP_FIELDNAME.getCode(), "42701");
        BY_CODE.put(ErrorCode.ERR_NON_UNIQ_ERROR.getCode(), "42702");
        BY_CODE.put(ErrorCode.ERR_WRONG_VALUE_COUNT.getCode(), "42601");
        BY_CODE.put(ErrorCode.ERR_TIMEOUT.getCode(), "57014");
        BY_CODE.put(ErrorCode.ERR_UNKNOWN_SYSTEM_VARIABLE.getCode(), "42704");
        BY_CODE.put(ErrorCode.ERR_WRONG_VALUE_FOR_VAR.getCode(), "22023");
        BY_CODE.put(ErrorCode.ERR_TOO_MANY_USER_CONNECTIONS.getCode(), "53300");

        BY_MYSQL_STATE.put("42S02", "42P01");
        BY_MYSQL_STATE.put("42S22", "42703");
        BY_MYSQL_STATE.put("42S01", "42P07");
        BY_MYSQL_STATE.put("42S21", "42701");
        BY_MYSQL_STATE.put("3D000", "3D000");
        BY_MYSQL_STATE.put("3F000", "3F000");
        BY_MYSQL_STATE.put("28000", "28000");
        BY_MYSQL_STATE.put("53400", "57014");
        BY_MYSQL_STATE.put("42602", "42601");
        BY_MYSQL_STATE.put("42601", "42601");
        BY_MYSQL_STATE.put("42P01", "42P01");
        for (int i = 0; i < MESSAGE_PATTERNS.length; i++) {
            COMPILED[i] = Pattern.compile(MESSAGE_PATTERNS[i][0]);
        }
    }

    private final String severity;
    private final String sqlState;
    private final String message;
    private final int position;

    public PgError(String severity, String sqlState, String message, int position) {
        this.severity = severity;
        this.sqlState = sqlState;
        this.message = message;
        this.position = position;
    }

    public static PgError error(String sqlState, String message) {
        return new PgError(SEVERITY_ERROR, sqlState, message, 0);
    }

    public static PgError fatal(String sqlState, String message) {
        return new PgError(SEVERITY_FATAL, sqlState, message, 0);
    }

    public static PgError of(PgSqlException e) {
        return new PgError(SEVERITY_ERROR, e.sqlState(), e.getMessage(), e.position().orElse(0));
    }

    /**
     * Maps a MySQL ERR packet.
     *
     * @param mysqlCode  the StarRocks error number
     * @param mysqlState the five-character MySQL SQLSTATE, or {@code null} when the packet has none
     */
    public static PgError fromMysqlError(int mysqlCode, String mysqlState, String rawMessage) {
        String text = rawMessage == null ? "" : rawMessage;
        Matcher m = MARKER.matcher(text);
        if (m.find()) {
            String state = m.group(1);
            int position = m.group(2) == null ? 0 : parsePosition(m.group(2));
            String after = text.substring(m.end());
            if (after.startsWith(" ")) {
                after = after.substring(1);
            }
            String cleaned = text.substring(0, m.start()) + after;
            return new PgError(SEVERITY_ERROR, state, cleaned, position);
        }
        String state = BY_CODE.get(mysqlCode);
        if (state == null) {
            state = fromMessage(text);
        }
        if (state == null && mysqlState != null) {
            state = BY_MYSQL_STATE.get(mysqlState);
        }
        return new PgError(SEVERITY_ERROR, state == null ? "XX000" : state, text, 0);
    }

    private static int parsePosition(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String fromMessage(String text) {
        for (int i = 0; i < COMPILED.length; i++) {
            if (COMPILED[i].matcher(text).find()) {
                return MESSAGE_PATTERNS[i][1];
            }
        }
        return null;
    }

    public String severity() {
        return severity;
    }

    public String sqlState() {
        return sqlState;
    }

    public String message() {
        return message;
    }

    /** 1-based position in the query text, or 0. */
    public int position() {
        return position;
    }

    /** Writes this as an ErrorResponse ({@code E}), or a NoticeResponse when {@code type} is {@code N}. */
    public void writeTo(PgOutput out, char type) {
        out.begin(type);
        out.int1('S').cstring(severity);
        out.int1('V').cstring(severity);
        out.int1('C').cstring(sqlState);
        out.int1('M').cstring(message);
        if (position > 0) {
            out.int1('P').cstring(Integer.toString(position));
        }
        out.int1(0);
        out.end();
    }
}
