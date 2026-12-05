-- PG-dialect statements run on Postgres 18 and on StarRocks through fe-pg, over the same seed data.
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


-- JSON functions (round 6)

-- name: json_arrow_text
-- ordered
-- needs: M3
SELECT id, body ->> 'name', body -> 'n', body ->> 'n' FROM fepg_seed.docs WHERE id IN (1,2,3,4) ORDER BY id;

-- name: json_text_cast
-- ordered
-- needs: M3
SELECT id, (body_text::jsonb) ->> 'name', body_text::json ->> 'n' FROM fepg_seed.docs WHERE id IN (1,2,3,4) ORDER BY id;

-- name: json_arrow_nested
-- ordered
-- needs: M3
SELECT body -> 'nested' -> 'l1' -> 'l2' ->> 'l3', body #>> '{nested,l1,l2,l3}', body #> '{nested,l1}' FROM fepg_seed.docs WHERE id = 1;

-- name: json_arrow_index
-- ordered
-- needs: M3
SELECT body -> 'tags' ->> 0, body -> 'tags' ->> 1, body -> 'tags' ->> 5, body -> 'tags' -> -1, body -> 'tags' ->> -2 FROM fepg_seed.docs WHERE id IN (1,2) ORDER BY id;

-- name: json_array_toplevel_index
-- ordered
-- needs: M3
SELECT body -> 0, body ->> 3, body -> 4, body ->> 4, body -> 5 -> 'k', body -> -1 -> 'k' FROM fepg_seed.docs WHERE id = 6;

-- name: json_path_array_index
-- ordered
-- needs: M3
SELECT body #>> '{items,1,name}', body #> '{items,0}', body #>> '{items,-1,name}' FROM fepg_seed.docs WHERE id = 1;

-- name: json_extract_path
-- ordered
-- needs: M3
SELECT jsonb_extract_path(body, 'nested', 'l1', 'l2', 'l3'), jsonb_extract_path_text(body, 'items', '0', 'name'), json_extract_path_text(body::json, 'name') FROM fepg_seed.docs WHERE id = 1;

-- name: json_odd_keys
-- ordered
-- needs: M3
SELECT body ->> 'a b', body ->> 'it''s', body ->> 'd.e', body ->> 'é', body ->> 'UPPER', body ->> 'upper', body ->> 'Mixed' FROM fepg_seed.docs WHERE id = 5;

-- name: json_dim_bag_keys
-- ordered
-- needs: M3
SELECT body ->> 'Dim A', body ->> 'dim_b', (body ->> 'dim_b')::numeric + 1 FROM fepg_seed.docs WHERE id = 7;

-- name: json_cast_extracted
-- ordered
-- needs: M3
SELECT (body ->> 'n')::int, (body ->> 'n')::bigint, (body ->> 'price')::numeric, (body ->> 'price')::numeric(10,2) + 1, (body ->> 'ok')::boolean, (body ->> 'when')::date, (body ->> 'ts')::timestamp FROM fepg_seed.docs WHERE id = 1;

-- name: json_string_vs_null
-- ordered
-- needs: M3
SELECT id, body ->> 'name' IS NULL, body ->> 'missing' IS NULL, body -> 'missing' IS NULL FROM fepg_seed.docs WHERE id IN (1,2,3) ORDER BY id;

-- name: json_sql_null_doc
-- ordered
-- needs: M3
SELECT id, body ->> 'name', body -> 'name', body #>> '{a,b}' FROM fepg_seed.docs WHERE id = 4;

-- name: json_where_filter
-- ordered
-- needs: M3
SELECT id FROM fepg_seed.docs WHERE body ->> 'name' = 'beta' OR (body ->> 'n')::int = 1 ORDER BY id;

-- name: json_missing_path
-- ordered
-- needs: M3
SELECT body -> 'nope' -> 'x', body #>> '{nested,zz}', body ->> 'tags' FROM fepg_seed.docs WHERE id = 1;

