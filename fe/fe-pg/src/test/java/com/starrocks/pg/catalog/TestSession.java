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

package com.starrocks.pg.catalog;

import com.starrocks.pg.api.PgSession;
import com.starrocks.qe.ConnectContext;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/** A live PG session over a ConnectContext, for tests. */
class TestSession implements PgSession {
    private final ConnectContext ctx;
    private final Map<String, String> values = new HashMap<>();

    TestSession(ConnectContext ctx) {
        this.ctx = ctx;
    }

    @Override
    public ConnectContext context() {
        return ctx;
    }

    @Override
    public String currentCatalog() {
        return ctx.getCurrentCatalog();
    }

    @Override
    public String currentSchema() {
        return ctx.getDatabase();
    }

    @Override
    public Optional<String> setting(String name) {
        return Optional.ofNullable(values.get(name));
    }

    @Override
    public Map<String, String> settingValues() {
        return values;
    }

    @Override
    public boolean isLive() {
        return true;
    }
}
