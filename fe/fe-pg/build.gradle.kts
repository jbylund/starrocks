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

plugins {
    java
    checkstyle
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

group = "com.starrocks"

dependencies {
    implementation(project(":fe-core"))
    implementation(project(":fe-type"))
    implementation(project(":fe-parser"))
    implementation(project(":fe-spi"))
    implementation(project(":fe-utils"))

    implementation("com.google.guava:guava")

    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("com.github.hazendaz.jmockit:jmockit")
    testImplementation("org.mockito:mockito-core")
    testImplementation("com.tngtech.archunit:archunit-junit5:1.4.1")
}

tasks.withType<Test> {
    jvmArgs(
        "-javaagent:${repositories.mavenLocal().url.path}/com/github/hazendaz/jmockit/jmockit/1.49.4/jmockit-1.49.4.jar",
        "--add-opens", "java.base/java.lang=ALL-UNNAMED",
        "--add-opens", "java.base/java.lang.reflect=ALL-UNNAMED",
        "--add-opens", "java.base/java.io=ALL-UNNAMED",
        "--add-opens", "java.base/java.util=ALL-UNNAMED",
        "--add-opens", "java.base/java.util.concurrent=ALL-UNNAMED",
    )
    forkEvery = 1
}

tasks.withType<JavaCompile> {
    options.encoding = "UTF-8"
}

tasks.named<JavaCompile>("compileJava") {
    dependsOn("checkstyleMain")
}

tasks.named<JavaCompile>("compileTestJava") {
    dependsOn("checkstyleTest")
}

checkstyle {
    toolVersion = project.ext["puppycrawl.version"].toString()
    configFile = rootProject.file("checkstyle.xml")
}
