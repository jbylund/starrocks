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
import com.starrocks.pg.api.PgSetting;
import com.starrocks.pg.api.PgSqlException;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

public class PgSettingsRegistryTest extends PgCatalogTestBase {
    private final PgSettingsRegistryImpl registry = new PgSettingsRegistryImpl();

    private static String state(PgSqlException e) {
        return e.sqlState();
    }

    @Test
    public void testDefaults() {
        TestSession s = rootSession();
        Assertions.assertEquals("18.4", registry.get(s, "server_version").get());
        Assertions.assertEquals("180004", registry.get(s, "server_version_num").get());
        Assertions.assertEquals("UTF8", registry.get(s, "CLIENT_ENCODING").get());
        Assertions.assertEquals("ISO, MDY", registry.get(s, "datestyle").get());
        Assertions.assertEquals("on", registry.get(s, "standard_conforming_strings").get());
        Assertions.assertEquals("\"$user\", public", registry.get(s, "search_path").get());
        Assertions.assertEquals("1", registry.get(s, "extra_float_digits").get());
        Assertions.assertEquals("63", registry.get(s, "max_identifier_length").get());
        Assertions.assertEquals("read committed", registry.get(s, "transaction_isolation").get());
        Assertions.assertEquals("0", registry.get(s, "statement_timeout").get());
        Assertions.assertEquals("on", registry.get(s, "is_superuser").get());
        Assertions.assertEquals("root", registry.get(s, "session_authorization").get());
        Assertions.assertTrue(registry.get(s, "no_such_setting").isEmpty());
    }

    @Test
    public void testMultiWordAliasesAndConnectTimeSettings() throws PgSqlException {
        TestSession s = rootSession();
        Assertions.assertEquals("read committed", registry.get(s, "transaction isolation level").get());
        Assertions.assertEquals("read committed", registry.get(s, "  Transaction   Isolation  Level ").get());
        Assertions.assertEquals(s.context().getSessionVariable().getTimeZone(), registry.get(s, "time zone").get());
        Assertions.assertEquals("root", registry.get(s, "session authorization").get());
        registry.set(s, "time zone", "UTC");
        Assertions.assertEquals("UTC", s.context().getSessionVariable().getTimeZone());
        // settings that drivers set on connect
        registry.set(s, "extra_float_digits", "3");
        registry.set(s, "DateStyle", "ISO");
        registry.set(s, "client_min_messages", "warning");
        registry.set(s, "default_transaction_read_only", "off");
        registry.set(s, "standard_conforming_strings", "on");
        registry.set(s, "application_name", "PostgreSQL JDBC Driver");
        registry.set(s, "client_encoding", "UTF8");
        Assertions.assertEquals("warning", registry.get(s, "client_min_messages").get());
        Assertions.assertEquals("PostgreSQL JDBC Driver", registry.get(s, "application_name").get());
    }

    @Test
    public void testSetStoresAndResets() throws Exception {
        TestSession s = rootSession();
        registry.set(s, "application_name", "psql");
        Assertions.assertEquals("psql", registry.get(s, "application_name").get());
        Assertions.assertEquals(Map.of("application_name", "psql"), s.settingValues());
        registry.set(s, "extra_float_digits", "3");
        Assertions.assertEquals("3", registry.get(s, "EXTRA_FLOAT_DIGITS").get());
        registry.reset(s, "application_name");
        Assertions.assertEquals("", registry.get(s, "application_name").get());
        registry.set(s, "extra_float_digits", "DEFAULT");
        Assertions.assertEquals("1", registry.get(s, "extra_float_digits").get());
        registry.set(s, "application_name", "x");
        registry.reset(s, "all");
        Assertions.assertTrue(s.settingValues().isEmpty());
    }

    @Test
    public void testUnknownReadOnlyAndInvalid() {
        TestSession s = rootSession();
        Assertions.assertEquals("42704", state(Assertions.assertThrows(PgSqlException.class,
                () -> registry.set(s, "no_such_setting", "1"))));
        Assertions.assertEquals("42704", state(Assertions.assertThrows(PgSqlException.class,
                () -> registry.reset(s, "no_such_setting"))));
        Assertions.assertEquals("55P02", state(Assertions.assertThrows(PgSqlException.class,
                () -> registry.set(s, "server_version", "15"))));
        Assertions.assertEquals("22023", state(Assertions.assertThrows(PgSqlException.class,
                () -> registry.set(s, "standard_conforming_strings", "off"))));
        Assertions.assertEquals("55P02", state(Assertions.assertThrows(PgSqlException.class,
                () -> registry.set(s, "max_identifier_length", "10"))));
        Assertions.assertEquals("22023", state(Assertions.assertThrows(PgSqlException.class,
                () -> registry.set(s, "client_encoding", "latin1"))));
        Assertions.assertEquals("22023", state(Assertions.assertThrows(PgSqlException.class,
                () -> registry.set(s, "DateStyle", "SQL, DMY"))));
        Assertions.assertEquals("22023", state(Assertions.assertThrows(PgSqlException.class,
                () -> registry.set(s, "extra_float_digits", "abc"))));
    }

    @Test
    public void testEncodingAndDateStyleAccepted() throws Exception {
        TestSession s = rootSession();
        registry.set(s, "client_encoding", "utf-8");
        Assertions.assertEquals("UTF8", registry.get(s, "client_encoding").get());
        registry.set(s, "DateStyle", "ISO, DMY");
        Assertions.assertEquals("ISO, MDY", registry.get(s, "DateStyle").get());
    }

