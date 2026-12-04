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

import java.util.List;

/**
 * Splits a PG query string into statements, and classifies each one.
 *
 * <p>Implemented by WS3. Called by WS2 on each Query or Parse message, before anything reaches
 * ConnectProcessor. WS3's dialect parser reuses the parse tree built here for the same text on the same
 * thread, so a statement is parsed once on the PG FE.
 */
public interface PgStatementSplitter {
    List<PgStatement> split(String pgSql, PgSession session) throws PgSqlException;
}
