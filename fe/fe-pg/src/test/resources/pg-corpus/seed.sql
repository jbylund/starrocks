-- fe-pg WS4 corpus seed: a small schema shaped like a StarRocks user's.
-- Loaded into a stock Postgres 18 database before each recording run.
DROP SCHEMA IF EXISTS sales CASCADE;
DROP SCHEMA IF EXISTS public CASCADE;
CREATE SCHEMA public;
CREATE SCHEMA sales;
COMMENT ON SCHEMA sales IS 'Sales data mart';

CREATE TABLE public.users (
    id         integer PRIMARY KEY,
    name       varchar(64) NOT NULL,
    email      text,
    age        integer,
    active     boolean DEFAULT true,
    created_at timestamp,
    birthday   date,
    profile    json
);
COMMENT ON TABLE public.users IS 'Registered users';
COMMENT ON COLUMN public.users.email IS 'Contact email';

CREATE TABLE public.events (
    event_id   bigint,
    user_id    integer,
    kind       varchar(32),
    score      numeric(12,2),
    payload    json,
    ts         timestamp
);
COMMENT ON TABLE public.events IS 'Raw event log (no primary key)';

CREATE TABLE sales.orders (
    order_id   bigint PRIMARY KEY,
    user_id    integer REFERENCES public.users (id),
    amount     numeric(18,4) NOT NULL,
    status     varchar(16),
    note       text,
    paid       boolean,
    order_date date,
    updated_at timestamp,
    meta       json
);
COMMENT ON TABLE sales.orders IS 'Customer orders';
COMMENT ON COLUMN sales.orders.amount IS 'Order total';
CREATE INDEX orders_user_idx ON sales.orders (user_id);
CREATE UNIQUE INDEX orders_status_note_uq ON sales.orders (status, note);

CREATE TABLE sales.order_items (
    order_id   bigint,
    line_no    integer,
    sku        varchar(32),
    qty        integer,
    price      numeric(10,2),
    PRIMARY KEY (order_id, line_no)
);

CREATE VIEW sales.paid_orders AS
    SELECT order_id, user_id, amount, order_date FROM sales.orders WHERE paid;
COMMENT ON VIEW sales.paid_orders IS 'Paid orders only';

CREATE MATERIALIZED VIEW sales.daily_totals AS
    SELECT order_date, sum(amount) AS total FROM sales.orders GROUP BY order_date;

INSERT INTO public.users VALUES
 (1,'alice','alice@example.com',30,true,'2026-01-02 03:04:05','1996-05-06','{"tier":"gold"}'),
 (2,'bob',NULL,41,false,'2026-02-03 04:05:06','1985-07-08','{"tier":"basic"}');
INSERT INTO public.events VALUES
 (1,1,'login',1.50,'{"ip":"10.0.0.1"}','2026-03-01 10:00:00'),
 (2,2,'click',2.25,'{"x":1}','2026-03-01 10:05:00');
INSERT INTO sales.orders VALUES
 (100,1,19.9900,'paid','first',true,'2026-03-01','2026-03-01 12:00:00','{"src":"web"}'),
 (101,2,5.5000,'new',NULL,false,'2026-03-02','2026-03-02 12:00:00','{"src":"app"}');
INSERT INTO sales.order_items VALUES (100,1,'A-1',2,9.99),(100,2,'B-2',1,0.01);
REFRESH MATERIALIZED VIEW sales.daily_totals;
ANALYZE;