-- name: json_scalar_doc
-- ordered
-- needs: M3
SELECT body ->> 'x', body ->> 'y' FROM fepg_seed.docs WHERE id = 8;

-- name: json_to_record_literal
-- ordered
-- needs: M3
SELECT * FROM jsonb_to_record('{"a":1,"b":"x y","c":2.5,"d":true,"e":"2024-03-04","f":"2024-03-04 05:06:07"}'::jsonb) AS t(a int, b text, c numeric(5,2), d boolean, e date, f timestamp);

-- name: json_to_record_missing_and_case
-- ordered
-- needs: M3
SELECT * FROM jsonb_to_record('{"A":1,"b":null}'::jsonb) AS t(a int, b text, c int);

-- name: json_to_record_string_number
-- ordered
-- needs: M3
SELECT * FROM jsonb_to_record('{"a":"2","b":3}'::jsonb) AS t(a int, b text);

-- name: json_to_record_nested_types
-- ordered
-- needs: M3
SELECT a, j, o FROM jsonb_to_record('{"a":1,"j":{"x":[1,2]},"o":[1,2]}'::jsonb) AS t(a int, j jsonb, o jsonb);

-- name: json_to_record_lateral
-- ordered
-- needs: M3
SELECT d.id, t."Dim A", t.dim_b::numeric FROM fepg_seed.docs d CROSS JOIN LATERAL jsonb_to_record(d.body) AS t("Dim A" int, dim_b text) WHERE d.id IN (1,2,7) ORDER BY d.id;

-- name: json_to_record_from_text_col
-- ordered
-- needs: M3
SELECT d.id, t.name, t.n FROM fepg_seed.docs d, jsonb_to_record(d.body_text::jsonb) AS t(name text, n int) WHERE d.id IN (1,2,3) ORDER BY d.id;

-- name: json_to_record_select_fields
-- ordered
-- needs: M3
SELECT d.id, t.name || '!' AS shouted, t.n * 2 AS twice FROM fepg_seed.docs d, json_to_record(d.body::json) AS t(name text, n int) WHERE d.id <= 3 ORDER BY d.id;

-- name: json_to_recordset_literal
-- ordered
-- needs: M3
SELECT * FROM jsonb_to_recordset('[{"id":1,"name":"a"},{"id":2},{"name":"c","id":3}]'::jsonb) AS t(id int, name text) ORDER BY id;

-- name: json_to_recordset_lateral
-- ordered
-- needs: M3
SELECT d.id, t.id AS item_id, t.name FROM fepg_seed.docs d CROSS JOIN LATERAL jsonb_to_recordset(d.body -> 'items') AS t(id int, name text) WHERE d.id IN (1,2,4) ORDER BY d.id, t.id;

-- name: json_to_recordset_implicit_lateral
-- ordered
-- needs: M3
SELECT d.id, t."Key", t."Val"::numeric AS val FROM fepg_seed.docs d, jsonb_to_recordset(d.body -> 'Nested') AS t("Key" text, "Val" text) ORDER BY d.id, t."Key";

-- name: json_to_recordset_aggregate
-- ordered
-- needs: M3
SELECT d.id, SUM(t."Val"::numeric), COUNT(*) FROM fepg_seed.docs d, jsonb_to_recordset(d.body -> 'Nested') AS t("Key" text, "Val" text) GROUP BY d.id ORDER BY d.id;

-- name: json_to_recordset_empty_and_null
-- ordered
-- needs: M3
SELECT d.id, COUNT(t.id) FROM fepg_seed.docs d LEFT JOIN LATERAL jsonb_to_recordset(d.body -> 'items') AS t(id int) ON true WHERE d.id IN (1,2,4) GROUP BY d.id ORDER BY d.id;

-- name: json_array_elements_from
-- needs: M3
SELECT * FROM jsonb_array_elements('[1,"a",null,{"k":2},[3]]'::jsonb);

-- name: json_array_elements_text
-- needs: M3
SELECT * FROM jsonb_array_elements_text('[1,"a",null,{"k":2},true]'::jsonb);

