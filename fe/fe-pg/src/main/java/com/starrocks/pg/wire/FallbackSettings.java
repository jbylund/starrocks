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

package com.starrocks.pg.wire;

import com.starrocks.pg.api.PgConfig;
import com.starrocks.pg.api.PgSession;
import com.starrocks.pg.api.PgSetting;
import com.starrocks.pg.api.PgSettingsRegistry;
import com.starrocks.pg.api.PgSqlException;
import com.starrocks.pg.compat.CompatSessions;
import com.starrocks.qe.ConnectContext;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * The settings registry WS2 uses until WS4's lands: the README defaults for the reportable settings, plus a list
 * of common client settings that are accepted and remembered. {@code TimeZone} and {@code statement_timeout} are
 * written through to the StarRocks session variables, as the {@link PgSettingsRegistry} contract describes.
 */
public final class FallbackSettings implements PgSettingsRegistry {
    private record Def(String name, String description, boolean reportable, boolean readOnly) {
    }

    private static final Map<String, Def> DEFS = new LinkedHashMap<>();
    private static final Map<String, String> PLAIN_DEFAULTS = new TreeMap<>();

    static {
        def("application_name", "Sets the application name to be reported in statistics and logs.", true, false);
        def("client_encoding", "Sets the client's character set encoding.", true, false);
        def("DateStyle", "Sets the display format for date and time values.", true, false);
        def("integer_datetimes", "Shows whether datetimes are integer based.", true, true);
        def("IntervalStyle", "Sets the display format for interval values.", true, false);
        def("is_superuser", "Shows whether the current user is a superuser.", true, true);
        def("server_encoding", "Shows the server (database) character set encoding.", true, true);
        def("server_version", "Shows the server version.", true, true);
        def("session_authorization", "Sets the session user name.", true, false);
        def("standard_conforming_strings", "Causes '...' strings to treat backslashes literally.", true, false);
        def("TimeZone", "Sets the time zone for displaying and interpreting time stamps.", true, false);
        plain("search_path", "public", "Sets the schema search order for names that are not schema-qualified.");
        plain("extra_float_digits", "1", "Sets the number of digits displayed for floating-point values.");
        plain("statement_timeout", "0", "Sets the maximum allowed duration of any statement.");
        plain("lock_timeout", "0", "Sets the maximum allowed duration of any wait for a lock.");
        plain("idle_in_transaction_session_timeout", "0", "Sets the maximum allowed idle time between queries.");
        plain("default_transaction_isolation", "read committed", "Sets the transaction isolation level.");
        plain("transaction_isolation", "read committed", "Sets the current transaction's isolation level.");
        plain("default_transaction_read_only", "off", "Sets the default read-only status of new transactions.");
        plain("transaction_read_only", "off", "Sets the current transaction's read-only status.");
        plain("bytea_output", "hex", "Sets the output format for bytea.");
        plain("max_identifier_length", "63", "Shows the maximum identifier length.");
        plain("lc_messages", "C", "Sets the language in which messages are displayed.");
        plain("lc_monetary", "C", "Sets the locale for formatting monetary amounts.");
        plain("lc_numeric", "C", "Sets the locale for formatting numbers.");
        plain("lc_time", "C", "Sets the locale for formatting date and time values.");
        plain("synchronous_commit", "on", "Sets the current transaction's synchronization level.");
        plain("row_security", "on", "Enable row security.");
        plain("xmloption", "content", "Sets whether XML data in implicit parsing and serialization operations is "
                + "to be considered as documents or content fragments.");
    }

    private static void def(String name, String description, boolean reportable, boolean readOnly) {
        DEFS.put(name.toLowerCase(Locale.ROOT), new Def(name, description, reportable, readOnly));
    }

    private static void plain(String name, String value, String description) {
        DEFS.put(name.toLowerCase(Locale.ROOT), new Def(name, description, false, name.equals("max_identifier_length")));
        PLAIN_DEFAULTS.put(name.toLowerCase(Locale.ROOT), value);
    }

    private final PgConfig config;

    public FallbackSettings(PgConfig config) {
        this.config = config;
    }

