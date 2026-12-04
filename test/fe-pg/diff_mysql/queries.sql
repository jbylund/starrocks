-- Statements valid in both the MySQL and the PG dialect. Run by run_diff.py on both ports.
-- Directives before each statement: name, ordered (result order is significant),
-- expect_error (both sides must fail with the same error class), needs: M1|M2|M3.
-- Every statement ends with ';' at the end of a line.

-- name: lit_int
-- needs: M1
SELECT 1, -2, 2147483647, 9223372036854775807;

-- name: lit_decimal
-- needs: M1
SELECT 1.5, 0.10, 123456.789, CAST(2 AS DECIMAL(10,3));

-- name: lit_float
-- needs: M1
SELECT CAST(1.25 AS FLOAT) AS f1, CAST(0.5 AS FLOAT) + CAST(0.25 AS FLOAT) AS f2;

-- name: lit_string
-- needs: M1
SELECT 'abc', '', 'it''s', 'café';

-- name: lit_bool
-- needs: M1
SELECT true, false, 1 = 1, 1 = 2;

-- name: lit_null
-- needs: M1
SELECT NULL, CAST(NULL AS INT), COALESCE(NULL, 7);

-- name: lit_date
-- needs: M1
SELECT DATE '2024-02-29' AS d1, CAST('2024-03-01' AS DATE) AS d2;

-- name: types_customers
-- ordered
-- needs: M1
SELECT id, name, credit, active, joined, note FROM fepg_seed.customers ORDER BY id;

-- name: types_orders
-- ordered
-- needs: M1
SELECT id, amount, ratio, ts, flag FROM fepg_seed.orders ORDER BY id LIMIT 50;

-- name: cast_chain
-- ordered
-- needs: M1
SELECT id, CAST(ROUND(amount) AS INT) AS a, CAST(qty AS DECIMAL(10,2)) AS q, CAST(id AS VARCHAR) AS id_text FROM fepg_seed.orders ORDER BY id LIMIT 20;

-- name: arith_decimal
-- ordered
-- needs: M1
SELECT id, amount * qty, amount / 3, amount + 0.005 FROM fepg_seed.orders ORDER BY id LIMIT 30;

-- name: arith_int_ops
-- ordered
-- needs: M1
SELECT id, qty + 1, qty - 3, qty * 2, MOD(qty, 3) FROM fepg_seed.orders ORDER BY id LIMIT 30;

-- name: string_funcs
-- ordered
-- needs: M1
SELECT name, UPPER(name), LOWER(name), LENGTH(name), SUBSTRING(name, 2, 3) FROM fepg_seed.customers ORDER BY id LIMIT 10;

-- name: concat_func
-- ordered
-- needs: M1
SELECT CONCAT(name, '-', segment) FROM fepg_seed.customers ORDER BY id LIMIT 10;

-- name: case_expr
-- ordered
-- needs: M1
SELECT id, CASE WHEN amount > 500 THEN 'big' WHEN amount > 100 THEN 'mid' ELSE 'small' END FROM fepg_seed.orders ORDER BY id LIMIT 40;

-- name: where_null
-- needs: M1
SELECT id FROM fepg_seed.customers WHERE note IS NULL;

-- name: where_not_null_city
-- needs: M1
SELECT id, city FROM fepg_seed.customers WHERE city IS NOT NULL AND city <> 'Tokyo';

-- name: where_in
-- needs: M1
SELECT id FROM fepg_seed.orders WHERE status IN ('new', 'returned') AND qty BETWEEN 5 AND 12;

-- name: where_like
-- needs: M1
SELECT id, name FROM fepg_seed.customers WHERE name LIKE 'cust_1%';

-- name: coalesce_nullif
-- ordered
-- needs: M1
SELECT id, COALESCE(city, 'unknown'), NULLIF(segment, 'retail') FROM fepg_seed.customers ORDER BY id;

-- name: null_cmp
-- ordered
-- needs: M1
SELECT id, v, v = 3, v <> 3, v IS NULL FROM fepg_seed.nums ORDER BY id;

-- name: null_agg
-- needs: M1
SELECT COUNT(*), COUNT(v), SUM(v), AVG(v), MIN(v), MAX(v) FROM fepg_seed.nums;

-- name: order_nulls_first
-- ordered
-- needs: M1
SELECT id, v FROM fepg_seed.nums ORDER BY v ASC NULLS FIRST, id;

-- name: order_nulls_last
-- ordered
-- needs: M1
SELECT id, v FROM fepg_seed.nums ORDER BY v DESC NULLS LAST, id;

-- name: join_inner
-- needs: M1
SELECT o.id, c.name FROM fepg_seed.orders o JOIN fepg_seed.customers c ON o.customer_id = c.id WHERE o.id <= 60;

-- name: join_left
-- needs: M1
SELECT o.id, c.name FROM fepg_seed.orders o LEFT JOIN fepg_seed.customers c ON o.customer_id = c.id WHERE o.customer_id > 38;

-- name: join_right
-- needs: M1
SELECT c.id, o.id FROM fepg_seed.orders o RIGHT JOIN fepg_seed.customers c ON o.customer_id = c.id AND o.id < 20;

-- name: join_full
-- needs: M1
SELECT c.id, o.customer_id FROM fepg_seed.customers c FULL OUTER JOIN fepg_seed.orders o ON o.customer_id = c.id AND o.id < 10;

