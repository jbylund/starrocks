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
    sourceSets {
        main {
            java {
                srcDir("src/main/java")
                srcDir("build/generated-sources/protobuf/java")
            }
        }
    }
}

group = "com.starrocks"

// The catalog tests reuse fe-core's test frame (UtFrameUtils, StarRocksAssert): the Maven build gets it from
// fe-core's test-jar.
evaluationDependsOn(":fe-core")
val feCoreTest = project(":fe-core").the<SourceSetContainer>()["test"]

dependencies {
    implementation(project(":fe-core"))
    implementation(project(":fe-type"))
    implementation(project(":fe-parser"))
    implementation(project(":fe-spi"))
    implementation(project(":fe-utils"))

    implementation("com.google.guava:guava")
    implementation("com.google.protobuf:protobuf-java")
    // fe-core brings these in transitively for Maven; Gradle implementation deps are not transitive.
    implementation("org.apache.logging.log4j:log4j-api")
    implementation("org.jboss.xnio:xnio-nio")

    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("com.github.hazendaz.jmockit:jmockit")
    testImplementation("org.mockito:mockito-core:5.23.0")
    testImplementation(feCoreTest.output)
    testImplementation(files(feCoreTest.compileClasspath))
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

// protoc -> Java for libpg_query's pg_query.proto, the counterpart of the protobuf-maven-plugin execution in
// pom.xml. Same setup as fe-core: protoc is the Maven artifact pinned to the protobuf-java runtime version.
val protocArtifact = configurations.create("protocArtifact")
dependencies {
    protocArtifact("com.google.protobuf:protoc:${project.ext["protobuf-java.version"]}:${protocClassifier()}@exe")
}

// The artifact classifier of the protoc binary for this machine, as os-maven-plugin derives
// ${os.detected.classifier} for the Maven build.
fun protocClassifier(): String {
    val osName = System.getProperty("os.name").lowercase()
    val os = when {
        osName.startsWith("linux") -> "linux"
        osName.startsWith("mac") -> "osx"
        osName.startsWith("windows") -> "windows"
        else -> throw GradleException("no protoc binary is published for OS '$osName'")
    }
    val archName = System.getProperty("os.arch").lowercase()
    val arch = when (archName) {
        "amd64", "x86_64" -> "x86_64"
        "aarch64", "arm64" -> "aarch_64"
        else -> throw GradleException("no protoc binary is published for CPU architecture '$archName'")
    }
    return "$os-$arch"
}

tasks.register<Task>("generateProtobufSources") {
    description = "Generates Java source files from src/main/proto"
    group = "build"
    val protoRoot = file("src/main/proto")
    val outputDir = layout.buildDirectory.get().dir("generated-sources/protobuf/java").asFile
    val protoFiles = fileTree(protoRoot) { include("**/*.proto") }
    inputs.files(protoFiles)
    inputs.files(protocArtifact)
    outputs.dir(outputDir)
    doFirst {
        // Regenerate from scratch so that a deleted .proto leaves no stale Java behind.
        delete(outputDir)
        mkdir(outputDir)
        val protoc = protocArtifact.singleFile
        protoc.setExecutable(true)
        val args = mutableListOf(protoc.absolutePath, "--java_out=${outputDir.absolutePath}", "-I", protoRoot.absolutePath)
        protoFiles.files.sorted().forEach { args += it.absolutePath }
        project.exec {
            commandLine(args)
        }
    }
}

tasks.named<JavaCompile>("compileJava") {
    dependsOn("checkstyleMain", "generateProtobufSources")
}

tasks.named<JavaCompile>("compileTestJava") {
    dependsOn("checkstyleTest")
}

checkstyle {
    toolVersion = project.ext["puppycrawl.version"].toString()
    configFile = rootProject.file("checkstyle.xml")
}

// Same as fe-core: skip generated sources, and give Checkstyle no classpath so that it does not depend on the
// compiled classes (compileJava depends on checkstyleMain).
tasks.withType<Checkstyle>().configureEach {
    setSource(source.filter { !it.path.contains("/generated-sources/") })
    classpath = files()
}
