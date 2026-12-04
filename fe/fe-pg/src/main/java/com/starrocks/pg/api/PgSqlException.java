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

package com.starrocks.pg.api;

import java.util.OptionalInt;

/**
 * A failure that reaches the PG client as an {@code ErrorResponse}.
 *
 * <p>Implemented by WS1 (contract). Thrown by WS3 ({@link PgStatementSplitter}, the dialect parser) and
 * WS4; caught and encoded by WS2, which maps {@link #sqlState()}, {@link #getMessage()} and
 * {@link #position()} to the S/C/M/P fields.
 */
public class PgSqlException extends Exception {
    private final String sqlState;
    private final int position;

    public PgSqlException(String sqlState, String message) {
        this(sqlState, message, 0);
    }

    /**
     * @param position 1-based character offset of the error in the query text; 0 or less means unknown
     */
    public PgSqlException(String sqlState, String message, int position) {
        super(message);
        this.sqlState = sqlState;
        this.position = position;
    }

    public PgSqlException(String sqlState, String message, int position, Throwable cause) {
        super(message, cause);
        this.sqlState = sqlState;
        this.position = position;
    }

    /** The five-character PG SQLSTATE, for example {@code 42601} (syntax_error) or {@code 0A000}. */
    public String sqlState() {
        return sqlState;
    }

    /** 1-based position of the error in the query text, if known. */
    public OptionalInt position() {
        return position > 0 ? OptionalInt.of(position) : OptionalInt.empty();
    }
}
