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

package com.starrocks.pg.arch;

import com.starrocks.pg.sql.PgDialectParser;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.base.DescribedPredicate.not;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.equivalentTo;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * The fe-pg compat import rule: outside {@code api}, {@code compat} and {@code wire.adapter}, fe-pg code must not
 * depend on the fe-core runtime packages. {@code ConnectContext} and {@code SessionVariable} are allowed anywhere.
 * AST, type, parser and catalog data classes are not banned.
 */
public class CompatImportRuleTest {
    private static final String[] BANNED = {
            "com.starrocks.qe..",
            "com.starrocks.server..",
            "com.starrocks.authentication..",
            "com.starrocks.authorization..",
            "com.starrocks.mysql..",
            "com.starrocks.metric.."
    };

    static ArchRule rule() {
        return noClasses()
                .that().resideInAPackage("com.starrocks.pg..")
                .and().resideOutsideOfPackages("com.starrocks.pg.api..", "com.starrocks.pg.compat..",
                        "com.starrocks.pg.wire.adapter..")
                .should().dependOnClassesThat(resideInAnyPackage(BANNED)
                        .and(not(equivalentTo(com.starrocks.qe.ConnectContext.class)))
                        .and(not(equivalentTo(com.starrocks.qe.SessionVariable.class))))
                .because("fe-pg reaches fe-core runtime services only through com.starrocks.pg.compat");
    }

    private static JavaClasses fePgClasses() {
        return new ClassFileImporter()
                .withImportOption(new ImportOption.DoNotIncludeTests())
                .importPackages("com.starrocks.pg");
    }

    @Test
    public void fePgCodeUsesCoreServicesOnlyThroughCompat() {
        JavaClasses classes = fePgClasses();
        // Guard against an empty import, which would make the rule pass for nothing.
        org.junit.jupiter.api.Assertions.assertTrue(classes.size() > 10, "imported " + classes.size() + " classes");
        rule().check(classes);
    }

    @Test
    public void ruleFailsOnAnOffendingClass() {
        JavaClasses classes = new ClassFileImporter().importClasses(Offender.class);
        org.junit.jupiter.api.Assertions.assertThrows(AssertionError.class, () -> rule().check(classes));
    }

    @Test
    public void ruleAllowsSessionVariableOutsideCompat() {
        // PgDialectParser is outside the exempt packages and imports SessionVariable, which is allowed anywhere.
        rule().check(new ClassFileImporter().importClasses(PgDialectParser.class));
    }
}
