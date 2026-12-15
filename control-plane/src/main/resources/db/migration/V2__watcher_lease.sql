CREATE TABLE watcher_lease (
    environment text NOT NULL,
    cell_id text NOT NULL,
    owner uuid NOT NULL,
    lease_until timestamptz NOT NULL,
    PRIMARY KEY (environment, cell_id)
);
