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

package com.starrocks.pg.sql.build;

import com.starrocks.sql.parser.NodePosition;
import com.starrocks.sql.parser.ParsingException;

/**
 * A PG statement that cannot be translated. The message carries the {@code [pg:SSSSS@N]} marker, which the PG wire
 * layer (WS2) turns into the SQLSTATE and position of the ErrorResponse and strips from the text.
 *
 * <p>Unlike its parent, {@link #getMessage()} is just the marker and the message, without the "Getting syntax error"
 * prefix that a MySQL client would expect.
 */
public class PgParsingException extends ParsingException {
    private final String sqlState;
    private final int position;
    private final String text;

    public PgParsingException(String sqlState, String message, int position) {
        super(message, NodePosition.ZERO);
        this.sqlState = sqlState;
        this.position = position;
        this.text = marker(sqlState, position) + " " + message;
    }

    /** {@code [pg:42601@15]}, or {@code [pg:0A000]} when the position is unknown. */
    public static String marker(String sqlState, int position) {
        return position > 0 ? "[pg:" + sqlState + "@" + position + "]" : "[pg:" + sqlState + "]";
    }

    /** Feature not supported ({@code 0A000}). */
    public static PgParsingException unsupported(String what) {
        return new PgParsingException("0A000", what + " is not supported", 0);
    }

    public static PgParsingException unsupported(String what, int position) {
        return new PgParsingException("0A000", what + " is not supported", position);
    }

    /** Syntax or semantic error with a given SQLSTATE. */
    public static PgParsingException of(String sqlState, String message) {
        return new PgParsingException(sqlState, message, 0);
    }

    public String sqlState() {
        return sqlState;
    }

    public int position() {
        return position;
    }

    @Override
    public String getMessage() {
        return text;
    }
}
