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

import com.starrocks.common.DdlException;
import com.starrocks.common.util.TimeUtils;
import com.starrocks.pg.api.PgConfig;
import com.starrocks.pg.api.PgSession;
import com.starrocks.pg.api.PgSetting;
import com.starrocks.pg.api.PgSettingsRegistry;
import com.starrocks.pg.api.PgSqlException;
import com.starrocks.pg.compat.CompatMetadata;
import com.starrocks.pg.compat.CompatSessions;
import com.starrocks.pg.compat.CompatWs4Auth;
import com.starrocks.qe.ConnectContext;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * The PG settings registry behind SET, RESET, SHOW, current_setting(), pg_settings and ParameterStatus. Values that
 * differ from their defaults live in {@link PgSession#settingValues()}; on a read-only session (the leader) reads give
 * the defaults. {@code TimeZone} and {@code statement_timeout} write through to the StarRocks session variables
 * {@code time_zone} and {@code query_timeout}.
 */
public final class PgSettingsRegistryImpl implements PgSettingsRegistry {
    static final PgSettingsRegistryImpl INSTANCE = new PgSettingsRegistryImpl();

    private static final String ORIGINAL_PREFIX = "_orig.";
    private static final String TIME_ZONE = "timezone";
    private static final String STATEMENT_TIMEOUT = "statement_timeout";
    private static final String SEARCH_PATH = "search_path";
    private static final String DEFAULT_SEARCH_PATH = "\"$user\", public";
    /** query_timeout when statement_timeout is reset or set to 0 (no limit in PG; StarRocks needs a positive value). */
    static final int DEFAULT_QUERY_TIMEOUT_S = 300;

    /** The reportable (GUC_REPORT) settings of PostgreSQL 18: PG 16 added scram_iterations, PG 18 search_path. */
    private static final Set<String> REPORTABLE = Set.of("server_version", "server_encoding", "client_encoding",
            "application_name", "default_transaction_read_only", "in_hot_standby", "is_superuser",
            "session_authorization", "datestyle", "intervalstyle", "timezone", "integer_datetimes",
            "standard_conforming_strings", "scram_iterations", SEARCH_PATH);

    /** One setting. */
    private record Def(String name, Function<PgSession, String> defaultValue, String description, String category,
                       String vartype, String context, boolean readOnly, Function<String, String> validator) {
        boolean reportable() {
            return REPORTABLE.contains(name.toLowerCase(Locale.ROOT));
        }
    }

    /** A setting with its current value, as pg_settings shows it. */
    record Described(String name, String value, String unit, String category, String description, String context,
                     String vartype, String source, String bootVal) {
    }

    private static final Map<String, Def> DEFS = new LinkedHashMap<>();

    static {
        ro("server_version", s -> PgConfig.get().serverVersion(), "Shows the server version.", "Preset Options",
                "string");
        ro("server_version_num", s -> String.valueOf(versionNum(PgConfig.get().serverVersion())),
                "Shows the server version as an integer.", "Preset Options", "integer");
        ro("server_encoding", s -> "UTF8", "Sets the server (database) character set encoding.",
                "Preset Options", "string");
        def("client_encoding", s -> "UTF8", "Sets the client's character set encoding.",
                "Client Connection Defaults / Locale and Formatting", "string", "user", false,
                PgSettingsRegistryImpl::validEncoding);
        def("application_name", s -> "", "Sets the application name to be reported in statistics and logs.",
                "Reporting and Logging / What to Log", "string", "user", false, v -> v);
        def("default_transaction_read_only", s -> "off", "Sets the default read-only status of new transactions.",
                "Client Connection Defaults / Statement Behavior", "bool", "user", false, bool("default_transaction_read_only"));
        ro("scram_iterations", s -> "4096", "Sets the iteration count for SCRAM secret generation.",
                "Connections and Authentication / Authentication", "integer");
        ro("in_hot_standby", s -> "off", "Shows whether hot standby is currently active.", "Preset Options", "bool");
        ro("is_superuser", s -> CompatWs4Auth.isSuperuser(s.context()) ? "on" : "off",
                "Shows whether the current user is a superuser.", "Preset Options", "bool");
        ro("session_authorization", s -> s.context().getQualifiedUser(),
                "Sets the session user name.", "Client Connection Defaults / Statement Behavior", "string");
        def("DateStyle", s -> "ISO, MDY", "Sets the display format for date and time values.",
                "Client Connection Defaults / Locale and Formatting", "string", "user", false,
                PgSettingsRegistryImpl::validDateStyle);
        def("IntervalStyle", s -> "postgres", "Sets the display format for interval values.",
                "Client Connection Defaults / Locale and Formatting", "enum", "user", false,
                PgSettingsRegistryImpl::validIntervalStyle);
        def("TimeZone", s -> s.context().getSessionVariable().getTimeZone(),
                "Sets the time zone for displaying and interpreting time stamps.",
                "Client Connection Defaults / Locale and Formatting", "string", "user", false,
                PgSettingsRegistryImpl::validTimeZone);
        ro("integer_datetimes", s -> "on", "Shows whether datetimes are integer based.", "Preset Options", "bool");
        def("standard_conforming_strings", s -> "on", "Causes '...' strings to treat backslashes literally.",
                "Version and Platform Compatibility / Previous PostgreSQL Versions", "bool", "user", false,
                v -> "on".equals(bool("standard_conforming_strings").apply(v)) ? "on" : null);
        def("default_transaction_isolation", s -> "read committed", "Sets the transaction isolation level of each "
                + "new transaction.", "Client Connection Defaults / Statement Behavior", "enum", "user", false,
                v -> v.trim().toLowerCase(Locale.ROOT));
        def(SEARCH_PATH, s -> DEFAULT_SEARCH_PATH, "Sets the schema search order for names that are not "
                + "schema-qualified.", "Client Connection Defaults / Statement Behavior", "string", "user", false,
                v -> v);
        def(STATEMENT_TIMEOUT, s -> "0", "Sets the maximum allowed duration of any statement.",
                "Client Connection Defaults / Statement Behavior", "integer", "user", false,
                PgSettingsRegistryImpl::validDuration);
        def("extra_float_digits", s -> "1", "Sets the number of digits displayed for floating-point values.",
                "Client Connection Defaults / Locale and Formatting", "integer", "user", false, v -> {
                    try {
                        int n = Integer.parseInt(v.trim());
                        return n >= -15 && n <= 3 ? String.valueOf(n) : null;
                    } catch (NumberFormatException e) {
                        return null;
                    }
                });
        ro("max_identifier_length", s -> "63", "Shows the maximum identifier length.", "Preset Options", "integer");
        ro("transaction_isolation", s -> "read committed", "Sets the current transaction's isolation level.",
                "Client Connection Defaults / Statement Behavior", "string");
        ro("transaction_read_only", s -> "off", "Sets the current transaction's read-only status.",
                "Client Connection Defaults / Statement Behavior", "bool");
        def("client_min_messages", s -> "notice", "Sets the message levels that are sent to the client.",
                "Reporting and Logging / When to Log", "enum", "user", false, v -> {
                    String x = v.trim().toLowerCase(Locale.ROOT);
                    return Set.of("debug5", "debug4", "debug3", "debug2", "debug1", "log", "notice", "warning",
                            "error").contains(x) ? x : null;
                });
        def("lock_timeout", s -> "0", "Sets the maximum allowed duration of any wait for a lock.",
                "Client Connection Defaults / Statement Behavior", "integer", "user", false,
                PgSettingsRegistryImpl::validDuration);
        def("idle_in_transaction_session_timeout", s -> "0", "Sets the maximum allowed idle time between queries, "
                + "when in a transaction.", "Client Connection Defaults / Statement Behavior", "integer", "user",
                false, PgSettingsRegistryImpl::validDuration);
        def("bytea_output", s -> "hex", "Sets the output format for bytea.",
                "Client Connection Defaults / Statement Behavior", "enum", "user", false, v -> {
                    String x = v.trim().toLowerCase(Locale.ROOT);
                    return x.equals("hex") || x.equals("escape") ? x : null;
                });
        def("row_security", s -> "on", "Enable row security.", "Client Connection Defaults / Statement Behavior",
                "bool", "user", false, bool("row_security"));
        def("synchronous_commit", s -> "on", "Sets the current transaction's synchronization level.",
                "Write-Ahead Log / Settings", "enum", "user", false, v -> v.trim().toLowerCase(Locale.ROOT));
        ro("lc_collate", s -> "en_US.UTF-8", "Shows the collation order locale.", "Preset Options", "string");
        ro("lc_ctype", s -> "en_US.UTF-8", "Shows the character classification and case conversion locale.",
                "Preset Options", "string");
        ro("max_index_keys", s -> "32", "Shows the maximum number of index keys.", "Preset Options", "integer");
    }

    private static void def(String name, Function<PgSession, String> dflt, String desc, String category,
                            String vartype, String context, boolean readOnly, Function<String, String> validator) {
        DEFS.put(name.toLowerCase(Locale.ROOT), new Def(name, dflt, desc, category, vartype, context, readOnly,
                validator));
    }

    private static void ro(String name, Function<PgSession, String> dflt, String desc, String category,
                           String vartype) {
        def(name, dflt, desc, category, vartype, "internal", true, v -> v);
    }

    private static Function<String, String> bool(String name) {
        return v -> {
            switch (v.trim().toLowerCase(Locale.ROOT)) {
                case "on":
                case "true":
                case "yes":
                case "1":
                case "t":
                    return "on";
                case "off":
                case "false":
                case "no":
                case "0":
                case "f":
                    return "off";
                default:
                    return null;
            }
        };
    }

    static int versionNum(String version) {
        String[] p = version.split("\\.");
        int major = Integer.parseInt(p[0].replaceAll("[^0-9]", ""));
        int minor = p.length > 1 ? Integer.parseInt(p[1].replaceAll("[^0-9]", "")) : 0;
        return major * 10000 + minor;
    }

    private static String validEncoding(String v) {
        String x = v.trim().toLowerCase(Locale.ROOT).replace("-", "").replace("_", "");
        return x.equals("utf8") || x.equals("unicode") ? "UTF8" : null;
    }

    private static String validDateStyle(String v) {
        String[] parts = v.split(",");
        boolean iso = false;
        for (String part : parts) {
            String x = part.trim().toLowerCase(Locale.ROOT);
            if (x.equals("iso")) {
                iso = true;
            } else if (!(x.equals("mdy") || x.equals("dmy") || x.equals("ymd") || x.equals("us")
                    || x.equals("european") || x.isEmpty())) {
                return null;
            }
        }
        return iso ? "ISO, MDY" : null;
    }

    private static String validTimeZone(String v) {
        try {
            return TimeUtils.checkTimeZoneValidAndStandardize(v.trim());
        } catch (DdlException | RuntimeException e) {
            return null;
        }
    }

    private static String validIntervalStyle(String v) {
        String x = v.trim().toLowerCase(Locale.ROOT);
        return Set.of("postgres", "postgres_verbose", "sql_standard", "iso_8601").contains(x) ? x : null;
    }

    /** Milliseconds from a PG duration: a bare number is milliseconds; units ms, s, min, h, d are accepted. */
    static Long parseMillis(String text) {
        String t = text.trim().toLowerCase(Locale.ROOT);
        String[][] units = {
            {"ms", "1"}, {"min", "60000"}, {"s", "1000"}, {"h", "3600000"}, {"d", "86400000"}
        };
        long factor = 1;
        for (String[] u : units) {
            if (t.endsWith(u[0])) {
                t = t.substring(0, t.length() - u[0].length()).trim();
                factor = Long.parseLong(u[1]);
                break;
            }
        }
        try {
            long n = Long.parseLong(t);
            return n < 0 ? null : n * factor;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static String formatMillis(long ms) {
        if (ms == 0) {
            return "0";
        }
        if (ms % 86400000 == 0) {
            return ms / 86400000 + "d";
        }
        if (ms % 3600000 == 0) {
            return ms / 3600000 + "h";
        }
        if (ms % 60000 == 0) {
            return ms / 60000 + "min";
        }
        if (ms % 1000 == 0) {
            return ms / 1000 + "s";
        }
        return ms + "ms";
    }

    private static String validDuration(String v) {
        Long ms = parseMillis(v);
        return ms == null ? null : formatMillis(ms);
    }

    /** Public: registered through META-INF/services. */
    public PgSettingsRegistryImpl() {
    }

    /** Lower-cases, collapses white space and maps PG's multi-word names ({@code SHOW TIME ZONE}) to the setting. */
    static String canonical(String name) {
        String k = name.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        switch (k) {
            case "transaction isolation level":
                return "transaction_isolation";
            case "time zone":
                return TIME_ZONE;
            case "session authorization":
                return "session_authorization";
            default:
                return k;
        }
    }

    // ---- PgSettingsRegistry ------------------------------------------------------------------------------------------

    @Override
    public Optional<String> get(PgSession session, String name) {
        String key = canonical(name);
        Def def = DEFS.get(key);
        if (def == null) {
            return Optional.ofNullable(session.settingValues().get(key));
        }
        return Optional.ofNullable(value(session, key, def));
    }

    private static String value(PgSession session, String key, Def def) {
        if (key.equals(TIME_ZONE)) {
            return def.defaultValue().apply(session);     // the StarRocks time_zone is the single source of truth
        }
        String stored = session.settingValues().get(key);
        return stored != null ? stored : def.defaultValue().apply(session);
    }

    @Override
    public void set(PgSession session, String name, String value) throws PgSqlException {
        String key = canonical(name);
        if (value == null || value.equalsIgnoreCase("default")) {
            reset(session, name);
            return;
        }
        Def def = DEFS.get(key);
        if (def == null) {
            if (key.indexOf('.') > 0) {
                put(session, key, value);
                return;
            }
            throw new PgSqlException("42704", "unrecognized configuration parameter \"" + name + "\"");
        }
        if (def.readOnly()) {
            throw new PgSqlException("55P02", "parameter \"" + def.name() + "\" cannot be changed");
        }
        String normalized = def.validator().apply(value);
        if (normalized == null) {
            throw new PgSqlException("22023", "invalid value for parameter \"" + def.name() + "\": \"" + value
                    + "\"");
        }
        String previous = session.settingValues().get(key);
        put(session, key, normalized);
        try {
            writeThrough(session, key, normalized);
        } catch (PgSqlException | RuntimeException e) {
            if (previous == null) {
                session.settingValues().remove(key);
            } else {
                session.settingValues().put(key, previous);
            }
            throw e;
        }
    }

    private static void put(PgSession session, String key, String value) throws PgSqlException {
        try {
            session.settingValues().put(key, value);
        } catch (UnsupportedOperationException e) {
            throw new PgSqlException("25006", "cannot set parameter \"" + key + "\" on a read-only session");
        }
    }

    /** Applies the StarRocks side of TimeZone, statement_timeout and search_path. */
    private static void writeThrough(PgSession session, String key, String value) throws PgSqlException {
        ConnectContext ctx = session.context();
        switch (key) {
            case TIME_ZONE:
                remember(session, "time_zone", ctx.getSessionVariable().getTimeZone());
                CompatSessions.modifySystemVariable(ctx, "time_zone", value);
                break;
            case STATEMENT_TIMEOUT:
                remember(session, "query_timeout", String.valueOf(ctx.getSessionVariable().getQueryTimeoutS()));
                long ms = parseMillis(value);
                long seconds = ms == 0 ? DEFAULT_QUERY_TIMEOUT_S : Math.max(1, (ms + 999) / 1000);
                CompatSessions.modifySystemVariable(ctx, "query_timeout", String.valueOf(seconds));
                break;
            case SEARCH_PATH:
                applySearchPath(session, value);
                break;
            default:
                break;
        }
    }

    private static void remember(PgSession session, String variable, String original) {
        try {
            session.settingValues().putIfAbsent(ORIGINAL_PREFIX + variable, original);
        } catch (UnsupportedOperationException e) {
            // read-only session: the caller reports the failure when it stores the value
        }
    }

    /** The first existing entry of the search path becomes the current StarRocks database; later entries are ignored. */
    private static void applySearchPath(PgSession session, String value) {
        ConnectContext ctx = session.context();
        for (String raw : value.split(",")) {
            String entry = raw.trim();
            if (entry.length() > 1 && entry.startsWith("\"") && entry.endsWith("\"")) {
                entry = entry.substring(1, entry.length() - 1);
            }
            if (entry.equals("$user")) {
                entry = ctx.getQualifiedUser();
            }
            if (entry == null || entry.equals("pg_catalog") || entry.isEmpty()) {
                continue;
            }
            if (entry.equals("public") && CompatMetadata.getDatabase(ctx, session.currentCatalog(), "public")
                    .isEmpty()) {
                return;     // the alias: keep the current database
            }
            if (CompatMetadata.getDatabase(ctx, session.currentCatalog(), entry).isPresent()
                    && CompatMetadata.isDatabaseVisible(ctx, session.currentCatalog(), entry)) {
                ctx.setDatabase(entry);
                return;
            }
        }
    }

    @Override
    public void reset(PgSession session, String name) throws PgSqlException {
        if (name.equalsIgnoreCase("all")) {
            for (String key : new ArrayList<>(session.settingValues().keySet())) {
                if (!key.startsWith(ORIGINAL_PREFIX)) {
                    resetOne(session, key);
                }
            }
            return;
        }
        String key = canonical(name);
        if (!DEFS.containsKey(key) && key.indexOf('.') < 0) {
            throw new PgSqlException("42704", "unrecognized configuration parameter \"" + name + "\"");
        }
        Def def = DEFS.get(key);
        if (def != null && def.readOnly()) {
            throw new PgSqlException("55P02", "parameter \"" + def.name() + "\" cannot be changed");
        }
        resetOne(session, key);
    }

    private void resetOne(PgSession session, String key) throws PgSqlException {
        Map<String, String> store = session.settingValues();
        ConnectContext ctx = session.context();
        try {
            if (key.equals(TIME_ZONE) && store.containsKey(ORIGINAL_PREFIX + "time_zone")) {
                CompatSessions.modifySystemVariable(ctx, "time_zone", store.remove(ORIGINAL_PREFIX + "time_zone"));
            } else if (key.equals(STATEMENT_TIMEOUT) && store.containsKey(ORIGINAL_PREFIX + "query_timeout")) {
                CompatSessions.modifySystemVariable(ctx, "query_timeout",
                        store.remove(ORIGINAL_PREFIX + "query_timeout"));
            }
            store.remove(key);
            if (key.equals(SEARCH_PATH)) {
                // back to the default "$user", public; this also gives a session without a database one
                applySearchPath(session, DEFAULT_SEARCH_PATH);
            }
        } catch (UnsupportedOperationException e) {
            throw new PgSqlException("25006", "cannot reset parameter \"" + key + "\" on a read-only session");
        }
    }

    @Override
    public List<PgSetting> all(PgSession session) {
        TreeMap<String, PgSetting> sorted = new TreeMap<>();
        for (Map.Entry<String, Def> e : DEFS.entrySet()) {
            Def d = e.getValue();
            sorted.put(e.getKey(), new PgSetting(d.name(), value(session, e.getKey(), d), d.description(),
                    d.reportable(), d.readOnly()));
        }
        for (Map.Entry<String, String> e : session.settingValues().entrySet()) {
            if (!DEFS.containsKey(e.getKey()) && !e.getKey().startsWith(ORIGINAL_PREFIX)) {
                sorted.put(e.getKey(), new PgSetting(e.getKey(), e.getValue(), "Custom setting", false, false));
            }
        }
        return new ArrayList<>(sorted.values());
    }

    @Override
    public Map<String, String> reportable(PgSession session) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, Def> e : DEFS.entrySet()) {
            if (e.getValue().reportable()) {
                out.put(e.getValue().name(), value(session, e.getKey(), e.getValue()));
            }
        }
        return out;
    }

    /** The rows of pg_settings. */
    static List<Described> describe(PgSession session) {
        List<Described> out = new ArrayList<>();
        for (PgSetting s : INSTANCE.all(session)) {
            Def d = DEFS.get(s.name().toLowerCase(Locale.ROOT));
            if (d == null) {
                out.add(new Described(s.name(), s.value(), null, "Customized Options", s.description(), "user",
                        "string", "session", null));
                continue;
            }
            String key = s.name().toLowerCase(Locale.ROOT);
            boolean changed = session.settingValues().containsKey(key);
            out.add(new Described(s.name(), s.value(), key.equals(STATEMENT_TIMEOUT) ? "ms" : null, d.category(),
                    d.description(), d.context(), d.vartype(), changed ? "session" : "default",
                    d.defaultValue().apply(session)));
        }
        return out;
    }
}
