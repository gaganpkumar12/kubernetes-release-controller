SELECT e.event_id, e.release_id, e.event_type, e.occurred_at, e.actor, e.details
FROM audit_event e
WHERE e.occurred_at >= :'since'::timestamptz AND e.occurred_at < :'until'::timestamptz
ORDER BY e.event_id;