-- name: json_array_elements_alias
-- needs: M3
SELECT e, e::text FROM jsonb_array_elements('[1,2]'::jsonb) AS e;

-- name: json_array_elements_colalias
-- needs: M3
SELECT v FROM jsonb_array_elements('[1,2]'::jsonb) AS t(v);

-- name: json_array_elements_lateral
-- ordered
-- needs: M3
SELECT d.id, e ->> 'name' AS name, e ->> 'id' AS item FROM fepg_seed.docs d CROSS JOIN LATERAL jsonb_array_elements(d.body -> 'items') AS e WHERE d.id IN (1,2,4) ORDER BY d.id, 3;

-- name: json_array_elements_implicit_lateral
-- ordered
-- needs: M3
SELECT d.id, e.value ->> 'name' FROM fepg_seed.docs d, jsonb_array_elements(d.body -> 'items') AS e WHERE d.id IN (1,2,4) ORDER BY d.id, 2;

-- name: json_array_elements_ordinality
-- ordered
-- needs: M3
SELECT d.id, e.value ->> 'name', e.ord FROM fepg_seed.docs d, jsonb_array_elements(d.body -> 'items') WITH ORDINALITY AS e(value, ord) WHERE d.id IN (1,2,4) ORDER BY d.id, e.ord;

-- name: json_array_elements_text_lateral
-- ordered
-- needs: M3
SELECT d.id, t FROM fepg_seed.docs d CROSS JOIN LATERAL jsonb_array_elements_text(d.body -> 'tags') AS t WHERE d.id = 1 ORDER BY t;

-- name: json_array_elements_select_list
-- needs: M3
SELECT jsonb_array_elements('[1,2,3]'::jsonb);

-- name: json_array_elements_count
-- ordered
-- needs: M3
SELECT d.id, COUNT(*) FROM fepg_seed.docs d, jsonb_array_elements(d.body -> 'items') e WHERE d.id IN (1,2,4) GROUP BY d.id ORDER BY d.id;

-- name: json_array_length
-- ordered
-- needs: M3
SELECT id, jsonb_array_length(body -> 'items'), jsonb_array_length(body -> 'tags') FROM fepg_seed.docs WHERE id IN (1,2,4) ORDER BY id;

-- name: json_array_length_toplevel
-- ordered
-- needs: M3
SELECT jsonb_array_length(body), json_array_length(body_text::json) FROM fepg_seed.docs WHERE id = 6;

-- name: json_each
-- ordered
-- needs: M3
SELECT * FROM jsonb_each('{"a":1,"b":"x","c":null,"d":[1]}'::jsonb) ORDER BY key;

-- name: json_each_text
-- ordered
-- needs: M3
SELECT * FROM jsonb_each_text('{"a":1,"b":"x","c":null,"d":[1]}'::jsonb) ORDER BY key;

-- name: json_each_lateral
-- ordered
-- needs: M3
SELECT d.id, k, v FROM fepg_seed.docs d CROSS JOIN LATERAL jsonb_each_text(d.body) AS e(k, v) WHERE d.id = 7 ORDER BY length(k), k;

-- name: json_object_keys
-- ordered
-- needs: M3
SELECT jsonb_object_keys(body) AS k FROM fepg_seed.docs WHERE id = 1 ORDER BY k;

-- name: json_object_keys_from
-- ordered
-- needs: M3
SELECT * FROM jsonb_object_keys('{"z":1,"a":2}'::jsonb) AS k ORDER BY 1;

-- name: json_typeof
-- ordered
-- needs: M3
SELECT jsonb_typeof(body), jsonb_typeof(body -> 'n'), jsonb_typeof(body -> 'name'), jsonb_typeof(body -> 'tags'), jsonb_typeof(body -> 'ok'), jsonb_typeof(body -> 'missing') FROM fepg_seed.docs WHERE id = 1;

-- name: json_typeof_null
-- ordered
-- needs: M3
SELECT jsonb_typeof('null'::jsonb), jsonb_typeof(body), jsonb_typeof(body -> 'missing') FROM fepg_seed.docs WHERE id = 3;

