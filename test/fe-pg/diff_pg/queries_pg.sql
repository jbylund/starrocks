-- PG-dialect statements run on Postgres 14 and on StarRocks through fe-pg, over the same seed data.
-- They exercise the WS3 rewrites. Directives: name, ordered, expect_error, needs.

-- name: intdiv_literals
-- needs: M2
SELECT 7 / 2, -7 / 2, 7 / 2.0, 7 % 3, -7 % 3;

-- name: intdiv_columns
-- ordered
-- needs: M2
SELECT id, qty / 3, qty / 2 * 2, id / 7 FROM fepg_seed.orders ORDER BY id LIMIT 30;

-- name: intdiv_sum
-- needs: M2
SELECT SUM(qty) / COUNT(*) FROM fepg_seed.orders;

-- name: div_numeric
-- ordered
-- needs: M2
SELECT id, amount / 4 FROM fepg_seed.orders ORDER BY id LIMIT 10;

-- name: nullorder_asc_default
-- ordered
-- needs: M2
SELECT id, v FROM fepg_seed.nums ORDER BY v, id;

-- name: nullorder_desc_default
-- ordered
-- needs: M2
SELECT id, v FROM fepg_seed.nums ORDER BY v DESC, id;

-- name: nullorder_explicit_first
-- ordered
-- needs: M2
SELECT id, v FROM fepg_seed.nums ORDER BY v NULLS FIRST, id;

-- name: nullorder_explicit_last
-- ordered
-- needs: M2
SELECT id, v FROM fepg_seed.nums ORDER BY v DESC NULLS LAST, id;

-- name: nullorder_strings
-- ordered
-- needs: M2
SELECT id, city FROM fepg_seed.customers ORDER BY city, id;

-- name: nullorder_desc_strings
-- ordered
-- needs: M2
SELECT id, city FROM fepg_seed.customers ORDER BY city DESC, id;

-- name: concat_pipes
-- ordered
-- needs: M2
SELECT id, name || '-' || segment FROM fepg_seed.customers ORDER BY id LIMIT 10;

-- name: concat_null
-- ordered
-- needs: M2
SELECT id, city || '!' , note || 'x' FROM fepg_seed.customers ORDER BY id LIMIT 10;

-- name: concat_cast
-- ordered
-- needs: M2
SELECT id, 'order #' || id::text FROM fepg_seed.orders ORDER BY id LIMIT 5;

-- name: ilike
-- ordered
-- needs: M2
SELECT id FROM fepg_seed.customers WHERE name ILIKE 'CUST_1%' ORDER BY id;

-- name: not_ilike
-- ordered
-- needs: M2
SELECT id FROM fepg_seed.customers WHERE city NOT ILIKE '%O%' ORDER BY id;

-- name: regex_match
-- ordered
-- needs: M2
SELECT id FROM fepg_seed.customers WHERE name ~ '^cust_0[1-3]$' ORDER BY id;

-- name: regex_nomatch
-- ordered
-- needs: M2
SELECT id FROM fepg_seed.customers WHERE name !~ '[0-4]$' ORDER BY id;

-- name: regex_icase
-- ordered
-- needs: M2
SELECT id FROM fepg_seed.customers WHERE city ~* '^b' ORDER BY id;

-- name: is_distinct_from
-- ordered
-- needs: M2
SELECT id, v IS DISTINCT FROM 3, v IS NOT DISTINCT FROM NULL FROM fepg_seed.nums ORDER BY id;

-- name: is_distinct_cols
-- ordered
-- needs: M2
SELECT a.id FROM fepg_seed.nums a JOIN fepg_seed.nums b ON a.id = b.id + 1 WHERE a.v IS DISTINCT FROM b.v ORDER BY a.id;

-- name: agg_filter
-- needs: M2
SELECT COUNT(*) FILTER (WHERE status = 'paid'), SUM(qty) FILTER (WHERE qty > 10), COUNT(*) FROM fepg_seed.orders;

-- name: agg_filter_group
-- ordered
-- needs: M2
SELECT customer_id, COUNT(*) FILTER (WHERE flag), AVG(amount) FILTER (WHERE amount > 100) FROM fepg_seed.orders GROUP BY customer_id ORDER BY customer_id;

-- name: cast_double_colon
-- ordered
-- needs: M2
SELECT id, amount::int, qty::numeric(10,2), id::text AS id_text, '42'::int FROM fepg_seed.orders ORDER BY orders.id LIMIT 15;

-- name: cast_function_style
-- ordered
-- needs: M2
SELECT CAST('2024-05-06' AS date), CAST(id AS varchar), CAST(amount AS bigint) FROM fepg_seed.orders ORDER BY id LIMIT 5;

-- name: cast_bool
-- needs: M2
SELECT 'true'::boolean, 'f'::boolean, 1::boolean, 0::boolean;

-- name: cast_date_ts
-- ordered
-- needs: M2
SELECT o.id, ts::date, joined::timestamp FROM fepg_seed.orders o JOIN fepg_seed.customers c ON c.id = o.customer_id ORDER BY o.id LIMIT 10;

