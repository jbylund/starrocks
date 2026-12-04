"""Endpoints for the test cluster. Every value can be overridden with an environment variable."""
import os
from dataclasses import dataclass


def _env(name, default):
    return os.environ.get(name, default)


@dataclass(frozen=True)
class Endpoint:
    host: str
    port: int
    user: str
    password: str
    dbname: str


def mysql_loader():
    """The leader's MySQL port. Used for DDL and loading, which the PG port does not offer before M4."""
    return Endpoint(_env("FEPG_LOADER_HOST", "127.0.0.1"), int(_env("FEPG_LOADER_PORT", "56510")),
                    _env("FEPG_MYSQL_USER", "root"), _env("FEPG_MYSQL_PASSWORD", ""), "")


def mysql_query():
    """The MySQL port of the PG-serving observer (same FE as the PG port)."""
    return Endpoint(_env("FEPG_MYSQL_HOST", "127.0.0.1"), int(_env("FEPG_MYSQL_PORT", "56514")),
                    _env("FEPG_MYSQL_USER", "root"), _env("FEPG_MYSQL_PASSWORD", ""), "")


def fepg():
    """The PG port of the observer."""
    return Endpoint(_env("FEPG_PG_HOST", "127.0.0.1"), int(_env("FEPG_PG_PORT", "56532")),
                    _env("FEPG_PG_USER", "root"), _env("FEPG_PG_PASSWORD", ""),
                    _env("FEPG_PG_DBNAME", "default_catalog"))


def reference_pg():
    """The stock postgres:14 container."""
    return Endpoint(_env("FEPG_REF_HOST", "127.0.0.1"), int(_env("FEPG_REF_PORT", "56501")),
                    _env("FEPG_REF_USER", "postgres"), _env("FEPG_REF_PASSWORD", "fepg"),
                    _env("FEPG_REF_DBNAME", "postgres"))


def pg_dsn(ep: Endpoint, **extra):
    parts = [f"host={ep.host}", f"port={ep.port}", f"user={ep.user}", f"dbname={ep.dbname}"]
    if ep.password:
        parts.append(f"password={ep.password}")
    parts += [f"{k}={v}" for k, v in extra.items()]
    return " ".join(parts)


def connect_mysql(ep: Endpoint, autocommit=True):
    import pymysql
    return pymysql.connect(host=ep.host, port=ep.port, user=ep.user, password=ep.password,
                           database=ep.dbname or None, autocommit=autocommit, connect_timeout=15, read_timeout=120)


def connect_pg(ep: Endpoint, autocommit=True, **extra):
    import psycopg
    return psycopg.connect(pg_dsn(ep, connect_timeout=15, **extra), autocommit=autocommit)
