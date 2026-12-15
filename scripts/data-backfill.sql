SET lock_timeout = '2s';
SET statement_timeout = '30s';

WITH backlog AS (
    SELECT order_id FROM orders.orders
    WHERE shipping_method IS NULL ORDER BY order_id LIMIT :'batch'::integer
    FOR UPDATE SKIP LOCKED
), changed AS (
    UPDATE orders.orders o SET shipping_method = 'STANDARD'
    FROM backlog b WHERE o.order_id = b.order_id AND o.shipping_method IS NULL
    RETURNING o.order_id
)
SELECT count(*) AS orders_updated FROM changed;

WITH backlog AS (
    SELECT a.order_id FROM fulfillment.artifact a
    WHERE a.shipping_method IS NULL ORDER BY a.order_id LIMIT :'batch'::integer
    FOR UPDATE OF a SKIP LOCKED
), changed AS (
    UPDATE fulfillment.artifact a SET shipping_method = COALESCE(o.shipping_method, 'STANDARD')
    FROM backlog b JOIN orders.orders o USING (order_id)
    WHERE a.order_id = b.order_id AND a.shipping_method IS NULL
    RETURNING a.order_id
)
SELECT count(*) AS artifacts_updated FROM changed;
