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
 * One row of {@code SHOW ALL} and {@code pg_settings}.
 *
 * @param name        canonical name as PG spells it, for example {@code DateStyle}
 * @param value       current value for the session
 * @param description short description
 * @param reportable  whether PG reports it with ParameterStatus ({@code GUC_REPORT})
 * @param readOnly    whether {@code SET} is refused
 */
public record PgSetting(String name, String value, String description, boolean reportable, boolean readOnly) {
}