    private String defaultValue(PgSession s, String lower) {
        ConnectContext ctx = s.context();
        switch (lower) {
            case "server_version":
                return config.serverVersion();
            case "server_encoding":
            case "client_encoding":
                return "UTF8";
            case "datestyle":
                return "ISO, MDY";
            case "intervalstyle":
                return "postgres";
            case "timezone":
                return ctx != null ? ctx.getSessionVariable().getTimeZone() : "UTC";
            case "integer_datetimes":
            case "standard_conforming_strings":
                return "on";
            case "is_superuser":
                return ctx != null && "root".equals(ctx.getQualifiedUser()) ? "on" : "off";
            case "session_authorization":
                return ctx != null && ctx.getQualifiedUser() != null ? ctx.getQualifiedUser() : "";
            case "application_name":
                return "";
            default:
                return PLAIN_DEFAULTS.getOrDefault(lower, "");
        }
    }

    @Override
    public Optional<String> get(PgSession session, String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (!DEFS.containsKey(lower)) {
            return Optional.empty();
        }
        String v = session.settingValues().get(lower);
        return Optional.of(v != null ? v : defaultValue(session, lower));
    }

    @Override
    public void set(PgSession session, String name, String value) throws PgSqlException {
        String lower = name.toLowerCase(Locale.ROOT);
        Def def = DEFS.get(lower);
        if (def == null) {
            throw new PgSqlException("42704", "unrecognized configuration parameter \"" + name + "\"");
        }
        if (def.readOnly()) {
            throw new PgSqlException("55P02", "parameter \"" + def.name() + "\" cannot be changed");
        }
        String stored = value;
        switch (lower) {
            case "client_encoding":
                String enc = value.toLowerCase(Locale.ROOT).replace("-", "");
                if (!enc.equals("utf8") && !enc.equals("unicode")) {
                    throw new PgSqlException("22023", "invalid value for parameter \"client_encoding\": \"" + value
                            + "\"; only UTF8 is supported");
                }
                stored = "UTF8";
                break;
            case "standard_conforming_strings":
                if (!value.equalsIgnoreCase("on") && !value.equalsIgnoreCase("true")) {
                    throw new PgSqlException("22023", "standard_conforming_strings cannot be turned off");
                }
                stored = "on";
                break;
            case "timezone":
                if (session.context() != null) {
                    CompatSessions.modifySystemVariable(session.context(), "time_zone", value);
                }
                break;
            case "statement_timeout":
                stored = value;
                applyStatementTimeout(session, value);
                break;
            default:
                break;
        }
        session.settingValues().put(lower, stored);
    }

    private static void applyStatementTimeout(PgSession session, String value) throws PgSqlException {
        long ms;
        try {
            ms = Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            throw new PgSqlException("22023", "invalid value for parameter \"statement_timeout\": \"" + value + "\"");
        }
        if (ms > 0 && session.context() != null) {
            long seconds = Math.max(1, (ms + 999) / 1000);
            CompatSessions.modifySystemVariable(session.context(), "query_timeout", Long.toString(seconds));
        }
    }

    @Override
    public void reset(PgSession session, String name) throws PgSqlException {
        if (name.equalsIgnoreCase("all")) {
            for (String key : new ArrayList<>(session.settingValues().keySet())) {
                reset(session, key);
            }
            return;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        Def def = DEFS.get(lower);
        if (def == null) {
            throw new PgSqlException("42704", "unrecognized configuration parameter \"" + name + "\"");
        }
        if (def.readOnly()) {
            throw new PgSqlException("55P02", "parameter \"" + def.name() + "\" cannot be changed");
        }
        if (lower.equals("timezone") && session.context() != null && session.settingValues().containsKey(lower)) {
            CompatSessions.modifySystemVariable(session.context(), "time_zone",
                    session.context().getSessionVariable().getTimeZone());
        }
        session.settingValues().remove(lower);
    }

    @Override
    public List<PgSetting> all(PgSession session) {
        List<PgSetting> out = new ArrayList<>();
        for (Def d : DEFS.values()) {
            out.add(new PgSetting(d.name(), get(session, d.name()).orElse(""), d.description(), d.reportable(),
                    d.readOnly()));
        }
        out.sort(Comparator.comparing(s -> s.name().toLowerCase(Locale.ROOT)));
        return out;
    }

    @Override
    public Map<String, String> reportable(PgSession session) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Def d : DEFS.values()) {
            if (d.reportable()) {
                out.put(d.name(), get(session, d.name()).orElse(""));
            }
        }
        return out;
    }
}
