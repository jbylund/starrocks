"""Type normalization for comparing result sets from the MySQL port, the PG port and Postgres.

Pairwise rules (values_equal):
  NULL        equal only to NULL
  booleans    True/False equal 1/0 and 't'/'f'/'true'/'false'
  numbers     int/Decimal compare exactly; if either side is a float, compare with a relative tolerance
  datetimes   compared as naive datetimes; a date equals a datetime at midnight; strings are parsed
  text        exact
Sorting (canonical_key) gives an order for result sets that carry no ORDER BY.
"""
import datetime as dt
import math
from decimal import Decimal, InvalidOperation

FLOAT_REL_TOL = 1e-6
FLOAT_ABS_TOL = 1e-9
_TRUE = {"t", "true", "1"}
_FALSE = {"f", "false", "0"}


def _as_bool(v):
    if isinstance(v, bool):
        return v
    if isinstance(v, int) and v in (0, 1):
        return bool(v)
    if isinstance(v, (str, bytes)):
        s = v.decode() if isinstance(v, bytes) else v
        s = s.lower()
        if s in _TRUE:
            return True
        if s in _FALSE:
            return False
    return None


def _as_number(v):
    if isinstance(v, bool):
        return None
    if isinstance(v, (int, float, Decimal)):
        return v
    if isinstance(v, (str, bytes)):
        try:
            return Decimal(v.decode() if isinstance(v, bytes) else v)
        except InvalidOperation:
            return None
    return None


def _as_datetime(v):
    if isinstance(v, dt.datetime):
        return v.replace(tzinfo=None)
    if isinstance(v, dt.date):
        return dt.datetime(v.year, v.month, v.day)
    if isinstance(v, str):
        try:
            return dt.datetime.fromisoformat(v.replace("Z", "")).replace(tzinfo=None)
        except ValueError:
            return None
    return None


def _num_eq(a, b):
    if isinstance(a, float) or isinstance(b, float):
        fa, fb = float(a), float(b)
        if math.isnan(fa) and math.isnan(fb):
            return True
        return math.isclose(fa, fb, rel_tol=FLOAT_REL_TOL, abs_tol=FLOAT_ABS_TOL)
    return Decimal(a) == Decimal(b)


def values_equal(a, b):
    if a is None or b is None:
        return a is None and b is None
    if isinstance(a, bool) or isinstance(b, bool):
        ba, bb = _as_bool(a), _as_bool(b)
        return ba is not None and ba == bb
    if isinstance(a, (dt.date, dt.datetime)) or isinstance(b, (dt.date, dt.datetime)):
        da, db = _as_datetime(a), _as_datetime(b)
        return da is not None and da == db
    if isinstance(a, dt.timedelta) or isinstance(b, dt.timedelta):
        return str(a) == str(b)
    na, nb = _as_number(a), _as_number(b)
    if na is not None and nb is not None and not (isinstance(a, str) and isinstance(b, str)):
        return _num_eq(na, nb)
    if isinstance(a, bytes):
        a = a.decode(errors="replace")
    if isinstance(b, bytes):
        b = b.decode(errors="replace")
    return a == b


def _key_part(v):
    if v is None:
        return (0, "")
    b = _as_bool(v) if isinstance(v, bool) else None
    if b is not None:
        return (1, "1" if b else "0")
    if isinstance(v, (dt.date, dt.datetime)):
        return (2, _as_datetime(v).isoformat())
    n = _as_number(v) if not isinstance(v, str) else None
    if n is not None:
        if isinstance(n, float):
            return (1, format(Decimal(repr(round(n, 6))).normalize(), "f") if math.isfinite(n) else str(n))
        return (1, format(Decimal(n).normalize(), "f"))
    return (3, v.decode(errors="replace") if isinstance(v, bytes) else str(v))


def canonical_key(row):
    return tuple(_key_part(v) for v in row)


def rows_equal(left, right, ordered):
    """Return (ok, message). left and right are sequences of row tuples."""
    if len(left) != len(right):
        return False, f"row count {len(left)} != {len(right)}"
    if not ordered:
        left = sorted(left, key=canonical_key)
        right = sorted(right, key=canonical_key)
    for i, (ra, rb) in enumerate(zip(left, right)):
        if len(ra) != len(rb):
            return False, f"row {i}: column count {len(ra)} != {len(rb)}"
        for j, (va, vb) in enumerate(zip(ra, rb)):
            if not values_equal(va, vb):
                return False, f"row {i} col {j}: {va!r} != {vb!r}"
    return True, ""


def error_class(code, message):
    """Map a SQLSTATE or MySQL errno plus the message to a coarse class shared by both sides."""
    m = (message or "").lower()
    if "division by zero" in m or "divide by zero" in m:
        return "div_zero"
    if "unknown table" in m or "table" in m and ("not exist" in m or "doesn't exist" in m or "not found" in m):
        return "unknown_table"
    if "column" in m and ("cannot be resolved" in m or "unknown" in m or "not exist" in m or "ambiguous" in m):
        return "ambiguous_or_unknown_column" if "ambiguous" in m else "unknown_column"
    if "syntax" in m or "unexpected input" in m or "mismatched input" in m or "extraneous input" in m:
        return "syntax"
    if str(code) in ("42P01", "1146"):
        return "unknown_table"
    if str(code) in ("42703", "1054"):
        return "unknown_column"
    if str(code) in ("42601",):
        return "syntax"
    return "other"