-- name: cast_float
-- ordered
-- needs: M2
SELECT id, ratio::real, ratio::float8, ratio::numeric(6,2) FROM fepg_seed.orders ORDER BY id LIMIT 10;

-- name: offset_no_limit
-- ordered
-- needs: M2
SELECT id FROM fepg_seed.nums ORDER BY id OFFSET 20;

-- name: limit_all
-- ordered
-- needs: M2
SELECT id FROM fepg_seed.nums ORDER BY id LIMIT ALL;

-- name: limit_all_offset
-- ordered
-- needs: M2
SELECT id FROM fepg_seed.nums ORDER BY id LIMIT ALL OFFSET 18;

-- name: limit_offset
-- ordered
-- needs: M2
SELECT id FROM fepg_seed.orders ORDER BY id LIMIT 5 OFFSET 7;

-- name: extract_epoch_ts
-- ordered
-- needs: M2
SELECT id, extract(epoch from ts) FROM fepg_seed.orders ORDER BY id LIMIT 10;

-- name: extract_epoch_date
-- ordered
-- needs: M2
SELECT id, extract(epoch from joined) FROM fepg_seed.customers ORDER BY id LIMIT 5;

-- name: extract_parts
-- ordered
-- needs: M2
SELECT id, extract(year from ts), extract(month from ts), extract(day from ts), extract(hour from ts) FROM fepg_seed.orders ORDER BY id LIMIT 10;

-- name: extract_dow
-- ordered
-- needs: M2
SELECT id, extract(dow from ts), extract(doy from ts) FROM fepg_seed.orders ORDER BY id LIMIT 10;

-- name: date_trunc
-- ordered
-- needs: M2
SELECT id, date_trunc('day', ts), date_trunc('month', ts) FROM fepg_seed.orders ORDER BY id LIMIT 10;

-- name: position_in
-- ordered
-- needs: M2
SELECT id, position('_' in name), position('zz' in name) FROM fepg_seed.customers ORDER BY id LIMIT 10;

-- name: substring_from_for
-- ordered
-- needs: M2
SELECT id, substring(name from 2 for 3), substring(name from 6) FROM fepg_seed.customers ORDER BY id LIMIT 10;

-- name: substring_commas
-- ordered
-- needs: M2
SELECT id, substring(name, 1, 4) FROM fepg_seed.customers ORDER BY id LIMIT 5;

-- name: overlay_trim
-- ordered
-- needs: M2
SELECT id, trim(both 'c' from name), btrim(name, 'ct'), lpad(id::text, 4, '0') FROM fepg_seed.customers ORDER BY id LIMIT 5;

-- name: eq_any_array
-- ordered
-- needs: M2
SELECT id FROM fepg_seed.orders WHERE qty = ANY (ARRAY[1, 5, 9]) AND id < 100 ORDER BY id;

-- name: eq_any_literal
-- ordered
-- needs: M2
SELECT id FROM fepg_seed.customers WHERE city = ANY ('{Boston,Tokyo}') ORDER BY id;

-- name: ne_all_array
-- ordered
-- needs: M2
SELECT id FROM fepg_seed.nums WHERE v <> ALL (ARRAY[1, 2, 3]) ORDER BY id;

-- name: in_list_text
-- ordered
-- needs: M2
SELECT id FROM fepg_seed.orders WHERE status IN ('paid', 'shipped') AND id < 30 ORDER BY id;

-- name: group_by_status
-- ordered
-- needs: M2
SELECT status, count(*) FROM fepg_seed.orders GROUP BY status ORDER BY status;

-- name: coalesce_bool
-- ordered
-- needs: M2
SELECT id, COALESCE(flag, false) FROM fepg_seed.orders ORDER BY id LIMIT 10;

-- name: bool_literal_cmp
-- needs: M2
SELECT COUNT(*) FROM fepg_seed.orders WHERE flag IS TRUE;

-- name: not_bool
-- needs: M2
SELECT COUNT(*) FROM fepg_seed.orders WHERE flag IS NOT TRUE;

-- name: now_type
-- needs: M2
SELECT now() IS NOT NULL, current_date IS NOT NULL;

-- name: generate_like_values
-- ordered
-- needs: M2
SELECT * FROM (VALUES (1, 'a'), (2, 'b')) AS t(n, s) ORDER BY n;

-- name: window_pg
-- ordered
-- needs: M2
SELECT id, row_number() OVER (ORDER BY qty DESC, id), sum(qty) OVER (PARTITION BY status) FROM fepg_seed.orders WHERE id < 30 ORDER BY id;

-- name: quoted_ident_fold
-- ordered
-- needs: M2
SELECT ID, Name FROM fepg_seed.Customers ORDER BY Id LIMIT 3;

-- name: err_division_by_zero
-- expect_error
-- needs: M2
SELECT 1 / 0;

-- name: err_unknown_table
-- expect_error
-- needs: M2
SELECT * FROM fepg_seed.nope;

