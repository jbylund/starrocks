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

package com.starrocks.pg.sql.parse;

import com.google.protobuf.CodedInputStream;
import com.google.protobuf.InvalidProtocolBufferException;
import com.starrocks.pg.sql.proto.PgQuery;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;

/**
 * JNI binding for libpg_query (tag 18.1.0). The library is packaged in the jar under
 * {@code native/<os>-<arch>/}; it is extracted to a temporary file and loaded on first use, not at FE startup.
 *
 * <p>If loading fails, the failure is logged once and {@link #isAvailable()} stays false: the FE keeps serving
 * MySQL, and parsing with the postgres dialect raises {@code [pg:58000]}. The system property {@code pgq.lib}
 * loads a library from an explicit path instead.
 *
 * <p>The native input path is narrow on purpose: UTF-8 bytes in, protobuf bytes out, no callbacks.
 */
public final class PgQueryNative {
    public static final String LIB_OVERRIDE_PROPERTY = "pgq.lib";

    private static final Logger LOG = LogManager.getLogger(PgQueryNative.class);

    /**
     * protobuf-java stops decoding at nesting depth 100 by default, which a 200-way UNION ALL exceeds. Decoding is
     * recursive on the Java stack, so the limit stays well below what a default thread stack can take.
     */
    private static final int RECURSION_LIMIT = 1000;

    private static boolean attempted;
    private static Throwable failure;

    private PgQueryNative() {
    }

    private static native byte[] parseProtobuf(byte[] sql);

    private static native byte[] scanProtobuf(byte[] sql);

    /** Loads the native library once; returns whether it is usable. */
    public static synchronized boolean isAvailable() {
        if (!attempted) {
            attempted = true;
            try {
                load();
                // self test: also proves the exception path of the JNI wrapper links
                parse("select 1".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                LOG.info("libpg_query loaded for platform {}", platform());
            } catch (Throwable t) {
                failure = t;
                LOG.error("libpg_query could not be loaded for platform {}: the postgres SQL dialect is disabled",
                        platform(), t);
            }
        }
        return failure == null;
    }

    /** Why the library did not load, or null. */
    public static synchronized Throwable loadFailure() {
        isAvailable();
        return failure;
    }

    /** The directory name under {@code native/} for this JVM, for example {@code linux-aarch64}. */
    public static String platform() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        String osName = os.contains("linux") ? "linux" : os.contains("mac") ? "macos" : os.replace(' ', '_');
        String archName = (arch.equals("aarch64") || arch.equals("arm64")) ? "aarch64"
                : (arch.equals("amd64") || arch.equals("x86_64")) ? "x86_64" : arch;
        return osName + "-" + archName;
    }

    private static void load() throws IOException {
        String override = System.getProperty(LIB_OVERRIDE_PROPERTY);
        if (override != null && !override.isEmpty()) {
            System.load(Path.of(override).toAbsolutePath().toString());
            return;
        }
        String platform = platform();
        String fileName = platform.startsWith("macos") ? "libpgquery_jni.dylib" : "libpgquery_jni.so";
        String resource = "/native/" + platform + "/" + fileName;
        Path dir = Files.createTempDirectory("fe-pg-native");
        Path lib = dir.resolve(fileName);
        try (InputStream in = PgQueryNative.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new UnsatisfiedLinkError("no libpg_query build for platform " + platform
                        + " (missing resource " + resource + ")");
            }
            Files.copy(in, lib, StandardCopyOption.REPLACE_EXISTING);
        }
        lib.toFile().deleteOnExit();
        dir.toFile().deleteOnExit();
        System.load(lib.toAbsolutePath().toString());
    }

    /**
     * Parses PG SQL (UTF-8) into libpg_query's protobuf tree.
     *
     * @throws PgQueryException on a syntax error, with PG's own message and position
     * @throws InvalidProtocolBufferException when the tree is nested deeper than the decoder allows
     */
    public static PgQuery.ParseResult parse(byte[] utf8Sql) throws InvalidProtocolBufferException {
        requireLoaded();
        byte[] tree = parseProtobuf(utf8Sql);
        CodedInputStream in = CodedInputStream.newInstance(tree);
        in.setRecursionLimit(RECURSION_LIMIT);
        try {
            return PgQuery.ParseResult.parseFrom(in);
        } catch (InvalidProtocolBufferException e) {
            throw e;
        } catch (java.io.IOException e) {
            throw new InvalidProtocolBufferException(e);
        }
    }

    private static void requireLoaded() {
        if (!isAvailable()) {
            throw new IllegalStateException("libpg_query is not loaded: " + loadFailure());
        }
    }

    /** Scans PG SQL (UTF-8) into tokens with byte offsets. */
    public static PgQuery.ScanResult scan(byte[] utf8Sql) throws InvalidProtocolBufferException {
        requireLoaded();
        byte[] tokens = scanProtobuf(utf8Sql);
        CodedInputStream in = CodedInputStream.newInstance(tokens);
        in.setRecursionLimit(RECURSION_LIMIT);
        try {
            return PgQuery.ScanResult.parseFrom(in);
        } catch (InvalidProtocolBufferException e) {
            throw e;
        } catch (java.io.IOException e) {
            throw new InvalidProtocolBufferException(e);
        }
    }
}
