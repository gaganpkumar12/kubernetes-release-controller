CREATE SCHEMA orders;
CREATE SCHEMA fulfillment;

CREATE TABLE orders.orders (
    order_id varchar(128) PRIMARY KEY,
    request_fingerprint char(64) NOT NULL,
    contract_version integer NOT NULL CHECK (contract_version > 0),
    items jsonb NOT NULL,
    accepted_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    acceptance_revision text NOT NULL,
    lane text NOT NULL CHECK (lane IN ('live', 'probe')),
    expected_worker_revision text,
    CHECK ((lane = 'probe') = (expected_worker_revision IS NOT NULL))
);

CREATE TABLE orders.fulfillment_work (
    work_id uuid PRIMARY KEY,
    order_id varchar(128) NOT NULL UNIQUE REFERENCES orders.orders(order_id),
    contract_version integer NOT NULL CHECK (contract_version > 0),
    lane text NOT NULL CHECK (lane IN ('live', 'probe')),
    expected_worker_revision text,
    status text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'CLAIMED', 'COMPLETED')),
    claim_owner text,
    claim_revision text,
    generation bigint NOT NULL DEFAULT 0 CHECK (generation >= 0),
    lease_until timestamptz,
    completed_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CHECK ((lane = 'probe') = (expected_worker_revision IS NOT NULL)),
    CHECK (status <> 'CLAIMED' OR (claim_owner IS NOT NULL AND claim_revision IS NOT NULL AND lease_until IS NOT NULL)),
    CHECK ((status = 'COMPLETED') = (completed_at IS NOT NULL))
);

CREATE INDEX fulfillment_work_live_claim
    ON orders.fulfillment_work (created_at, work_id)
    WHERE lane = 'live' AND status <> 'COMPLETED';

CREATE INDEX fulfillment_work_probe_claim
    ON orders.fulfillment_work (expected_worker_revision, created_at, work_id)
    WHERE lane = 'probe' AND status <> 'COMPLETED';

CREATE TABLE fulfillment.artifact (
    order_id varchar(128) PRIMARY KEY REFERENCES orders.orders(order_id),
    work_id uuid NOT NULL UNIQUE REFERENCES orders.fulfillment_work(work_id),
    claim_generation bigint NOT NULL,
    revision text NOT NULL,
    lane text NOT NULL CHECK (lane IN ('live', 'probe')),
    completed_at timestamptz NOT NULL
);
