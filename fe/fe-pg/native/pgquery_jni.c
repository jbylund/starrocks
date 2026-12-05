/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

/*
 * JNI wrapper for libpg_query (tag 18.1.0) used by the fe-pg PG dialect.
 *
 * The input path is deliberately narrow: UTF-8 bytes in, protobuf bytes out, no callbacks into Java.
 * A PG parse error becomes a com.starrocks.pg.sql.parse.PgQueryException(message, cursorPos).
 */
#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include "pg_query.h"

static void throw_error(JNIEnv *env, const char *msg, int cursor) {
  jclass c = (*env)->FindClass(env, "com/starrocks/pg/sql/parse/PgQueryException");
  if (c == NULL) {
    return; /* NoClassDefFoundError is already pending */
  }
  jmethodID m = (*env)->GetMethodID(env, c, "<init>", "(Ljava/lang/String;I)V");
  if (m == NULL) {
    return;
  }
  jstring s = (*env)->NewStringUTF(env, msg == NULL ? "" : msg);
  if (s == NULL) {
    return;
  }
  jobject ex = (*env)->NewObject(env, c, m, s, (jint) cursor);
  if (ex != NULL) {
    (*env)->Throw(env, (jthrowable) ex);
  }
}

/* Parses the UTF-8 statement text and returns the serialized pg_query.ParseResult. */
JNIEXPORT jbyteArray JNICALL
Java_com_starrocks_pg_sql_parse_PgQueryNative_parseProtobuf(JNIEnv *env, jclass cls, jbyteArray sql) {
  jsize n = (*env)->GetArrayLength(env, sql);
  char *q = malloc((size_t) n + 1);
  if (q == NULL) {
    throw_error(env, "out of memory", 0);
    return NULL;
  }
  (*env)->GetByteArrayRegion(env, sql, 0, n, (jbyte *) q);
  q[n] = 0;
  PgQueryProtobufParseResult r = pg_query_parse_protobuf(q);
  free(q);
  if (r.error) {
    throw_error(env, r.error->message, r.error->cursorpos);
    pg_query_free_protobuf_parse_result(r);
    return NULL;
  }
  jbyteArray out = (*env)->NewByteArray(env, (jsize) r.parse_tree.len);
  if (out != NULL) {
    (*env)->SetByteArrayRegion(env, out, 0, (jsize) r.parse_tree.len, (jbyte *) r.parse_tree.data);
  }
  pg_query_free_protobuf_parse_result(r);
  return out;
}

/* Scans the UTF-8 statement text and returns the serialized pg_query.ScanResult (tokens with byte offsets). */
JNIEXPORT jbyteArray JNICALL
Java_com_starrocks_pg_sql_parse_PgQueryNative_scanProtobuf(JNIEnv *env, jclass cls, jbyteArray sql) {
  jsize n = (*env)->GetArrayLength(env, sql);
  char *q = malloc((size_t) n + 1);
  if (q == NULL) {
    throw_error(env, "out of memory", 0);
    return NULL;
  }
  (*env)->GetByteArrayRegion(env, sql, 0, n, (jbyte *) q);
  q[n] = 0;
  PgQueryScanResult r = pg_query_scan(q);
  free(q);
  if (r.error) {
    throw_error(env, r.error->message, r.error->cursorpos);
    pg_query_free_scan_result(r);
    return NULL;
  }
  jbyteArray out = (*env)->NewByteArray(env, (jsize) r.pbuf.len);
  if (out != NULL) {
    (*env)->SetByteArrayRegion(env, out, 0, (jsize) r.pbuf.len, (jbyte *) r.pbuf.data);
  }
  pg_query_free_scan_result(r);
  return out;
}
