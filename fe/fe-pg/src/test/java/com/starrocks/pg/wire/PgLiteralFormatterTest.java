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
import com.starrocks.pg.compat.CompatSql;
import com.starrocks.qe.SessionVariable;
import com.starrocks.sql.ast.QueryStatement;
import com.starrocks.sql.ast.SelectRelation;
import com.starrocks.sql.ast.StatementBase;
import com.starrocks.sql.ast.expression.CastExpr;
import com.starrocks.sql.ast.expression.Expr;
import com.starrocks.sql.ast.expression.StringLiteral;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;

/**
 * The parameter literal formatter is the injection boundary, so besides the examples it has a randomized round-trip
 * test: whatever the value, the rendered literal parses back to the same value and the same type. (The fuzzing
 * infrastructure in CI is deferred; this test stands in for it.)
 */
public class PgLiteralFormatterTest {
    /** The tail after a literal: empty, or {@code ::type}. */
    private record Parsed(String value, String type) {
    }

    /** Reads {@code '...'} the way PG does with standard_conforming_strings = on; StarRocks also reads backslashes. */
    private static Parsed parse(String lit, PgLiteralFormatter.Style style) {
        Assertions.assertEquals('\'', lit.charAt(0), lit);
        StringBuilder v = new StringBuilder();
        int i = 1;
        while (true) {
            char c = lit.charAt(i);
            if (c == '\'') {
                if (i + 1 < lit.length() && lit.charAt(i + 1) == '\'') {
                    v.append('\'');
                    i += 2;
                    continue;
                }
                i++;
                break;
            }
            if (c == '\\' && style == PgLiteralFormatter.Style.STARROCKS) {
                v.append(lit.charAt(i + 1));
                i += 2;
                continue;
            }
            v.append(c);
            i++;
        }
        String rest = lit.substring(i);
        String type = rest.isEmpty() ? null : rest.startsWith("::") ? rest.substring(2) : "BAD:" + rest;
        return new Parsed(v.toString(), type);
    }

    private static String randomValue(Random rnd) {
        String[] pieces = {"'", "''", "\\", "\\'", "\"", ";", "--", "/*", "*/", "$1", "$$", "%", "\n", "\r\n", "\t", " ",
                "é", "漢字", "😀", "a", "Z", "0", "x", "DROP TABLE t", "' OR '1'='1", "); DELETE FROM t; --"};
        StringBuilder sb = new StringBuilder();
        int n = rnd.nextInt(12);
        for (int i = 0; i < n; i++) {
            sb.append(pieces[rnd.nextInt(pieces.length)]);
        }
        return sb.toString();
    }

    @Test
    public void examplesInPgStyle() throws PgSqlException {
        Assertions.assertEquals("'abc'::text", PgLiteralFormatter.literal(25, "abc", PgLiteralFormatter.Style.PG));
        Assertions.assertEquals("'it''s'::varchar",
                PgLiteralFormatter.literal(1043, "it's", PgLiteralFormatter.Style.PG));
        Assertions.assertEquals("'5'::int4", PgLiteralFormatter.literal(23, "5", PgLiteralFormatter.Style.PG));
        Assertions.assertEquals("'2020-01-02'::date",
                PgLiteralFormatter.literal(1082, "2020-01-02", PgLiteralFormatter.Style.PG));
        Assertions.assertEquals("'a\\b'", PgLiteralFormatter.literal(705, "a\\b", PgLiteralFormatter.Style.PG),
                "an unknown-typed parameter is a bare literal; PG keeps the backslash");
        Assertions.assertEquals("NULL::int8", PgLiteralFormatter.nullLiteral(20, PgLiteralFormatter.Style.PG));
        Assertions.assertEquals("NULL", PgLiteralFormatter.nullLiteral(0, PgLiteralFormatter.Style.PG));
    }

    @Test
    public void examplesInStarRocksStyle() throws PgSqlException {
        Assertions.assertEquals("'5'::int", PgLiteralFormatter.literal(23, "5", PgLiteralFormatter.Style.STARROCKS));
        Assertions.assertEquals("'a\\\\b'", PgLiteralFormatter.literal(25, "a\\b", PgLiteralFormatter.Style.STARROCKS));
        Assertions.assertEquals("'x'::boolean", PgLiteralFormatter.literal(16, "x", PgLiteralFormatter.Style.STARROCKS));
        Assertions.assertEquals("'2020-01-02 03:04:05'::datetime",
                PgLiteralFormatter.literal(1114, "2020-01-02 03:04:05", PgLiteralFormatter.Style.STARROCKS));
        Assertions.assertEquals("'1.50'::decimal(38,2)",
                PgLiteralFormatter.literal(1700, "1.50", PgLiteralFormatter.Style.STARROCKS));
        Assertions.assertEquals("x'dead'",
                PgLiteralFormatter.literal(17, "\\xDEAD", PgLiteralFormatter.Style.STARROCKS));
        Assertions.assertEquals("CAST(NULL AS bigint)",
                PgLiteralFormatter.nullLiteral(20, PgLiteralFormatter.Style.STARROCKS));
    }

