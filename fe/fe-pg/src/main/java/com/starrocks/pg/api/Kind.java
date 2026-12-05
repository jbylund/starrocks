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
 * How WS2 handles one {@link PgStatement}.
 *
 * <p>Defined by WS1 (contract), chosen by WS3's {@link PgStatementSplitter}, consumed by WS2.
 */
public enum Kind {
    /** Sent to {@code ConnectProcessor} as a {@code COM_QUERY}. */
    EXECUTE,
    /** Handled inside WS2 without reaching the processor: SET, BEGIN, COMMIT, ROLLBACK, DISCARD and similar. */
    LOCAL
}
