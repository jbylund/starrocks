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

package com.starrocks.pg.compat;

import com.starrocks.server.GlobalStateMgr;

/**
 * Facade over the FE lifecycle state. Used by the PG main class to start the PG listener only once the FE can serve.
 */
public final class CompatLifecycle {
    private CompatLifecycle() {
    }

    /** True once {@code GlobalStateMgr} has replayed the journal and the node is ready to serve queries. */
    public static boolean isReady() {
        return GlobalStateMgr.getCurrentState().isReady();
    }
}
