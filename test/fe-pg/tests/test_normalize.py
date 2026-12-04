"""Unit tests for the harness's own comparison rules (no cluster needed)."""
import datetime as dt
import pathlib
import sys
from decimal import Decimal

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from fepg import normalize, queryfile  # noqa: E402


def test_bool_vs_int_and_text():
    assert normalize.values_equal(True, 1)
    assert normalize.values_equal(False, "f")
    assert normalize.values_equal("t", 1) is False  # no bool involved: plain strings stay strings
    assert not normalize.values_equal(True, 0)


def test_numeric_rules():
    assert normalize.values_equal(Decimal("1.50"), 1.5)
    assert normalize.values_equal(Decimal("10"), 10)
    assert normalize.values_equal(0.1 + 0.2, 0.3)
    assert not normalize.values_equal(1.0, 1.1)
    assert normalize.values_equal("12.50", Decimal("12.5"))


def test_null_rules():
    assert normalize.values_equal(None, None)
    assert not normalize.values_equal(None, 0)
    assert not normalize.values_equal("", None)


def test_datetime_rules():
    assert normalize.values_equal(dt.datetime(2024, 1, 2, 3, 4, 5), "2024-01-02 03:04:05")
    assert normalize.values_equal(dt.date(2024, 1, 2), dt.datetime(2024, 1, 2))
    assert normalize.values_equal(dt.datetime(2024, 1, 2, tzinfo=dt.timezone.utc), dt.datetime(2024, 1, 2))


def test_rows_unordered_and_ordered():
    a = [(1, "x", None), (2, "y", Decimal("1.0"))]
    b = [(2, "y", 1.0), (1, "x", None)]
    assert normalize.rows_equal(a, b, ordered=False)[0]
    assert not normalize.rows_equal(a, b, ordered=True)[0]
    assert not normalize.rows_equal(a, a[:1], ordered=False)[0]


def test_error_classes():
    assert normalize.error_class("42P01", "relation does not exist") == "unknown_table"
    assert normalize.error_class(1064, "Getting analyzing error. Detail message: Unknown table 'x.y'") == "unknown_table"
    assert normalize.error_class(1064, "Column 'zz' cannot be resolved") == "unknown_column"
    assert normalize.error_class("42601", "syntax error at or near") == "syntax"


def test_query_files_parse():
    here = pathlib.Path(__file__).resolve().parents[1]
    mysql = queryfile.parse(here / "diff_mysql" / "queries.sql")
    pg = queryfile.parse(here / "diff_pg" / "queries_pg.sql")
    assert len(mysql) >= 40 and len(pg) >= 40
    assert any(q.expect_error for q in mysql) and any(q.ordered for q in mysql)
    assert len({q.name for q in mysql}) == len(mysql) and len({q.name for q in pg}) == len(pg)
