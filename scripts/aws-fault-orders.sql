SELECT o.order_id, to_char(o.accepted_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"') AS accepted_at,
       f.completed_at, w.status AS work_status
FROM orders.orders o
LEFT JOIN orders.fulfillment_work w ON w.order_id = o.order_id
LEFT JOIN fulfillment.artifact f ON f.order_id = o.order_id
WHERE o.acceptance_revision = :'revision' AND o.accepted_at >= :'start'::timestamptz AND o.lane = 'live'
ORDER BY o.accepted_at;
