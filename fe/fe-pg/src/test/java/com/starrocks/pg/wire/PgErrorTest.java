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
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

public class PgErrorTest {
    @Test
    public void markerCarriesSqlStateAndPositionAndIsStripped() {
        PgError e = PgError.fromMysqlError(1064, "HY000", "[pg:42601@15] syntax error at or near \"FORM\"");
        Assertions.assertEquals("42601", e.sqlState());
        Assertions.assertEquals(15, e.position());
        Assertions.assertEquals("syntax error at or near \"FORM\"", e.message());
    }

    @Test
    public void markerWithoutPositionAndInTheMiddle() {
        PgError e = PgError.fromMysqlError(0, null, "Getting analyzing error. [pg:42P01] relation \"t\" does not exist");
        Assertions.assertEquals("42P01", e.sqlState());
        Assertions.assertEquals(0, e.position());
        Assertions.assertEquals("Getting analyzing error. relation \"t\" does not exist", e.message());
    }

    @Test
    public void markerWinsOverTheErrorNumber() {
        PgError e = PgError.fromMysqlError(ErrorCode.ERR_BAD_TABLE_ERROR.getCode(), "42S02", "[pg:0A000] nope");
        Assertions.assertEquals("0A000", e.sqlState());
    }

    @Test
    public void mapsByErrorNumber() {
        Assertions.assertEquals("42P01", map(ErrorCode.ERR_BAD_TABLE_ERROR));
        Assertions.assertEquals("42703", map(ErrorCode.ERR_BAD_FIELD_ERROR));
        Assertions.assertEquals("3F000", map(ErrorCode.ERR_BAD_DB_ERROR));
        Assertions.assertEquals("42501", map(ErrorCode.ERR_ACCESS_DENIED));
        Assertions.assertEquals("57014", map(ErrorCode.ERR_TIMEOUT));
        Assertions.assertEquals("42P07", map(ErrorCode.ERR_TABLE_EXISTS_ERROR));
    }

    private static String map(ErrorCode code) {
        return PgError.fromMysqlError(code.getCode(), new String(code.getSqlState()), "m").sqlState();
    }

    @Test
    public void everyAccessDeniedCodeMapsTo42501() {
        for (ErrorCode code : ErrorCode.values()) {
            if (code.name().contains("ACCESS_DENIED")) {
                Assertions.assertEquals("42501", map(code), code.name());
            }
        }
    }

    @Test
    public void fallsBackToMysqlStateThenXX000() {
        Assertions.assertEquals("42P01", PgError.fromMysqlError(9999, "42S02", "x").sqlState());
        Assertions.assertEquals("XX000", PgError.fromMysqlError(9999, "HY000", "x").sqlState());
        Assertions.assertEquals("XX000", PgError.fromMysqlError(1064, null, null).sqlState());
    }

    @Test
    public void parseErrorsWithoutMarkerAre42601() {
        Assertions.assertEquals("42601", PgError.fromMysqlError(1064, "42000",
                "Getting syntax error at line 1, column 14. Detail message: Unexpected input 'FORM'").sqlState());
    }

    @Test
    public void fromPgSqlException() {
        PgError e = PgError.of(new PgSqlException("42883", "function f() does not exist", 8));
        Assertions.assertEquals("42883", e.sqlState());
        Assertions.assertEquals(8, e.position());
        Assertions.assertEquals("ERROR", e.severity());
    }

    @Test
    public void realAnalyzerMessagesMapToTheirSqlStates() {
        String[][] cases = {
                {"Getting analyzing error. Detail message: No database selected.", "3D000"},
                {"Getting syntax error at line 1, column 0. Detail message: Unexpected input 'selec'.", "42601"},
                {"Getting analyzing error. Detail message: Column 'id' is ambiguous.", "42702"},
                {"Getting analyzing error. Detail message: Unknown table 'information_schema.nosuch'.", "42P01"},
                {"Getting analyzing error. Detail message: Column 'nosuchcol' cannot be resolved.", "42703"},
                {"Getting analyzing error from line 1, column 7 to line 1, column 18. Detail message: "
                        + "No matching function with signature: pg_sleep(tinyint(4)).", "42883"},
        };
        for (String[] c : cases) {
            Assertions.assertEquals(c[1], PgError.fromMysqlError(1064, "42000", c[0]).sqlState(), c[0]);
        }
    }
}
