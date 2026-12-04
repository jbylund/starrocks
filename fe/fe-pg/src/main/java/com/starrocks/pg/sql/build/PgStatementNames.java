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

package com.starrocks.pg.sql.build;

import com.starrocks.pg.sql.proto.PgQuery;

import java.util.Locale;

/** Readable names for PG nodes, for error messages and command tags. */
public final class PgStatementNames {
    private PgStatementNames() {
    }

    /** {@code CREATE_SCHEMA_STMT} to {@code CREATE SCHEMA}; {@code SUB_LINK} to {@code SUB LINK}. */
    public static String of(PgQuery.Node node) {
        String name = node.getNodeCase().name();
        if (name.endsWith("_STMT")) {
            name = name.substring(0, name.length() - "_STMT".length());
        }
        return name.replace('_', ' ').toUpperCase(Locale.ROOT);
    }

    /** {@code OBJECT_MATVIEW} to {@code MATERIALIZED VIEW}, {@code OBJECT_FOREIGN_TABLE} to {@code FOREIGN TABLE}. */
    public static String of(PgQuery.ObjectType type) {
        String name = type.name().substring("OBJECT_".length());
        return name.equals("MATVIEW") ? "MATERIALIZED VIEW" : name.replace('_', ' ');
    }
}