-- name: json_exists_key
-- ordered
-- needs: M3
SELECT id, body ? 'name', body ? 'zzz', body ?| array['zzz','n'], body ?& array['name','n'], body ?& array['name','zzz'] FROM fepg_seed.docs WHERE id IN (1,2,3) ORDER BY id;

-- name: json_exists_key_filter
-- ordered
-- needs: M3
SELECT id FROM fepg_seed.docs WHERE body ? 'obj' ORDER BY id;

-- name: json_contains_op
-- ordered
-- needs: M3
SELECT id, body @> '{"n":1}'::jsonb, '{"n":1}'::jsonb <@ body, body @> '{"n":2}' FROM fepg_seed.docs WHERE id IN (1,2) ORDER BY id;

-- name: json_contains_filter
-- ordered
-- needs: M3
SELECT id FROM fepg_seed.docs WHERE body @> '{"ok":false}' ORDER BY id;

-- name: array_contains_still_works
-- ordered
-- needs: M3
SELECT ARRAY[1,2,3] @> ARRAY[2], ARRAY[1] <@ ARRAY[1,2];

-- name: to_json_scalars
-- ordered
-- needs: M3
SELECT to_jsonb(5), to_jsonb('x'::text), to_jsonb(true), to_jsonb(1.5::numeric), to_jsonb(NULL::int);

-- name: json_agg_ordered
-- ordered
-- needs: M3
SELECT jsonb_agg(id ORDER BY id DESC) FROM fepg_seed.docs WHERE id <= 4;

-- name: json_agg_strings
-- ordered
-- needs: M3
SELECT jsonb_agg(name ORDER BY name) FROM fepg_seed.customers WHERE id <= 4;

-- name: json_agg_group
-- ordered
-- needs: M3
SELECT segment, jsonb_agg(id ORDER BY id) FROM fepg_seed.customers WHERE id <= 9 GROUP BY segment ORDER BY segment;

-- name: json_agg_empty
-- ordered
-- needs: M3
SELECT jsonb_agg(id) FROM fepg_seed.customers WHERE id < 0;

-- name: json_object_agg
-- ordered
-- needs: M3
SELECT jsonb_object_agg(name, id) FROM fepg_seed.customers WHERE id <= 3;

-- name: json_object_agg_group
-- ordered
-- needs: M3
SELECT segment, jsonb_object_agg(id::text, name) FROM fepg_seed.customers WHERE id <= 6 GROUP BY segment ORDER BY segment;

-- name: json_build_array
-- ordered
-- needs: M3
SELECT jsonb_build_array(1, 'a', true), jsonb_build_object('k', 1, 'z', 'v');

-- name: date_minus_date
-- ordered
-- needs: M3
SELECT joined - DATE '2020-01-01', (joined - DATE '2020-01-01') + 1, DATE '2024-03-01' - DATE '2024-02-01' FROM fepg_seed.customers WHERE id <= 3 ORDER BY id;

-- name: date_minus_date_aggregate
-- ordered
-- needs: M3
SELECT MAX(joined) - MIN(joined) FROM fepg_seed.customers;

-- SQL/JSON (PG 16 and 17)

-- name: sj_object
-- ordered
-- needs: M3
SELECT JSON_OBJECT('a': 1, 'b': 'x', 'c': NULL), JSON_OBJECT('k' VALUE 2.5, 'n' VALUE true);

-- name: sj_object_absent
-- ordered
-- needs: M3
SELECT JSON_OBJECT('a': 1, 'c': NULL ABSENT ON NULL), JSON_OBJECT('a': NULL ABSENT ON NULL);

-- name: sj_object_returning
-- ordered
-- needs: M3
SELECT JSON_OBJECT('a': 1 RETURNING jsonb), JSON_OBJECT('a': 1 RETURNING json);

-- name: sj_object_format_json
-- ordered
-- needs: M3
SELECT JSON_OBJECT('a': '{"x":[1,2]}' FORMAT JSON, 'b': 'plain');

