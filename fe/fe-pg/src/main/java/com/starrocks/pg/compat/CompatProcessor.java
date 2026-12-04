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
package com.starrocks.pg.compat;

import com.starrocks.mysql.RequestPackage;
import com.starrocks.qe.ConnectContext;
import com.starrocks.qe.ConnectProcessor;

import java.nio.ByteBuffer;

/**
 * Facade over {@link ConnectProcessor}. Used by WS2.
 */
public final class CompatProcessor {
    private CompatProcessor() {
    }

    public static ConnectProcessor create(ConnectContext ctx) {
        return new ConnectProcessor(ctx);
    }

    /** Runs one MySQL-framed request (command byte and payload in {@code request}) through the processor. */
    public static void processOnce(ConnectProcessor processor, int packageId, ByteBuffer request) throws Exception {
        processor.processOnce(new RequestPackage(packageId, request));
    }

    public static void processOnce(ConnectProcessor processor, RequestPackage request) throws Exception {
        processor.processOnce(request);
    }
}
