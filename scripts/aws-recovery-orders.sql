SELECT o.order_id, o.accepted_at, o.request_fingerprint,
       w.work_id, f.completed_at, f.revision, f.claim_generation
FROM orders.orders o
LEFT JOIN orders.fulfillment_work w USING (order_id)
LEFT JOIN fulfillment.artifact f
  ON f.order_id = o.order_id AND f.completed_at < :'until'::timestamptz
WHERE o.accepted_at >= :'since'::timestamptz AND o.accepted_at < :'until'::timestamptz
ORDER BY o.order_id;
