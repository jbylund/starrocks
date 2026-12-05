#!/usr/bin/env bash
# Licensed to the Apache Software Foundation (ASF) under one
# or more contributor license agreements.  See the NOTICE file
# distributed with this work for additional information
# regarding copyright ownership.  The ASF licenses this file
# to you under the Apache License, Version 2.0 (the
# "License"); you may not use this file except in compliance
# with the License.  You may obtain a copy of the License at
#
#   http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing,
# software distributed under the License is distributed on an
# "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
# KIND, either express or implied.  See the License for the
# specific language governing permissions and limitations
# under the License.

# Builds the libpg_query JNI library for the fe-pg PG dialect and copies it to
# src/main/resources/native/<platform>/.
#
#   native/build.sh linux-aarch64    # in quay.io/pypa/manylinux2014_aarch64 (glibc 2.17 floor); needs docker
#   native/build.sh linux-x86_64     # in quay.io/pypa/manylinux2014_x86_64; emulated on arm64 hosts, slow
#   native/build.sh macos-aarch64    # on an Apple silicon host with clang
#   native/build.sh all              # the three above
#
# The libraries are checked in. Rebuild them only when LIBPG_QUERY_TAG or pgquery_jni.c changes, and record the
# new size and checksums in handbook/plans/active/2026-12-03-fe-pg/ws3-pg-dialect.md.
#
# include/jni.h is the OpenJDK header (GPLv2 with Classpath exception), vendored so the build needs no JDK.
set -euo pipefail

LIBPG_QUERY_TAG=18.1.0
LIBPG_QUERY_REPO=https://github.com/pganalyze/libpg_query.git

HERE="$(cd "$(dirname "$0")" && pwd)"
RES="$HERE/../src/main/resources/native"
WORK="${PGQ_WORK_DIR:-$HERE/build}"

# Runs inside the build environment: clone, build the static library, link and strip the JNI library.
# $1 = platform dir name, $2 = jni_md.h directory, $3 = output file name
build_here() {
    local platform="$1" mdinc="$2" out="$3"
    local src="$WORK/libpg_query-$platform"
    if [ ! -d "$src/.git" ]; then
        git clone --depth 1 --branch "$LIBPG_QUERY_TAG" "$LIBPG_QUERY_REPO" "$src"
    fi
    make -C "$src" -j"$(getconf _NPROCESSORS_ONLN)" build
    local obj="$WORK/$platform"
    mkdir -p "$obj"
    case "$platform" in
        macos-*)
            clang -O2 -fPIC -shared -I"$src" -I"$HERE/include" -I"$mdinc" \
                -o "$obj/$out" "$HERE/pgquery_jni.c" "$src/libpg_query.a" -lpthread
            strip -x "$obj/$out"
            ;;
        *)
            gcc -O2 -fPIC -shared -I"$src" -I"$HERE/include" -I"$mdinc" \
                -o "$obj/$out" "$HERE/pgquery_jni.c" -Wl,--whole-archive "$src/libpg_query.a" \
                -Wl,--no-whole-archive -lpthread
            strip --strip-unneeded "$obj/$out"
            ;;
    esac
    mkdir -p "$RES/$platform"
    cp "$obj/$out" "$RES/$platform/$out"
    ls -l "$RES/$platform/$out"
}

linux_in_docker() {
    local arch="$1" docker_platform="$2"
    docker run --rm --platform "$docker_platform" \
        -v "$HERE/..:/work" -w /work/native \
        -e PGQ_WORK_DIR=/tmp/pgq-build \
        "quay.io/pypa/manylinux2014_$arch" \
        ./build.sh --inside "linux-$arch"
}

case "${1:-}" in
    --inside)
        # inside the manylinux container
        build_here "$2" "$HERE/include/linux" libpgquery_jni.so
        ;;
    linux-aarch64) linux_in_docker aarch64 linux/arm64 ;;
    linux-x86_64) linux_in_docker x86_64 linux/amd64 ;;
    macos-aarch64) build_here macos-aarch64 "$HERE/include/darwin" libpgquery_jni.dylib ;;
    all)
        "$0" linux-aarch64
        "$0" linux-x86_64
        "$0" macos-aarch64
        ;;
    *)
        echo "usage: $0 {linux-aarch64|linux-x86_64|macos-aarch64|all}" >&2
        exit 2
        ;;
esac