-- name: sj_object_columns
-- ordered
-- needs: M3
SELECT id, JSON_OBJECT('id': id, 'name': name, 'city': city) FROM fepg_seed.customers WHERE id <= 5 ORDER BY id;

-- name: sj_object_absent_columns
-- ordered
-- needs: M3
SELECT id, JSON_OBJECT('id': id, 'city': city ABSENT ON NULL) FROM fepg_seed.customers WHERE id <= 6 ORDER BY id;

-- name: sj_array
-- ordered
-- needs: M3
SELECT JSON_ARRAY(1, 'a', NULL, true), JSON_ARRAY(1, NULL NULL ON NULL), JSON_ARRAY();

-- name: sj_array_returning
-- ordered
-- needs: M3
SELECT JSON_ARRAY(1, 2 RETURNING jsonb), JSON_ARRAY('a' RETURNING json);

-- name: sj_objectagg
-- ordered
-- needs: M3
SELECT JSON_OBJECTAGG(name: id) FROM fepg_seed.customers WHERE id <= 3;

-- name: sj_objectagg_absent
-- ordered
-- needs: M3
SELECT JSON_OBJECTAGG(name VALUE city ABSENT ON NULL) FROM fepg_seed.customers WHERE id <= 6;

-- name: sj_arrayagg
-- ordered
-- needs: M3
SELECT JSON_ARRAYAGG(id ORDER BY id DESC) FROM fepg_seed.customers WHERE id <= 4;

-- name: sj_arrayagg_null
-- ordered
-- needs: M3
SELECT JSON_ARRAYAGG(city ORDER BY id), JSON_ARRAYAGG(city ORDER BY id ABSENT ON NULL) FROM fepg_seed.customers WHERE id <= 6;

-- name: sj_arrayagg_group
-- ordered
-- needs: M3
SELECT segment, JSON_ARRAYAGG(name ORDER BY name) FROM fepg_seed.customers WHERE id <= 9 GROUP BY segment ORDER BY segment;

-- name: sj_is_json
-- ordered
-- needs: M3
SELECT id, body_text IS JSON, body_text IS NOT JSON, body_text IS JSON OBJECT, body_text IS JSON ARRAY, body_text IS JSON SCALAR FROM fepg_seed.docs ORDER BY id;

-- name: sj_is_json_text
-- ordered
-- needs: M3
SELECT t, t IS JSON, t IS JSON OBJECT, t IS JSON ARRAY, t IS JSON SCALAR, t IS JSON VALUE FROM (VALUES ('{"a":1}'), ('[1,2]'), ('5'), ('"s"'), ('true'), ('null'), ('abc'), ('{bad'), ('[1,'), (''), ('1.5e3'), ('01')) AS v(t) ORDER BY length(t), ascii(t);

-- name: sj_json_exists
-- ordered
-- needs: M3
SELECT id, JSON_EXISTS(body, '$.name'), JSON_EXISTS(body, '$.tags[0]'), JSON_EXISTS(body, '$.nested.l1.l2.l3'), JSON_EXISTS(body, '$.zzz') FROM fepg_seed.docs WHERE id IN (1,2,3) ORDER BY id;

-- name: sj_json_exists_wildcard
-- ordered
-- needs: M3
SELECT id, JSON_EXISTS(body, '$.items[*]'), JSON_EXISTS(body, '$.tags[*]') FROM fepg_seed.docs WHERE id IN (1,2) ORDER BY id;

-- name: sj_json_exists_strict
-- ordered
-- needs: M3
SELECT JSON_EXISTS(body, 'strict $.name'), JSON_EXISTS(body, 'lax $.zzz') FROM fepg_seed.docs WHERE id = 1;

-- name: sj_json_exists_filter
-- ordered
-- needs: M3
SELECT id FROM fepg_seed.docs WHERE JSON_EXISTS(body, '$.obj') ORDER BY id;

