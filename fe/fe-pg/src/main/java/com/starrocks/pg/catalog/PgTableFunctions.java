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

package com.starrocks.pg.catalog;

import com.starrocks.pg.api.PgSession;
import com.starrocks.sql.ast.Relation;
import com.starrocks.sql.ast.ValuesRelation;
import com.starrocks.sql.ast.expression.Expr;
import com.starrocks.type.Type;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Set-returning catalog functions that appear in FROM: {@code pg_get_keywords()}, and functions that return no rows in
 * fe-pg ({@code pg_partition_ancestors}, {@code pg_available_extensions}) with PG's columns.
 */
final class PgTableFunctions {
    /** {word, catcode, catdesc}: a short list of PG keywords; U unreserved, C col_name, T type_func_name, R reserved. */
    private static final String[][] KEYWORDS = {
        {"all", "R"}, {"and", "R"}, {"any", "R"}, {"array", "R"}, {"as", "R"}, {"asc", "R"}, {"between", "C"},
        {"bigint", "C"}, {"boolean", "C"}, {"both", "R"}, {"case", "R"}, {"cast", "R"}, {"char", "C"},
        {"check", "R"}, {"column", "R"}, {"constraint", "R"}, {"create", "R"}, {"cross", "T"}, {"current_date", "R"},
        {"current_user", "R"}, {"date", "U"}, {"default", "R"}, {"desc", "R"}, {"distinct", "R"}, {"else", "R"},
        {"end", "R"}, {"except", "R"}, {"false", "R"}, {"for", "R"}, {"foreign", "R"}, {"from", "R"},
        {"full", "T"}, {"grant", "R"}, {"group", "R"}, {"having", "R"}, {"in", "R"}, {"inner", "T"},
        {"int", "C"}, {"integer", "C"}, {"intersect", "R"}, {"into", "R"}, {"is", "T"}, {"join", "T"},
        {"leading", "R"}, {"left", "T"}, {"like", "T"}, {"limit", "R"}, {"natural", "T"}, {"not", "R"},
        {"null", "R"}, {"numeric", "C"}, {"offset", "R"}, {"on", "R"}, {"only", "R"}, {"or", "R"},
        {"order", "R"}, {"outer", "T"}, {"primary", "R"}, {"references", "R"}, {"right", "T"}, {"select", "R"},
        {"smallint", "C"}, {"table", "R"}, {"text", "U"}, {"then", "R"}, {"time", "C"}, {"timestamp", "C"},
        {"to", "R"}, {"true", "R"}, {"union", "R"}, {"unique", "R"}, {"user", "R"}, {"using", "R"},
        {"varchar", "C"}, {"view", "U"}, {"when", "R"}, {"where", "R"}, {"with", "R"}
    };

    private PgTableFunctions() {
    }

    static Optional<Relation> resolve(String rawName, List<Expr> args, PgSession session) {
        String name = rawName.toLowerCase(Locale.ROOT);
        if (name.startsWith("pg_catalog.")) {
            name = name.substring("pg_catalog.".length());
        }
        switch (name) {
            case "pg_get_keywords":
                if (!args.isEmpty()) {
                    return Optional.empty();
                }
                List<List<Object>> rows = new ArrayList<>();
                for (String[] k : KEYWORDS) {
                    String desc = k[1].equals("R") ? "reserved" : k[1].equals("U") ? "unreserved"
                            : k[1].equals("C") ? "unreserved (cannot be function or type name)"
                            : "reserved (can be function or type name)";
                    rows.add(List.of(k[0], k[1], desc));
                }
                return Optional.of(relation("word:text catcode:char catdesc:text", rows));
            case "pg_partition_ancestors":
                return args.size() == 1 ? Optional.of(relation("relid:oid", List.of())) : Optional.empty();
            case "pg_partition_ancestors$ordinality":
                // the name WITH ORDINALITY adds to a function: the function's columns and a bigint position
                return args.size() == 1 ? Optional.of(relation("relid:oid ordinality:int8", List.of())) : Optional.empty();
            case "pg_available_extensions":
                return args.isEmpty() ? Optional.of(relation(
                        "name:name default_version:text comment:text", List.of()))
                        : Optional.empty();
            default:
                return Optional.empty();
        }
    }

    static Relation relation(String colSpec, List<List<Object>> rows) {
        List<String> names = new ArrayList<>();
        List<Type> types = new ArrayList<>();
        for (String token : colSpec.split(" ")) {
            PgCol c = PgCol.of(token.substring(0, token.indexOf(':')), token.substring(token.indexOf(':') + 1));
            names.add(c.name());
            types.add(c.type());
        }
        List<List<Expr>> exprs = new ArrayList<>();
        for (List<Object> row : rows) {
            List<Expr> out = new ArrayList<>();
            for (int i = 0; i < row.size(); i++) {
                out.add(Lit.of(row.get(i), types.get(i)));
            }
            exprs.add(out);
        }
        return new ValuesRelation(exprs, names, types);
    }
}