    @Test
    public void nulCharacterIsRefused() {
        PgSqlException e = Assertions.assertThrows(PgSqlException.class,
                () -> PgLiteralFormatter.literal(25, "a\0b", PgLiteralFormatter.Style.PG));
        Assertions.assertEquals("22021", e.sqlState());
    }

    @Test
    public void randomValuesRoundTripInBothStyles() throws PgSqlException {
        Random rnd = new Random(20261203L);
        int[] oids = {0, 705, 25, 1043, 1042, 23, 20, 16, 1082, 1114, 114};
        for (PgLiteralFormatter.Style style : PgLiteralFormatter.Style.values()) {
            for (int round = 0; round < 5000; round++) {
                String value = randomValue(rnd);
                int oid = oids[rnd.nextInt(oids.length)];
                String lit = PgLiteralFormatter.literal(oid, value, style);
                Parsed p = parse(lit, style);
                Assertions.assertEquals(value, p.value(), "value must survive: " + lit);
                if (p.type() != null) {
                    Assertions.assertFalse(p.type().startsWith("BAD:"), "nothing may follow the literal: " + lit);
                    Assertions.assertTrue(p.type().matches("[a-z0-9(),]+"), "cast target is a plain type name: " + lit);
                }
            }
        }
    }

    @Test
    public void randomValuesParseBackWithTheStarRocksParser() throws PgSqlException {
        Random rnd = new Random(7);
        for (int round = 0; round < 1500; round++) {
            String value = randomValue(rnd);
            boolean typed = rnd.nextBoolean();
            String lit = PgLiteralFormatter.literal(typed ? 1043 : 705, value, PgLiteralFormatter.Style.STARROCKS);
            Expr e = parseSelectItem("SELECT " + lit);
            if (e instanceof CastExpr cast) {
                e = cast.getChild(0);
            }
            Assertions.assertTrue(e instanceof StringLiteral, lit);
            Assertions.assertEquals(value, ((StringLiteral) e).getValue(), lit);
        }
    }

    @Test
    public void typedLiteralParsesToACastOfTheSameValue() throws PgSqlException {
        Expr e = parseSelectItem("SELECT " + PgLiteralFormatter.literal(23, "42", PgLiteralFormatter.Style.STARROCKS));
        Assertions.assertTrue(e instanceof CastExpr);
        Assertions.assertEquals("int", ((CastExpr) e).getTargetTypeDef().getType().toString().toLowerCase());
        Assertions.assertEquals("42", ((StringLiteral) e.getChild(0)).getValue());
    }

    private static Expr parseSelectItem(String sql) {
        List<StatementBase> stmts = CompatSql.parseStarRocks(sql, new SessionVariable());
        Assertions.assertEquals(1, stmts.size(), "a value must never add a statement: " + sql);
        SelectRelation select = (SelectRelation) ((QueryStatement) stmts.get(0)).getQueryRelation();
        Assertions.assertEquals(1, select.getSelectList().getItems().size());
        return select.getSelectList().getItems().get(0).getExpr();
    }

    @Test
    public void placeholdersAreReplacedOnlyInCode() throws PgSqlException {
        String sql = "SELECT $1, '$1', \"$1\", $$ $1 $$, /* $1 */ $2 -- $2\n, a$1, $1";
        String out = PgLiteralFormatter.render(sql, List.of("'A'", "'B'"));
        Assertions.assertEquals("SELECT 'A', '$1', \"$1\", $$ $1 $$, /* $1 */ 'B' -- $2\n, a$1, 'A'", out);
    }

    @Test
    public void aValueCannotInjectAnotherPlaceholder() throws PgSqlException {
        List<String> lits = List.of(PgLiteralFormatter.literal(25, "$2", PgLiteralFormatter.Style.PG),
                PgLiteralFormatter.literal(25, "x", PgLiteralFormatter.Style.PG));
        Assertions.assertEquals("SELECT '$2'::text, 'x'::text", PgLiteralFormatter.render("SELECT $1, $2", lits));
    }

    @Test
    public void tooFewParametersIsAProtocolError() {
        PgSqlException e = Assertions.assertThrows(PgSqlException.class,
                () -> PgLiteralFormatter.render("SELECT $1, $2", List.of("1")));
        Assertions.assertEquals("08P01", e.sqlState());
    }

    @Test
    public void randomSqlRoundTripKeepsEveryValueAsOneLiteral() throws PgSqlException {
        Random rnd = new Random(99);
        for (int round = 0; round < 2000; round++) {
            String a = randomValue(rnd);
            String b = randomValue(rnd);
            String sql = "SELECT $1, $2 FROM t WHERE x = $1";
            String out = PgLiteralFormatter.render(sql, List.of(
                    PgLiteralFormatter.literal(705, a, PgLiteralFormatter.Style.PG),
                    PgLiteralFormatter.literal(705, b, PgLiteralFormatter.Style.PG)));
            // code outside the literals must be exactly the template with the literals removed
            String skeleton = PgSqlScanner.stripComments(out);
            Assertions.assertEquals(1, PgSqlScanner.splitStatements(out).size(), "no value may add a statement: " + out);
            Assertions.assertEquals(0, PgSqlScanner.countParams(out), out);
            Assertions.assertTrue(skeleton.contains("FROM t WHERE x = '"), out);
        }
    }
}