-- name: sj_json_value
-- ordered
-- needs: M3
SELECT id, JSON_VALUE(body, '$.name'), JSON_VALUE(body, '$.n'), JSON_VALUE(body, '$.ok'), JSON_VALUE(body, '$.zzz'), JSON_VALUE(body, '$.tags[1]'), JSON_VALUE(body, '$.nested.l1.l2.l3') FROM fepg_seed.docs WHERE id IN (1,2,3) ORDER BY id;

-- name: sj_json_value_returning
-- ordered
-- needs: M3
SELECT JSON_VALUE(body, '$.n' RETURNING int) + 1, JSON_VALUE(body, '$.price' RETURNING numeric(10,2)), JSON_VALUE(body, '$.when' RETURNING date), JSON_VALUE(body, '$.ok' RETURNING boolean) FROM fepg_seed.docs WHERE id = 1;

-- name: sj_json_value_default
-- ordered
-- needs: M3
SELECT id, JSON_VALUE(body, '$.zzz' DEFAULT 'none' ON EMPTY), JSON_VALUE(body, '$.name' DEFAULT 'none' ON EMPTY), JSON_VALUE(body, '$.tags' DEFAULT 'bad' ON ERROR) FROM fepg_seed.docs WHERE id IN (1,2) ORDER BY id;

-- name: sj_json_value_container_null
-- ordered
-- needs: M3
SELECT JSON_VALUE(body, '$.nested'), JSON_VALUE(body, '$.items') FROM fepg_seed.docs WHERE id = 1;

-- name: sj_json_value_odd_keys
-- ordered
-- needs: M3
SELECT JSON_VALUE(body, '$."a b"'), JSON_VALUE(body, '$."d.e"'), JSON_VALUE(body, '$."é"') FROM fepg_seed.docs WHERE id = 5;

-- name: sj_json_value_text_input
-- ordered
-- needs: M3
SELECT JSON_VALUE(body_text, '$.name') FROM fepg_seed.docs WHERE id IN (1,2) ORDER BY id;

-- name: sj_json_value_filter
-- ordered
-- needs: M3
SELECT id FROM fepg_seed.docs WHERE JSON_VALUE(body, '$.n' RETURNING int) >= 1 ORDER BY id;

-- name: sj_json_query
-- ordered
-- needs: M3
SELECT id, JSON_QUERY(body, '$.nested'), JSON_QUERY(body, '$.tags'), JSON_QUERY(body, '$.items[0]'), JSON_QUERY(body, '$.zzz') FROM fepg_seed.docs WHERE id IN (1,2) ORDER BY id;

-- name: sj_json_query_scalar
-- ordered
-- needs: M3
SELECT JSON_QUERY(body, '$.n'), JSON_QUERY(body, '$.name') FROM fepg_seed.docs WHERE id = 1;

-- name: sj_json_query_omit_quotes
-- ordered
-- needs: M3
SELECT JSON_QUERY(body, '$.name' RETURNING text OMIT QUOTES) FROM fepg_seed.docs WHERE id = 1;

-- name: sj_json_query_empty_array
-- ordered
-- needs: M3
SELECT JSON_QUERY(body, '$.zzz' EMPTY ARRAY ON EMPTY), JSON_QUERY(body, '$.zzz' EMPTY OBJECT ON EMPTY) FROM fepg_seed.docs WHERE id = 1;

-- name: sj_json_query_wildcard_wrapper
-- ordered
-- needs: M3
SELECT id, JSON_QUERY(body, '$.items[*].id' WITH WRAPPER), JSON_QUERY(body, '$.tags[*]' WITH UNCONDITIONAL WRAPPER) FROM fepg_seed.docs WHERE id = 1;

-- name: pg18_functions
-- needs: M3
SELECT random(1, 6) BETWEEN 1 AND 6, to_bin(10), to_oct(64), array_reverse(ARRAY[1,2,3]), casefold('AbC'), array_sort(ARRAY[3,NULL,1,2]);

-- name: pg18_any_value
-- ordered
-- needs: M3
SELECT segment, any_value(segment) FROM fepg_seed.customers WHERE id <= 6 GROUP BY segment ORDER BY segment;
