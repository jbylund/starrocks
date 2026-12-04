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

package com.starrocks.pg.sql.ast;

import java.util.ArrayList;
import java.util.List;

/**
 * Translates a SQL/JSON path to the path syntax of the StarRocks JSON functions. Only {@code $}, member accessors
 * ({@code .key}, {@code ."key"}), non-negative array subscripts and the {@code [*]} wildcard are supported; the modes
 * {@code lax} and {@code strict} translate the same. Anything else is refused.
 */
final class SqlJsonPath {
    private SqlJsonPath() {
    }

    static String translate(String text) {
        String s = text.trim();
        if (s.startsWith("lax ")) {
            s = s.substring(4).trim();
        } else if (s.startsWith("strict ")) {
            s = s.substring(7).trim();
        }
        if (!s.startsWith("$")) {
            throw refused(text);
        }
        List<PgJson.Step> steps = new ArrayList<>();
        int i = 1;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '.') {
                i++;
                if (i < s.length() && s.charAt(i) == '"') {
                    int end = s.indexOf('"', i + 1);
                    if (end < 0 || s.substring(i + 1, end).contains("\\")) {
                        throw refused(text);
                    }
                    steps.add(PgJson.Step.key(s.substring(i + 1, end)));
                    i = end + 1;
                } else {
                    int start = i;
                    while (i < s.length() && (Character.isLetterOrDigit(s.charAt(i)) || s.charAt(i) == '_')) {
                        i++;
                    }
                    if (start == i) {
                        throw refused(text);   // .*, .** and item methods such as .size()
                    }
                    if (i < s.length() && s.charAt(i) == '(') {
                        throw refused(text);
                    }
                    steps.add(PgJson.Step.key(s.substring(start, i)));
                }
            } else if (c == '[') {
                int end = s.indexOf(']', i);
                if (end < 0) {
                    throw refused(text);
                }
                String inner = s.substring(i + 1, end).trim();
                if (inner.equals("*")) {
                    steps.add(PgJson.Step.wildcard());
                } else if (inner.matches("\\d+")) {
                    steps.add(PgJson.Step.index(Long.parseLong(inner)));
                } else {
                    throw refused(text);   // last, ranges, lists and expressions
                }
                i = end + 1;
            } else {
                throw refused(text);   // filters, operators, variables
            }
        }
        return PgJson.path(steps);
    }

    private static PgParsingException refused(String path) {
        return PgParsingException.unsupported("the SQL/JSON path '" + path + "'");
    }
}
