"""Record SQLAlchemy 2.x (postgresql dialect) with the psycopg (3) or psycopg2 driver.
Usage: sqlalchemy_run.py psycopg|psycopg2"""
import os, sys
import sqlalchemy as sa
from sqlalchemy import inspect, text, select, MetaData, Table
from sqlalchemy.orm import Session, DeclarativeBase, Mapped, mapped_column

driver = sys.argv[1]
URL = "postgresql+%s://postgres:fepg@localhost:%s/sr" % (driver, os.environ.get("PG_PORT", "56401"))
engine = sa.create_engine(URL)

def mark(conn, s):
    conn.execute(text("SELECT 'fepg-mark:sqlalchemy-%s %s'" % (driver, s)))

with engine.connect() as conn:
    mark(conn, "engine connect (dialect initialize)")
    insp = inspect(conn)
    mark(conn, "get_schema_names")
    insp.get_schema_names()
    for schema in (None, "sales"):
        label = schema or "default schema"
        mark(conn, "get_table_names (%s)" % label)
        insp.get_table_names(schema=schema)
        mark(conn, "get_view_names (%s)" % label)
        insp.get_view_names(schema=schema)
        mark(conn, "get_materialized_view_names (%s)" % label)
        insp.get_materialized_view_names(schema=schema)
    mark(conn, "has_table")
    insp.has_table("users"); insp.has_table("orders", schema="sales"); insp.has_table("nope")
    for name, schema in (("users", None), ("orders", "sales"), ("order_items", "sales"), ("events", None)):
        label = "%s.%s" % (schema or "public", name)
        mark(conn, "get_columns %s" % label); insp.get_columns(name, schema=schema)
        mark(conn, "get_pk_constraint %s" % label); insp.get_pk_constraint(name, schema=schema)
        mark(conn, "get_foreign_keys %s" % label); insp.get_foreign_keys(name, schema=schema)
        mark(conn, "get_indexes %s" % label); insp.get_indexes(name, schema=schema)
        mark(conn, "get_unique_constraints %s" % label); insp.get_unique_constraints(name, schema=schema)
        mark(conn, "get_check_constraints %s" % label); insp.get_check_constraints(name, schema=schema)
        mark(conn, "get_table_comment %s" % label); insp.get_table_comment(name, schema=schema)
    mark(conn, "get_view_definition")
    insp.get_view_definition("paid_orders", schema="sales")
    mark(conn, "get_columns of a view")
    insp.get_columns("paid_orders", schema="sales")
    mark(conn, "get_multi_columns and friends (bulk reflection)")
    insp.get_multi_columns(schema="sales")
    insp.get_multi_pk_constraint(schema="sales")
    insp.get_multi_foreign_keys(schema="sales")
    insp.get_multi_indexes(schema="sales")
    insp.get_multi_unique_constraints(schema="sales")
    insp.get_multi_table_comment(schema="sales")
    mark(conn, "get_sorted_table_and_fkc_names")
    insp.get_sorted_table_and_fkc_names(schema="sales")
    mark(conn, "get_enums, get_domains")
    insp.get_enums(); insp.get_domains()
    mark(conn, "get_sequence_names")
    insp.get_sequence_names(schema="sales")
    mark(conn, "get_temp_table_names")
    insp.get_temp_table_names()

with engine.connect() as conn:
    mark(conn, "MetaData.reflect schema sales")
    md = MetaData()
    md.reflect(conn, schema="sales", views=True)
with engine.connect() as conn:
    mark(conn, "MetaData.reflect default schema")
    md2 = MetaData()
    md2.reflect(conn)
    users = md2.tables["users"]
    mark(conn, "Core select")
    conn.execute(select(users).where(users.c.id == 1)).all()

class Base(DeclarativeBase):
    pass

class User(Base):
    __tablename__ = "users"
    id: Mapped[int] = mapped_column(primary_key=True)
    name: Mapped[str]
    email: Mapped[str | None]

with Session(engine) as s:
    s.execute(text("SELECT 'fepg-mark:sqlalchemy-%s ORM select'" % driver))
    s.execute(select(User).where(User.age if False else User.id == 1)).scalars().all()
    s.get(User, 2)
    s.execute(select(User).limit(1).offset(0)).all()
    s.rollback()
print("sqlalchemy done", driver, sa.__version__)
