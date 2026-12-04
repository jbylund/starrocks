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

import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The PG command tag, the text of {@code CommandComplete}.
 *
 * <p>Defined by WS1 (contract). Chosen by WS3 (inside {@link PgStatement}), rendered by WS2 with
 * {@link #render(long)} once the row count is known.
 */
public final class PgCommandTag {
    /** How the row count is shown in the tag. */
    public enum CountStyle {
        /** {@code NAME} only, no count: CREATE TABLE, SET, BEGIN. */
        NONE,
        /** {@code NAME n}: SELECT, UPDATE, DELETE, FETCH, COPY. */
        ROWS,
        /** {@code INSERT 0 n}: the legacy oid column is always 0. */
        INSERT
    }

    private static final Map<String, PgCommandTag> KNOWN = new ConcurrentHashMap<>();

    public static final PgCommandTag SELECT = known("SELECT", CountStyle.ROWS);
    public static final PgCommandTag INSERT = known("INSERT", CountStyle.INSERT);
    public static final PgCommandTag UPDATE = known("UPDATE", CountStyle.ROWS);
    public static final PgCommandTag DELETE = known("DELETE", CountStyle.ROWS);
    public static final PgCommandTag CREATE_TABLE = known("CREATE TABLE", CountStyle.NONE);
    public static final PgCommandTag DROP_TABLE = known("DROP TABLE", CountStyle.NONE);
    public static final PgCommandTag CREATE_VIEW = known("CREATE VIEW", CountStyle.NONE);
    public static final PgCommandTag SET = known("SET", CountStyle.NONE);
    public static final PgCommandTag SHOW = known("SHOW", CountStyle.NONE);
    public static final PgCommandTag BEGIN = known("BEGIN", CountStyle.NONE);
    public static final PgCommandTag COMMIT = known("COMMIT", CountStyle.NONE);
    public static final PgCommandTag ROLLBACK = known("ROLLBACK", CountStyle.NONE);
    public static final PgCommandTag DISCARD_ALL = known("DISCARD ALL", CountStyle.NONE);
    public static final PgCommandTag DEALLOCATE = known("DEALLOCATE", CountStyle.NONE);

    private final String name;
    private final CountStyle countStyle;

    private PgCommandTag(String name, CountStyle countStyle) {
        this.name = name;
        this.countStyle = countStyle;
    }

    private static PgCommandTag known(String name, CountStyle style) {
        PgCommandTag tag = new PgCommandTag(name, style);
        KNOWN.put(name, tag);
        return tag;
    }

    /** An arbitrary tag. A known name returns the shared constant; any other name renders as-is, without a count. */
    public static PgCommandTag of(String name) {
        Objects.requireNonNull(name, "name");
        String normalized = name.trim().toUpperCase(Locale.ROOT);
        PgCommandTag tag = KNOWN.get(normalized);
        return tag != null ? tag : new PgCommandTag(normalized, CountStyle.NONE);
    }

    /** An arbitrary tag that renders with a row count, for example {@code of("FETCH", CountStyle.ROWS)}. */
    public static PgCommandTag of(String name, CountStyle style) {
        return new PgCommandTag(name.trim().toUpperCase(Locale.ROOT), Objects.requireNonNull(style, "style"));
    }

    public String name() {
        return name;
    }

    public CountStyle countStyle() {
        return countStyle;
    }

    /** The CommandComplete text: {@code SELECT 3}, {@code INSERT 0 5}, {@code UPDATE 2}, {@code CREATE TABLE}. */
    public String render(long rows) {
        switch (countStyle) {
            case ROWS:
                return name + " " + rows;
            case INSERT:
                return name + " 0 " + rows;
            default:
                return name;
        }
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof PgCommandTag that && name.equals(that.name) && countStyle == that.countStyle;
    }

    @Override
    public int hashCode() {
        return Objects.hash(name, countStyle);
    }

    @Override
    public String toString() {
        return name;
    }
}
