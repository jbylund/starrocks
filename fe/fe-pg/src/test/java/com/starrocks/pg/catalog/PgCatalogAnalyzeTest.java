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

import com.starrocks.catalog.TableName;
import com.starrocks.pg.api.PgCatalogHints;
import com.starrocks.pg.api.PgServices;
import com.starrocks.pg.compat.CompatAnalyzer;
import com.starrocks.sql.StatementPlanner;
import com.starrocks.sql.analyzer.Field;
import com.starrocks.sql.ast.QualifiedName;
import com.starrocks.sql.ast.QueryStatement;
import com.starrocks.sql.ast.Relation;
import com.starrocks.sql.ast.SelectList;
import com.starrocks.sql.ast.SelectListItem;
import com.starrocks.sql.ast.SelectRelation;
import com.starrocks.sql.ast.SubqueryRelation;
import com.starrocks.thrift.TExplainLevel;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class PgCatalogAnalyzeTest extends PgCatalogTestBase {
    /** Analyzes {@code SELECT * FROM (<relation>) t} through the stock analyzer and returns the output fields. */
    private static List<Field> analyze(Relation relation, TestSession s) {
        SubqueryRelation sub = new SubqueryRelation(new QueryStatement((com.starrocks.sql.ast.QueryRelation) relation));
        sub.setAlias(new TableName(null, "t"));
        SelectRelation select = new SelectRelation(new SelectList(List.of(new SelectListItem((TableName) null)), false),
                sub, null, null, null);
        QueryStatement stmt = new QueryStatement(select);
        CompatAnalyzer.analyze(stmt, s.context());
        return select.getScope().getRelationFields().getAllFields();
    }

    private static QueryStatement wrap(Relation relation) {
        SubqueryRelation sub = new SubqueryRelation(new QueryStatement((com.starrocks.sql.ast.QueryRelation) relation));
        sub.setAlias(new TableName(null, "t"));
        SelectRelation select = new SelectRelation(new SelectList(List.of(new SelectListItem((TableName) null)), false),
                sub, null, null, null);
        return new QueryStatement(select);
    }

    @Test
    public void testEveryRelationPlansInTheStockOptimizer() {
        TestSession s = rootSession();
        List<RelSpec> all = new ArrayList<>(PgRelations.allCatalogRelations());
        all.addAll(PgRelations.allInformationSchemaRelations());
        for (RelSpec spec : all) {
            QualifiedName name = QualifiedName.of(spec.schema, spec.name);
            Relation rel = PgServices.catalog().get().resolveRelation(name, s, PgCatalogHints.empty()).orElseThrow();
            QueryStatement stmt = wrap(rel);
            CompatAnalyzer.analyze(stmt, s.context());
            String plan = StatementPlanner.plan(stmt, s.context()).getExplainString(TExplainLevel.NORMAL);
            Assertions.assertFalse(plan.isEmpty(), spec.name);
        }
    }

    private static void check(RelSpec spec, QualifiedName name, TestSession s, PgCatalogHints hints) {
        Relation rel = PgServices.catalog().get().resolveRelation(name, s, hints).orElseThrow();
        List<Field> fields = analyze(rel, s);
        Assertions.assertEquals(spec.cols.size(), fields.size(), name.toString());
        for (int i = 0; i < fields.size(); i++) {
            Assertions.assertEquals(spec.cols.get(i).name(), fields.get(i).getName(), name.toString());
            Assertions.assertEquals(spec.cols.get(i).type(), fields.get(i).getType(),
                    name + "." + spec.cols.get(i).name());
        }
    }

    @Test
    public void testEveryRelationAnalyzesWithItsDeclaredTypes() {
        TestSession s = rootSession();
        for (RelSpec spec : PgRelations.allCatalogRelations()) {
            check(spec, QualifiedName.of("pg_catalog", spec.name), s, PgCatalogHints.empty());
        }
        for (RelSpec spec : PgRelations.allInformationSchemaRelations()) {
            check(spec, QualifiedName.of("information_schema", spec.name), s, PgCatalogHints.empty());
        }
    }

    @Test
    public void testEmptyResultStillHasTypes() {
        TestSession s = rootSession();
        check(PgRelations.catalogRelation("pg_class"), QualifiedName.of("pg_class"), s,
                PgCatalogHints.of(Map.of("relname", "nosuchtable")));
        check(PgRelations.catalogRelation("pg_inherits"), QualifiedName.of("pg_inherits"), s,
                PgCatalogHints.empty());
    }

    @Test
    public void testColumnTypesFollowPostgres14() {
        Map<String, String> expected = new HashMap<>();
        expected.put("pg_class.oid", "oid");
        expected.put("pg_class.relname", "name");
        expected.put("pg_class.relkind", "char");
        expected.put("pg_class.relnatts", "int2");
        expected.put("pg_class.relhasindex", "bool");
        expected.put("pg_class.reltuples", "float4");
        expected.put("pg_class.relacl", "aclitem[]");
        expected.put("pg_attribute.attnum", "int2");
        expected.put("pg_attribute.atttypmod", "int4");
        expected.put("pg_attribute.attnotnull", "bool");
        expected.put("pg_type.typlen", "int2");
        expected.put("pg_type.typinput", "regproc");
        expected.put("pg_constraint.conkey", "int2[]");
        expected.put("pg_index.indkey", "int2vector");
        expected.put("pg_index.indclass", "oidvector");
        expected.put("pg_proc.proargtypes", "oidvector");
        expected.put("pg_description.description", "text");
        expected.put("pg_settings.setting", "text");
        expected.put("pg_database.datname", "name");
        expected.put("pg_roles.rolvaliduntil", "timestamptz");
        for (Map.Entry<String, String> e : expected.entrySet()) {
            String[] p = e.getKey().split("\\.");
            RelSpec spec = PgRelations.catalogRelation(p[0]);
            Assertions.assertEquals(e.getValue(), spec.cols.get(spec.index.get(p[1])).pgType(), e.getKey());
        }
    }

    /** Every relation and column the recorded client corpus reads exists, so a client query does not fail to bind. */
    @Test
    public void testCorpusRankingIsCovered() throws Exception {
        List<String> lines = new ArrayList<>();
        try (InputStream in = getClass().getResourceAsStream("/pg-corpus/ranking.md");
                BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                lines.add(line);
            }
        }
        Pattern heading = Pattern.compile("^### `([a-z_]+)`$");
        Pattern row = Pattern.compile("^\\| `([a-z_0-9]+)` \\|.*");
        String relation = null;
        int checked = 0;
        for (String line : lines) {
            if (line.startsWith("## ") && !line.startsWith("## Columns by relation")) {
                relation = null;
            }
            Matcher h = heading.matcher(line);
            if (h.matches()) {
                relation = h.group(1);
                Assertions.assertNotNull(PgRelations.catalogRelation(relation), "relation " + relation);
                continue;
            }
            Matcher m = row.matcher(line);
            if (relation != null && m.matches()) {
                Assertions.assertTrue(PgRelations.catalogRelation(relation).index.containsKey(m.group(1)),
                        relation + "." + m.group(1));
                checked++;
            }
        }
        Assertions.assertTrue(checked > 150, "columns checked: " + checked);
    }
}
