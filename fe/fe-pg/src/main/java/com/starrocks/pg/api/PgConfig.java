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

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

/**
 * fe-pg settings from {@code conf/pg.conf} ({@code key = value} lines, like {@code fe.conf}). {@code Config.java}
 * stays untouched. WS1 loads it at startup and calls {@link #install}; everyone else reads {@link #get()}.
 * Every key and its default is listed here, so workstreams don't add keys elsewhere; the fe-pg docs page documents
 * them.
 */
public final class PgConfig {
    public static final String PG_PORT = "pg_port";
    public static final String PG_REQUIRE_TLS = "pg_require_tls";
    public static final String PG_SSL_CERT = "pg_ssl_cert";
    public static final String PG_SSL_KEY = "pg_ssl_key";
    public static final String PG_IO_THREADS = "pg_io_threads";
    public static final String PG_SERVER_VERSION = "pg_server_version";
    public static final String PG_PORTAL_BUFFER_BYTES = "pg_portal_buffer_bytes";
    public static final String PG_MAX_STATEMENT_BYTES = "pg_max_statement_bytes";
    public static final String PG_CATALOG_CACHE_TTL_MS = "pg_catalog_cache_ttl_ms";
    public static final String PG_CATALOG_MAX_ROWS = "pg_catalog_max_rows";

    private static final Map<String, String> DEFAULTS = Map.of(
            PG_PORT, "5432",
            PG_REQUIRE_TLS, "true",
            PG_IO_THREADS, "4",
            PG_SERVER_VERSION, "18.4",
            PG_PORTAL_BUFFER_BYTES, String.valueOf(64L << 20),
            PG_MAX_STATEMENT_BYTES, String.valueOf(16L << 20),
            PG_CATALOG_CACHE_TTL_MS, "5000",
            PG_CATALOG_MAX_ROWS, "100000");

    private static volatile PgConfig current = new PgConfig(Collections.emptyMap());

    private final Map<String, String> values;

    private PgConfig(Map<String, String> overrides) {
        Map<String, String> v = new HashMap<>(DEFAULTS);
        v.putAll(overrides);
        this.values = Collections.unmodifiableMap(v);
    }

    /** All defaults. */
    public static PgConfig defaults() {
        return new PgConfig(Collections.emptyMap());
    }

    /** Defaults overridden by the given values; for tests and for the loader. */
    public static PgConfig of(Map<String, String> overrides) {
        return new PgConfig(overrides);
    }

    /** Reads a {@code pg.conf}; a missing file gives the defaults. */
    public static PgConfig load(Path file) throws IOException {
        if (!Files.exists(file)) {
            return defaults();
        }
        Properties props = new Properties();
        try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            props.load(r);
        }
        Map<String, String> m = new HashMap<>();
        props.stringPropertyNames().forEach(k -> m.put(k.trim(), props.getProperty(k).trim()));
        return new PgConfig(m);
    }

    /** The process-wide config: defaults until WS1's main class installs the loaded one. */
    public static PgConfig get() {
        return current;
    }

    public static void install(PgConfig config) {
        current = config;
    }

    /** The raw value, or {@code null} when unset and without a default. */
    public String getString(String key) {
        return values.get(key);
    }

    public int getInt(String key) {
        return Integer.parseInt(values.get(key));
    }

    public long getLong(String key) {
        return Long.parseLong(values.get(key));
    }

    public boolean getBoolean(String key) {
        return Boolean.parseBoolean(values.get(key));
    }

    public int port() {
        return getInt(PG_PORT);
    }

    public boolean requireTls() {
        return getBoolean(PG_REQUIRE_TLS);
    }

    public String serverVersion() {
        return getString(PG_SERVER_VERSION);
    }

    public Map<String, String> asMap() {
        return values;
    }
}
