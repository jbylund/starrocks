-- Meta-commands exercised by the psql recording. Each \echo-free marker is a plain
-- SELECT whose text starts with 'fepg-mark:'; extract.py uses it as the purpose of the
-- statements that follow, then drops it.
SELECT 'fepg-mark:psql startup and simple query';
SELECT 1;
SELECT version();
SELECT 'fepg-mark:psql \dt';
\dt
SELECT 'fepg-mark:psql \dt sales.*';
\dt sales.*
SELECT 'fepg-mark:psql \d users';
\d users
SELECT 'fepg-mark:psql \d+ users';
\d+ users
SELECT 'fepg-mark:psql \d sales.orders';
\d sales.orders
SELECT 'fepg-mark:psql \d+ sales.orders';
\d+ sales.orders
SELECT 'fepg-mark:psql \d sales.order_items';
\d sales.order_items
SELECT 'fepg-mark:psql \d sales.paid_orders (view)';
\d sales.paid_orders
SELECT 'fepg-mark:psql \d sales.daily_totals (materialized view)';
\d sales.daily_totals
SELECT 'fepg-mark:psql \dn';
\dn
SELECT 'fepg-mark:psql \dn+';
\dn+
SELECT 'fepg-mark:psql \l';
\l
SELECT 'fepg-mark:psql \dv';
\dv
\dv sales.*
SELECT 'fepg-mark:psql \dm';
\dm
\dm sales.*
SELECT 'fepg-mark:psql \di';
\di
SELECT 'fepg-mark:psql \df';
\df
SELECT 'fepg-mark:psql \du';
\du
SELECT 'fepg-mark:psql \dT';
\dT
SELECT 'fepg-mark:psql \dx';
\dx
SELECT 'fepg-mark:psql \z';
\z
SELECT 'fepg-mark:psql \ds';
\ds
SELECT 'fepg-mark:psql \dD';
\dD
SELECT 'fepg-mark:psql \sv sales.paid_orders';
\sv sales.paid_orders
SELECT 'fepg-mark:psql \conninfo';
\conninfo
SELECT 'fepg-mark:psql \x then query';
\x
SELECT * FROM users;
\x
SELECT 'fepg-mark:psql SHOW and SET';
SHOW search_path;
SET search_path TO sales, public;
SHOW ALL;
