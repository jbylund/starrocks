#!/usr/bin/env python
# -- coding: utf-8 --
###########################################################################
# Copyright 2021-present StarRocks, Inc. All rights reserved.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     https://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
###########################################################################
"""
pg_lib.py

PostgreSQL wire-protocol connection class for the SQL tester (fe-pg WS5). It has the same interface as
MysqlLib, so the tester can run the dual-dialect cases through the PG port of an fe-pg node. It is not wired in
by editing sr_sql_lib.py; test/fe-pg/sqltester/run_pg.py substitutes it for MysqlLib at start-up.

Differences from the MySQL path, normalized so recorded R files (recorded on the MySQL port) still match:
  * booleans come back as 1/0, as the MySQL port reports them
  * psycopg errors are re-raised as pymysql errors, because the tester only catches pymysql.Error
  * `USE <db>` is sent as `SET search_path TO <db>` (disable with FEPG_USE_AS_SEARCH_PATH=0)
"""
import os
import re

import psycopg
import pymysql
from dbutils.pooled_db import PooledDB

from cup import log

from lib import close_conn
from lib.connection_base_lib import BaseConnectionLib, SQLRawResult

_USE_RE = re.compile(r"^\s*use\s+`?([\w$]+)`?\s*;?\s*$", re.IGNORECASE)
_MYSQL_ERR_FOR_PG = {
    "42601": 1064,  # syntax_error
    "42P01": 1146,  # undefined_table
    "42703": 1054,  # undefined_column
}


def _dbname():
    return os.environ.get("FEPG_PG_DBNAME", "default_catalog")


class PgLib(BaseConnectionLib):
    """PgLib class: psycopg 3 over the PostgreSQL wire protocol."""

    def __init__(self, conn=""):
        self.connector = conn

    def connect(self, query_dict):
        self.connector = psycopg.connect(
            host=query_dict["host"],
            port=int(query_dict["port"]),
            user=query_dict["user"],
            password=query_dict.get("password") or None,
            dbname=query_dict.get("database") or _dbname(),
            sslmode=os.environ.get("FEPG_PG_SSLMODE", "disable"),
            autocommit=True,
        )

    def close(self):
        if self.connector != "":
            close_conn(self.connector, "PostgreSQL")
            self.connector = ""

    @staticmethod
    def _normalize(value):
        if isinstance(value, bool):
            return 1 if value else 0
        if isinstance(value, bytes):
            try:
                return value.decode()
            except UnicodeDecodeError:
                log.info("decode sql result by utf-8 error, try str")
                return str(value)
        return value

    def execute(self, sql) -> SQLRawResult:
        m = _USE_RE.match(sql)
        if m and os.environ.get("FEPG_USE_AS_SEARCH_PATH", "1") == "1":
            sql = f"SET search_path TO {m.group(1)}"
        try:
            with self.connector.cursor() as cursor:
                cursor.execute(sql)
                desc = None
                result = None
                if cursor.description is not None:
                    desc = tuple((c.name, c.type_code, None, None, None, None, None) for c in cursor.description)
                    result = tuple(tuple(self._normalize(v) for v in row) for row in cursor.fetchall())
                return SQLRawResult(status=True, result=result, msg=cursor.statusmessage or "", desc=desc)
        except psycopg.Error as e:
            # The tester catches only pymysql.Error. Keep the SQLSTATE in the message.
            code = _MYSQL_ERR_FOR_PG.get(getattr(e, "sqlstate", None), 1105)
            raise pymysql.err.OperationalError(code, f"{getattr(e, 'sqlstate', '')} {e}".strip()) from e

    def wrapper(self, conn):
        return PgLib(conn)

    def create_pool(self, host: str, mysql_port: int, arrow_port: int, user: str, password: str) -> PooledDB:
        # mysql_port carries the port of the PG listener when this class replaces MysqlLib.
        return PooledDB(
            creator=psycopg,
            mincached=3,
            blocking=True,
            host=host,
            port=mysql_port,
            user=user,
            password=password or None,
            dbname=_dbname(),
            sslmode=os.environ.get("FEPG_PG_SSLMODE", "disable"),
            autocommit=True,
        )
