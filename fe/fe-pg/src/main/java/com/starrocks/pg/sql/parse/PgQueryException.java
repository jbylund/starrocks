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

package com.starrocks.pg.sql.parse;

/**
 * A PG syntax error reported by libpg_query. Thrown from native code, so the constructor signature is fixed:
 * {@code (String, int)}.
 */
public class PgQueryException extends RuntimeException {
    private final int cursorPos;

    /**
     * @param cursorPos 1-based character offset of the error in the query text, or 0 when unknown
     */
    public PgQueryException(String message, int cursorPos) {
        super(message);
        this.cursorPos = cursorPos;
    }

    public int cursorPos() {
        return cursorPos;
    }
}
