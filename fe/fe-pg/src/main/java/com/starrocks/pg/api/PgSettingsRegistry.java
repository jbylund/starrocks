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
import java.util.Map;
import java.util.Optional;

/**
 * The one registry behind {@code SET}, {@code RESET}, {@code SHOW}, {@code current_setting()}, {@code pg_settings}
 * and ParameterStatus. WS4 implements it (registered through {@code META-INF/services}); WS2 calls it for local
 * statements and ParameterStatus; WS4's own functions and relations read it. State lives in
 * {@link PgSession#settingValues()}. Settings that map to a StarRocks session variable ({@code TimeZone},
 * {@code statement_timeout}) are written through to the {@code ConnectContext}.
 */
public interface PgSettingsRegistry {
    /** Current value of a setting, by case-insensitive name; empty when the name is unknown. */
    Optional<String> get(PgSession session, String name);

    /** {@code SET name = value}. Throws 42704 for an unknown name, 55P02/22023 for read-only or invalid values. */
    void set(PgSession session, String name, String value) throws PgSqlException;

    /** {@code RESET name}; {@code RESET ALL} when name is {@code "all"}. */
    void reset(PgSession session, String name) throws PgSqlException;

    /** Every setting with its current value, in name order. */
    List<PgSetting> all(PgSession session);

    /**
     * The reportable settings and their current values, by canonical name. WS2 sends these at startup and,
     * after each local {@code SET}/{@code RESET}, sends ParameterStatus for every entry whose value changed.
     */
    Map<String, String> reportable(PgSession session);
}
