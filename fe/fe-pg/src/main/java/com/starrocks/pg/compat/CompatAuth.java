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

import com.starrocks.authentication.AuthChannel;
import com.starrocks.authentication.AuthCredentials;
import com.starrocks.authentication.AuthenticationException;
import com.starrocks.authentication.AuthenticationHandler;
import com.starrocks.catalog.UserIdentity;
import com.starrocks.qe.ConnectContext;

/**
 * Facade over {@link AuthenticationHandler}. Used by WS2.
 */
public final class CompatAuth {
    private CompatAuth() {
    }

    /**
     * A cleartext password credential. {@link AuthChannel} has no PG constant yet, so it is labelled
     * {@code MYSQL}, which makes auth metrics count PG logins as MySQL ones.
     */
    public static AuthCredentials passwordCredentials(String user, String password, String remoteHost) {
        return AuthCredentials.ofPassword(user, password, AuthChannel.MYSQL, remoteHost);
    }

    /** Authenticates the credential and returns the user identity; fails with {@link AuthenticationException}. */
    public static UserIdentity authenticate(ConnectContext ctx, AuthCredentials credentials)
            throws AuthenticationException {
        return AuthenticationHandler.authenticate(ctx, credentials);
    }
}
