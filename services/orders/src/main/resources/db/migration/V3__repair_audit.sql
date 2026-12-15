CREATE TABLE orders.repair_event (
    repair_id uuid PRIMARY KEY,
    order_id varchar(128) NOT NULL UNIQUE REFERENCES orders.orders(order_id),
    reason varchar(300) NOT NULL,
    actor text NOT NULL,
    original_effect text NOT NULL CHECK (original_effect = 'WORK_AND_ARTIFACT_MISSING'),
    new_work_id uuid NOT NULL UNIQUE REFERENCES orders.fulfillment_work(work_id),
    repaired_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
