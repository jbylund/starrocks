-- fe-pg WS4 replay seed for the fe-pg target: the objects of seed.sql, in PG syntax that the fe-pg dialect accepts.
-- Differences from seed.sql: no COMMENT ON, CREATE INDEX, REFERENCES or MATERIALIZED VIEW (the dialect does not
-- accept them yet), no DROP SCHEMA ... CASCADE. Run each statement over the PG port, one per round trip.
-- StarRocks has no built-in "public" database, so the seed creates it next to "sales" (CREATE SCHEMA maps to CREATE DATABASE).
CREATE SCHEMA IF NOT EXISTS public;
CREATE SCHEMA IF NOT EXISTS sales;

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

CREATE TABLE public.events (
    event_id   bigint,
    user_id    integer,
    kind       varchar(32),
    score      numeric(12,2),
    payload    json,
    ts         timestamp
);

CREATE TABLE sales.orders (
    order_id   bigint PRIMARY KEY,
    user_id    integer,
    amount     numeric(18,4) NOT NULL,
    status     varchar(16),
    note       text,
    paid       boolean,
    order_date date,
    updated_at timestamp,
    meta       json
);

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

INSERT INTO public.users VALUES (1, 'alice', 'alice@example.com', 30, true, '2026-01-02 03:04:05', '1996-05-06', '{"tier":"gold"}');
INSERT INTO public.users VALUES (2, 'bob', NULL, 41, false, '2026-02-03 04:05:06', '1985-07-08', '{"tier":"basic"}');
INSERT INTO public.events VALUES (1, 1, 'login', 1.50, '{"ip":"10.0.0.1"}', '2026-03-01 10:00:00');
INSERT INTO public.events VALUES (2, 2, 'click', 2.25, '{"x":1}', '2026-03-01 10:05:00');
INSERT INTO sales.orders VALUES (100, 1, 19.9900, 'paid', 'first', true, '2026-03-01', '2026-03-01 12:00:00', '{"src":"web"}');
INSERT INTO sales.orders VALUES (101, 2, 5.5000, 'new', NULL, false, '2026-03-02', '2026-03-02 12:00:00', '{"src":"app"}');
INSERT INTO sales.order_items VALUES (100, 1, 'A-1', 2, 9.99);
INSERT INTO sales.order_items VALUES (100, 2, 'B-2', 1, 0.01);