-- name: join_three
-- needs: M1
SELECT c.name, o.id, i.sku FROM fepg_seed.customers c JOIN fepg_seed.orders o ON o.customer_id = c.id JOIN fepg_seed.items i ON i.order_id = o.id WHERE o.id < 25;

-- name: join_cross_small
-- needs: M1
SELECT a.id, b.id FROM fepg_seed.nums a CROSS JOIN fepg_seed.nums b WHERE a.id < 4 AND b.id < 4;

-- name: semi_in_subquery
-- needs: M1
SELECT id FROM fepg_seed.customers WHERE id IN (SELECT customer_id FROM fepg_seed.orders WHERE status = 'returned');

-- name: exists_subquery
-- needs: M1
SELECT id FROM fepg_seed.customers c WHERE EXISTS (SELECT 1 FROM fepg_seed.orders o WHERE o.customer_id = c.id AND o.amount > 990);

-- name: scalar_subquery
-- needs: M1
SELECT id, (SELECT MAX(amount) FROM fepg_seed.orders) FROM fepg_seed.customers WHERE id < 5;

-- name: agg_basic
-- needs: M1
SELECT COUNT(*), SUM(amount), AVG(amount), MIN(amount), MAX(amount) FROM fepg_seed.orders;

-- name: agg_group
-- needs: M1
SELECT status, COUNT(*), SUM(qty), AVG(ratio) FROM fepg_seed.orders GROUP BY status;

-- name: agg_group_having
-- needs: M1
SELECT customer_id, COUNT(*) c FROM fepg_seed.orders GROUP BY customer_id HAVING COUNT(*) > 8;

-- name: agg_distinct
-- needs: M1
SELECT COUNT(DISTINCT customer_id), COUNT(DISTINCT status) FROM fepg_seed.orders;

-- name: agg_group_two
-- needs: M1
SELECT segment, active, COUNT(*), SUM(credit) FROM fepg_seed.customers GROUP BY segment, active;

-- name: agg_empty
-- needs: M1
SELECT COUNT(*), SUM(amount), MAX(amount) FROM fepg_seed.orders WHERE id < 0;

-- name: agg_bool
-- needs: M1
SELECT flag, COUNT(*) FROM fepg_seed.orders GROUP BY flag;

-- name: distinct_rows
-- needs: M1
SELECT DISTINCT status, qty > 10 FROM fepg_seed.orders;

-- name: union_all
-- needs: M1
SELECT id FROM fepg_seed.customers WHERE id < 4 UNION ALL SELECT id FROM fepg_seed.customers WHERE id < 3;

-- name: union_distinct
-- needs: M1
SELECT segment FROM fepg_seed.customers UNION SELECT status FROM fepg_seed.orders;

-- name: order_multi
-- ordered
-- needs: M1
SELECT id, status, qty FROM fepg_seed.orders ORDER BY status DESC, qty ASC, id;

-- name: order_limit_offset
-- ordered
-- needs: M1
SELECT id FROM fepg_seed.orders ORDER BY id LIMIT 10 OFFSET 25;

-- name: order_expr
-- ordered
-- needs: M1
SELECT id, amount FROM fepg_seed.orders ORDER BY amount * qty DESC, id LIMIT 15;

-- name: win_row_number
-- needs: M1
SELECT id, status, ROW_NUMBER() OVER (PARTITION BY status ORDER BY id) FROM fepg_seed.orders WHERE id < 40;

-- name: win_rank
-- needs: M1
SELECT id, qty, RANK() OVER (ORDER BY qty), DENSE_RANK() OVER (ORDER BY qty) FROM fepg_seed.orders WHERE id < 40;

-- name: win_sum_running
-- needs: M1
SELECT id, SUM(qty) OVER (ORDER BY id ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW) FROM fepg_seed.orders WHERE id < 30;

-- name: win_lag_lead
-- needs: M1
SELECT id, LAG(qty) OVER (ORDER BY id), LEAD(qty, 2) OVER (ORDER BY id) FROM fepg_seed.orders WHERE id < 20;

-- name: win_nulls
-- needs: M1
SELECT id, v, SUM(v) OVER (ORDER BY id), COUNT(v) OVER () FROM fepg_seed.nums;

-- name: cte
-- needs: M1
WITH big AS (SELECT * FROM fepg_seed.orders WHERE amount > 800) SELECT status, COUNT(*) FROM big GROUP BY status;

-- name: select_1_alias
-- needs: M1
SELECT 1 AS one, 'x' AS ex;

-- name: err_syntax
-- expect_error
-- needs: M1
SELEC 1;

-- name: err_unknown_table
-- expect_error
-- needs: M1
SELECT * FROM fepg_seed.no_such_table;

-- name: err_unknown_column
-- expect_error
-- needs: M1
SELECT no_such_col FROM fepg_seed.customers;

-- name: err_unknown_db
-- expect_error
-- needs: M1
SELECT * FROM no_such_db.t;

-- name: err_ambiguous
-- expect_error
-- needs: M1
SELECT id FROM fepg_seed.customers c JOIN fepg_seed.orders o ON c.id = o.customer_id;

-- name: err_bad_cast_arity
-- expect_error
-- needs: M1
SELECT CAST(1 AS);

