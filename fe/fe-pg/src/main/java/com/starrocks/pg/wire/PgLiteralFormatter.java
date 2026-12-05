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

import com.starrocks.pg.api.PgSqlException;
import com.starrocks.pg.api.PgTypes;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

/**
 * Renders bound parameters as typed SQL literals: the one injection boundary of the extended protocol.
 *
 * <p>The value is always inside single quotes, and the only characters that need escaping inside them are escaped
 * here, so no value can end the literal:
 * <ul>
 *   <li>{@link Style#PG}: {@code '<value>'::<type>}. With {@code standard_conforming_strings = on} a single
 *       quote is doubled and nothing else is special. Used when the real PG dialect (WS3) parses the text.</li>
 *   <li>{@link Style#STARROCKS}: the same shape with StarRocks type names, and backslashes doubled as well, because
 *       the StarRocks lexer treats a backslash as an escape. Used while the M1 stub dialect parses the text.</li>
 * </ul>
 * Values containing NUL are refused by {@link PgValues#decodeParam}; the formatter itself treats a NUL as an error.
 */
public final class PgLiteralFormatter {
    /** Which parser reads the rendered text. */
    public enum Style {
        PG,
        STARROCKS
    }

    private PgLiteralFormatter() {
    }

    /** The literal for a SQL NULL parameter. */
    public static String nullLiteral(int oid, Style style) {
        String type = castType(oid, style, "");
        if (type == null) {
            return "NULL";
        }
        return style == Style.PG ? "NULL::" + type : "CAST(NULL AS " + type + ")";
    }

    /** The literal for a non-NULL parameter whose canonical text form is {@code value}. */
    public static String literal(int oid, String value, Style style) throws PgSqlException {
        if (value.indexOf('\0') >= 0) {
            throw new PgSqlException("22021", "invalid byte sequence for encoding \"UTF8\": 0x00");
        }
        if (oid == PgTypes.BYTEA.oid() && style == Style.STARROCKS) {
            return "x'" + byteaHex(value) + "'";
        }
        String type = castType(oid, style, value);
        String quoted = quote(value, style);
        return type == null ? quoted : quoted + "::" + type;
    }

    /** {@code '<value>'} with the escapes the style needs. */
    public static String quote(String value, Style style) {
        StringBuilder sb = new StringBuilder(value.length() + 2);
        sb.append('\'');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\'') {
                sb.append("''");
            } else if (c == '\\' && style == Style.STARROCKS) {
                sb.append("\\\\");
            } else {
                sb.append(c);
            }
        }
        return sb.append('\'').toString();
    }

    /** Replaces each {@code $n} of the statement with {@code literals.get(n - 1)}. */
    public static String render(String sql, List<String> literals) throws PgSqlException {
        int needed = PgSqlScanner.countParams(sql);
        if (needed > literals.size()) {
            throw new PgSqlException("08P01", "bind message supplies " + literals.size()
                    + " parameters, but prepared statement requires " + needed);
        }
        return PgSqlScanner.replaceParams(sql, n -> literals.get(n - 1));
    }

    /** The cast target for a type, or {@code null} for a bare literal. */
    private static String castType(int oid, Style style, String value) {
        boolean pg = style == Style.PG;
        switch (oid) {
            case 16:
                return pg ? "bool" : "boolean";
            case 21:
                return pg ? "int2" : "smallint";
            case 23:
                return pg ? "int4" : "int";
            case 20:
            case 26:
                return pg ? (oid == 26 ? "oid" : "int8") : "bigint";
            case 700:
                return pg ? "float4" : "float";
            case 701:
                return pg ? "float8" : "double";
            case 1700:
                return pg ? "numeric" : decimalType(value);
            case 1082:
                return "date";
            case 1114:
            case 1184:
                return pg ? (oid == 1114 ? "timestamp" : "timestamptz") : "datetime";
            case 1083:
                return "time";
            case 114:
            case 3802:
                return pg ? (oid == 114 ? "json" : "jsonb") : "json";
            case 17:
                return "bytea";
            case 2950:
                return pg ? "uuid" : null;
            case 25:
            case 1043:
            case 1042:
            case 19:
            case 18:
                return pg ? PgTypes.byOid(oid).name() : null;
            default:
                // unknown (705, 0): the parser resolves the type from context, as PG does
                return null;
        }
    }

    private static String decimalType(String value) {
        try {
            BigDecimal d = new BigDecimal(value.trim());
            int scale = Math.max(0, Math.min(d.scale(), 30));
            return "decimal(38," + scale + ")";
        } catch (NumberFormatException e) {
            return "decimal(38,9)";
        }
    }

    private static String byteaHex(String value) {
        if (value.startsWith("\\x")) {
            String h = value.substring(2);
            if (h.matches("([0-9a-fA-F]{2})*")) {
                return h.toLowerCase(Locale.ROOT);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            sb.append(String.format("%02x", b & 0xFF));
        }
        return sb.toString();
    }
}
