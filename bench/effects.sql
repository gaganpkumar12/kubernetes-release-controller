WITH matches AS (
  SELECT o.order_id, o.accepted_at, a.completed_at, w.work_id, a.order_id IS NOT NULL AS fulfilled
  FROM orders.orders o
  LEFT JOIN fulfillment.artifact a USING (order_id)
  LEFT JOIN orders.fulfillment_work w USING (order_id)
  WHERE o.lane='live' AND o.order_id LIKE :'prefix' || '%'
), totals AS (
  SELECT count(*) AS accepted,
         count(*) FILTER (WHERE work_id IS NOT NULL) AS enqueued,
         count(*) FILTER (WHERE fulfilled) AS completed,
         count(*) FILTER (WHERE completed_at >= :'started'::timestamptz
                            AND completed_at < :'ended'::timestamptz) AS completed_during_offer,
         count(*) FILTER (WHERE completed_at <= accepted_at + interval '15s') AS completed_within_deadline,
         percentile_cont(0.99) WITHIN GROUP (ORDER BY extract(epoch FROM (completed_at - accepted_at))) AS p99_completion_seconds,
         count(*) FILTER (WHERE accepted_at <= :'midpoint'::timestamptz
                            AND (completed_at IS NULL OR completed_at > :'midpoint'::timestamptz)) AS backlog_at_midpoint,
         count(*) FILTER (WHERE accepted_at <= :'ended'::timestamptz
                            AND (completed_at IS NULL OR completed_at > :'ended'::timestamptz)) AS backlog_at_end
  FROM matches
)
SELECT row_to_json(totals) FROM totals;
