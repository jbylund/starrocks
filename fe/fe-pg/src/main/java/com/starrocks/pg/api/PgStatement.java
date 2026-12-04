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

/**
 * One statement of a PG query string.
 *
 * <p>Defined by WS1 (contract). Produced by WS3 ({@link PgStatementSplitter#split}), consumed by WS2 on each
 * Query or Parse message.
 *
 * @param text       this statement's slice of the query string
 * @param kind       {@link Kind#EXECUTE} (sent to ConnectProcessor) or {@link Kind#LOCAL} (run by WS2)
 * @param tag        the command tag for CommandComplete
 * @param paramCount number of {@code $n} placeholders
 */
public record PgStatement(String text, Kind kind, PgCommandTag tag, int paramCount) {
}