    @Test
    public void testCustomDottedNames() throws Exception {
        TestSession s = rootSession();
        registry.set(s, "myapp.tenant", "acme");
        Assertions.assertEquals("acme", registry.get(s, "MyApp.Tenant").get());
        Assertions.assertTrue(registry.all(s).stream().anyMatch(x -> x.name().equals("myapp.tenant")));
        registry.reset(s, "myapp.tenant");
        Assertions.assertTrue(registry.get(s, "myapp.tenant").isEmpty());
    }

    @Test
    public void testTimeZoneWritesThroughToStarRocksVariable() throws Exception {
        TestSession s = rootSession();
        String before = s.context().getSessionVariable().getTimeZone();
        registry.set(s, "TimeZone", "America/New_York");
        Assertions.assertEquals("America/New_York", s.context().getSessionVariable().getTimeZone());
        Assertions.assertEquals("America/New_York", registry.get(s, "timezone").get());
        // a StarRocks-side change is visible through the registry: one source of truth
        s.context().getSessionVariable().setTimeZone("Asia/Tokyo");
        Assertions.assertEquals("Asia/Tokyo", registry.get(s, "TimeZone").get());
        registry.reset(s, "TimeZone");
        Assertions.assertEquals(before, s.context().getSessionVariable().getTimeZone());
        Assertions.assertEquals("22023", state(Assertions.assertThrows(PgSqlException.class,
                () -> registry.set(s, "TimeZone", "Not/AZone"))));
        Assertions.assertTrue(s.settingValues().isEmpty());
    }

    @Test
    public void testStatementTimeoutWritesThroughToQueryTimeout() throws Exception {
        TestSession s = rootSession();
        int before = s.context().getSessionVariable().getQueryTimeoutS();
        registry.set(s, "statement_timeout", "5000");
        Assertions.assertEquals(5, s.context().getSessionVariable().getQueryTimeoutS());
        Assertions.assertEquals("5s", registry.get(s, "statement_timeout").get());
        registry.set(s, "statement_timeout", "1500ms");
        Assertions.assertEquals(2, s.context().getSessionVariable().getQueryTimeoutS());
        registry.set(s, "statement_timeout", "2min");
        Assertions.assertEquals(120, s.context().getSessionVariable().getQueryTimeoutS());
        registry.set(s, "statement_timeout", "0");
        Assertions.assertEquals(PgSettingsRegistryImpl.DEFAULT_QUERY_TIMEOUT_S,
                s.context().getSessionVariable().getQueryTimeoutS());
        registry.set(s, "statement_timeout", "7s");
        registry.reset(s, "statement_timeout");
        Assertions.assertEquals(before, s.context().getSessionVariable().getQueryTimeoutS());
        Assertions.assertEquals("0", registry.get(s, "statement_timeout").get());
    }

    @Test
    public void testSearchPathSelectsFirstExistingDatabase() throws Exception {
        TestSession s = rootSession();
        registry.set(s, "search_path", "nonexistent, otherdb, pgdb");
        Assertions.assertEquals("otherdb", s.context().getDatabase());
        registry.set(s, "search_path", "\"$user\", public");
        Assertions.assertEquals("otherdb", s.context().getDatabase(), "public is an alias and keeps the database");
        Assertions.assertEquals("\"$user\", public", registry.get(s, "search_path").get());
    }

    @Test
    public void testReportableIsTheGucReportSet() {
        Map<String, String> r = registry.reportable(rootSession());
        Assertions.assertEquals(java.util.Set.of("server_version", "server_encoding", "client_encoding",
                "application_name", "default_transaction_read_only", "in_hot_standby", "is_superuser",
                "session_authorization", "DateStyle", "IntervalStyle", "TimeZone", "integer_datetimes",
                "standard_conforming_strings", "scram_iterations", "search_path"), r.keySet());
        Assertions.assertEquals("18.4", r.get("server_version"));
        Assertions.assertEquals("on", r.get("integer_datetimes"));
    }

    @Test
    public void testParameterStatusFollowsSet() throws Exception {
        TestSession s = rootSession();
        Map<String, String> before = registry.reportable(s);
        registry.set(s, "application_name", "dbt");
        Map<String, String> after = registry.reportable(s);
        Assertions.assertNotEquals(before.get("application_name"), after.get("application_name"));
        Assertions.assertEquals("dbt", after.get("application_name"));
    }

    @Test
    public void testAllAndPgSettingsAgree() throws Exception {
        TestSession s = rootSession();
        registry.set(s, "application_name", "agree");
        List<PgSetting> all = registry.all(s);
        List<Object[]> rows = rows("pg_settings", s);
        Assertions.assertEquals(all.size(), rows.size());
        for (PgSetting p : all) {
            boolean found = false;
            for (Object[] r : rows) {
                if (p.name().equals(get("pg_settings", r, "name"))) {
                    Assertions.assertEquals(p.value(), get("pg_settings", r, "setting"), p.name());
                    found = true;
                }
            }
            Assertions.assertTrue(found, p.name());
        }
        Assertions.assertEquals("session", get("pg_settings", rows.stream().filter(r -> "application_name"
                .equals(get("pg_settings", r, "name"))).findFirst().get(), "source"));
        // sorted by name
        List<String> names = all.stream().map(x -> x.name().toLowerCase()).toList();
        Assertions.assertEquals(names.stream().sorted().toList(), names);
    }

    @Test
    public void testReadOnlySessionGivesDefaultsAndRefusesWrites() {
        PgSession readOnly = PgSession.of(rootSession().context());
        Assertions.assertEquals("18.4", registry.get(readOnly, "server_version").get());
        Assertions.assertEquals("UTF8", registry.get(readOnly, "client_encoding").get());
        Assertions.assertEquals("25006", state(Assertions.assertThrows(PgSqlException.class,
                () -> registry.set(readOnly, "application_name", "x"))));
        Assertions.assertFalse(registry.all(readOnly).isEmpty());
    }
}
