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

import com.starrocks.authentication.AuthenticationException;
import com.starrocks.qe.ConnectContext;
import com.starrocks.server.GlobalStateMgr;

import java.util.Optional;

/** WS2 startup helpers over core services that the wire package may not import directly. */
public final class CompatWireStartup {
    private CompatWireStartup() {
    }

    /** Points the context at the running global state. */
    public static void bindGlobalState(ConnectContext ctx) {
        ctx.setGlobalStateMgr(GlobalStateMgr.getCurrentState());
    }

    /** Authenticates a cleartext password; returns the failure message, or empty on success. */
    public static Optional<String> authenticatePassword(ConnectContext ctx, String user, String password,
                                                        String remoteHost) {
        try {
            CompatAuth.authenticate(ctx, CompatAuth.passwordCredentials(user, password, remoteHost));
            return Optional.empty();
        } catch (AuthenticationException e) {
            return Optional.of(String.valueOf(e.getMessage()));
        }
    }
}
