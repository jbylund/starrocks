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

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;

/**
 * A minimal PG lexer for the three jobs WS2 needs: finding {@code $n} placeholders, splitting at {@code ;}, and
 * reading the leading keywords of a statement. It knows about the places where those characters are not code:
 * single-quoted strings (with {@code E''} backslash escapes), quoted identifiers, dollar quotes, line comments
 * and nested block comments.
 */
public final class PgSqlScanner {
    private PgSqlScanner() {
    }

    private static boolean isIdentChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$' || c > 127;
    }

    /**
     * If a quoted string, quoted identifier, dollar quote or comment starts at {@code i}, the index just past it;
     * otherwise -1. An unterminated construct runs to the end of the text, as it does in PG's lexer.
     */
    public static int skipOpaque(String s, int i) {
        int n = s.length();
        char c = s.charAt(i);
        if (c == '\'') {
            boolean escapes = i > 0 && (s.charAt(i - 1) == 'E' || s.charAt(i - 1) == 'e')
                    && (i < 2 || !isIdentChar(s.charAt(i - 2)));
            int j = i + 1;
            while (j < n) {
                char d = s.charAt(j);
                if (escapes && d == '\\') {
                    j += 2;
                    continue;
                }
                if (d == '\'') {
                    if (j + 1 < n && s.charAt(j + 1) == '\'') {
                        j += 2;
                        continue;
                    }
                    return j + 1;
                }
                j++;
            }
            return n;
        }
        if (c == '"') {
            int j = i + 1;
            while (j < n) {
                if (s.charAt(j) == '"') {
                    if (j + 1 < n && s.charAt(j + 1) == '"') {
                        j += 2;
                        continue;
                    }
                    return j + 1;
                }
                j++;
            }
            return n;
        }
        if (c == '-' && i + 1 < n && s.charAt(i + 1) == '-') {
            int j = i + 2;
            while (j < n && s.charAt(j) != '\n' && s.charAt(j) != '\r') {
                j++;
            }
            return j;
        }
        if (c == '/' && i + 1 < n && s.charAt(i + 1) == '*') {
            int depth = 1;
            int j = i + 2;
            while (j < n && depth > 0) {
                if (s.charAt(j) == '/' && j + 1 < n && s.charAt(j + 1) == '*') {
                    depth++;
                    j += 2;
                } else if (s.charAt(j) == '*' && j + 1 < n && s.charAt(j + 1) == '/') {
                    depth--;
                    j += 2;
                } else {
                    j++;
                }
            }
            return j;
        }
        if (c == '$' && (i == 0 || !isIdentChar(s.charAt(i - 1)))) {
            int j = i + 1;
            if (j < n && (Character.isLetter(s.charAt(j)) || s.charAt(j) == '_' || s.charAt(j) > 127)) {
                while (j < n && (Character.isLetterOrDigit(s.charAt(j)) || s.charAt(j) == '_' || s.charAt(j) > 127)) {
                    j++;
                }
            }
            if (j < n && s.charAt(j) == '$') {
                String tag = s.substring(i, j + 1);
                int close = s.indexOf(tag, j + 1);
                return close < 0 ? n : close + tag.length();
            }
        }
        return -1;
    }

    /** The highest {@code $n} in the code of the statement, or 0. */
    public static int countParams(String sql) {
        int max = 0;
        int i = 0;
        int n = sql.length();
        while (i < n) {
            int skip = skipOpaque(sql, i);
            if (skip >= 0) {
                i = skip;
                continue;
            }
            if (sql.charAt(i) == '$' && (i == 0 || !isIdentChar(sql.charAt(i - 1)))) {
                int j = i + 1;
                while (j < n && sql.charAt(j) >= '0' && sql.charAt(j) <= '9') {
                    j++;
                }
                if (j > i + 1 && j - i - 1 <= 5) {
                    max = Math.max(max, Integer.parseInt(sql.substring(i + 1, j)));
                    i = j;
                    continue;
                }
            }
            i++;
        }
        return max;
    }

    /** Replaces every {@code $n} in code (not in strings, identifiers or comments) with {@code literals.apply(n)}. */
    public static String replaceParams(String sql, IntFunction<String> literals) {
        StringBuilder out = new StringBuilder(sql.length() + 32);
        int i = 0;
        int n = sql.length();
        while (i < n) {
            int skip = skipOpaque(sql, i);
            if (skip >= 0) {
                out.append(sql, i, skip);
                i = skip;
                continue;
            }
            char c = sql.charAt(i);
            if (c == '$' && (i == 0 || !isIdentChar(sql.charAt(i - 1)))) {
                int j = i + 1;
                while (j < n && sql.charAt(j) >= '0' && sql.charAt(j) <= '9') {
                    j++;
                }
                if (j > i + 1 && j - i - 1 <= 5) {
                    out.append(literals.apply(Integer.parseInt(sql.substring(i + 1, j))));
                    i = j;
                    continue;
                }
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    /** Splits at top-level semicolons. Each piece is trimmed; pieces with no code (blank or comments) are kept out. */
    public static List<String> splitStatements(String sql) {
        List<String> out = new ArrayList<>();
        int start = 0;
        int i = 0;
        int n = sql.length();
        while (i < n) {
            int skip = skipOpaque(sql, i);
            if (skip >= 0) {
                i = skip;
                continue;
            }
            if (sql.charAt(i) == ';') {
                addPiece(out, sql.substring(start, i));
                start = i + 1;
            }
            i++;
        }
        addPiece(out, sql.substring(start));
        return out;
    }

    private static void addPiece(List<String> out, String piece) {
        if (!stripComments(piece).isBlank()) {
            out.add(piece.trim());
        }
    }

    /** The text with comments replaced by spaces; strings are kept. */
    public static String stripComments(String sql) {
        StringBuilder out = new StringBuilder(sql.length());
        int i = 0;
        int n = sql.length();
        while (i < n) {
            int skip = skipOpaque(sql, i);
            if (skip >= 0) {
                char c = sql.charAt(i);
                if (c == '-' || c == '/') {
                    out.append(' ');
                } else {
                    out.append(sql, i, skip);
                }
                i = skip;
                continue;
            }
            out.append(sql.charAt(i));
            i++;
        }
        return out.toString();
    }

    /** Upper-cased leading words of the statement, comments removed, at most {@code max} words. */
    public static List<String> leadingWords(String sql, int max) {
        String s = stripComments(sql).trim();
        List<String> words = new ArrayList<>();
        int i = 0;
        int n = s.length();
        while (i < n && words.size() < max) {
            while (i < n && (Character.isWhitespace(s.charAt(i)) || s.charAt(i) == '(')) {
                i++;
            }
            int j = i;
            while (j < n && (Character.isLetterOrDigit(s.charAt(j)) || s.charAt(j) == '_')) {
                j++;
            }
            if (j == i) {
                break;
            }
            words.add(s.substring(i, j).toUpperCase(java.util.Locale.ROOT));
            i = j;
        }
        return words;
    }
}
