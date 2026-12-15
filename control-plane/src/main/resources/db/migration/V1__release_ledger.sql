CREATE TABLE gate_policy_version (
    version text PRIMARY KEY,
    checksum text NOT NULL,
    definition jsonb NOT NULL
);
INSERT INTO gate_policy_version VALUES
    ('standard-v1', 'standard-v1/30s-3-95-99', '{"windowSeconds":30,"passingWindows":3,"missingTimeoutSeconds":600,"minimumHttp":500,"minimumBusiness":100,"severeBusinessRate":0.95,"passBusinessRate":0.99,"httpErrorRate":0.005,"httpErrorDelta":0.003,"p95Millis":250,"p95Relative":1.25}'),
    ('benchmark-v1', 'benchmark-v1/30s-180-95-99', '{"windowSeconds":30,"passingWindows":180,"missingTimeoutSeconds":600,"minimumHttp":500,"minimumBusiness":100,"severeBusinessRate":0.95,"passBusinessRate":0.99,"httpErrorRate":0.005,"httpErrorDelta":0.003,"p95Millis":250,"p95Relative":1.25}');

CREATE TABLE release_intent (
    release_id uuid PRIMARY KEY,
    environment text NOT NULL,
    cell_id text NOT NULL,
    application text NOT NULL,
    actor text NOT NULL,
    policy_version text NOT NULL REFERENCES gate_policy_version,
    intent jsonb NOT NULL,
    status text NOT NULL,
    active boolean NOT NULL DEFAULT true,
    expected_revert_sha text,
    created_at timestamptz NOT NULL,
    changed_at timestamptz NOT NULL
);
CREATE UNIQUE INDEX one_active_release_per_cell ON release_intent (environment, cell_id) WHERE active;
CREATE INDEX release_history_target ON release_intent (environment, cell_id, application, created_at DESC);

CREATE TABLE release_artifact (
    release_id uuid NOT NULL REFERENCES release_intent,
    purpose text NOT NULL CHECK (purpose IN ('candidate', 'previous', 'rollback')),
    digest text NOT NULL CHECK (digest ~ '^sha256:[0-9a-f]{64}$'),
    PRIMARY KEY (release_id, purpose)
);

CREATE TABLE rollout_observation (
    release_id uuid NOT NULL REFERENCES release_intent,
    resource_uid text NOT NULL,
    resource_version text NOT NULL,
    observed_at timestamptz NOT NULL,
    snapshot jsonb NOT NULL,
    PRIMARY KEY (release_id, resource_uid, resource_version)
);

CREATE TABLE gate_stage (
    release_id uuid NOT NULL REFERENCES release_intent,
    weight int NOT NULL CHECK (weight IN (5, 25, 100)),
    binding jsonb NOT NULL,
    run_uid text NOT NULL,
    rollout_uid text NOT NULL,
    generation bigint NOT NULL CHECK (generation > 0),
    started_at timestamptz NOT NULL,
    observed_at timestamptz NOT NULL,
    verified_since timestamptz,
    unavailable_since timestamptz,
    previous_decision jsonb,
    terminal_decision jsonb,
    PRIMARY KEY (release_id, weight),
    UNIQUE (run_uid)
);

CREATE TABLE evidence_window (
    release_id uuid NOT NULL,
    weight int NOT NULL,
    generation bigint NOT NULL,
    window_start timestamptz NOT NULL,
    window_end timestamptz NOT NULL,
    recorded_at timestamptz NOT NULL,
    evidence jsonb NOT NULL,
    decision jsonb NOT NULL,
    PRIMARY KEY (release_id, weight, generation, window_end),
    FOREIGN KEY (release_id, weight) REFERENCES gate_stage
);

CREATE TABLE probe_attempt (
    release_id uuid NOT NULL,
    weight int NOT NULL,
    run_uid text NOT NULL,
    cohort text NOT NULL CHECK (cohort IN ('canary','stable')),
    slot timestamptz NOT NULL,
    order_id text NOT NULL UNIQUE,
    attempted_at timestamptz NOT NULL,
    deadline timestamptz NOT NULL,
    dispatched boolean NOT NULL DEFAULT false,
    result text CHECK (result IN ('COMPLETED','TIMED_OUT','WRONG_REVISION','UNAVAILABLE')),
    observed jsonb,
    PRIMARY KEY (release_id, weight, cohort, slot),
    FOREIGN KEY (release_id, weight) REFERENCES gate_stage
);
CREATE INDEX pending_probes ON probe_attempt (deadline) WHERE result IS NULL;
CREATE INDEX probe_matured ON probe_attempt (release_id, weight, run_uid, cohort, deadline);

CREATE TABLE audit_event (
    event_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    release_id uuid NOT NULL REFERENCES release_intent,
    occurred_at timestamptz NOT NULL,
    actor text NOT NULL,
    event_type text NOT NULL,
    details jsonb NOT NULL
);
CREATE INDEX audit_release_events ON audit_event (release_id, event_id);
CREATE FUNCTION require_append_only() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'release audit is append-only';
END;
$$;
CREATE TRIGGER audit_append_only BEFORE UPDATE OR DELETE OR TRUNCATE ON audit_event
FOR EACH STATEMENT EXECUTE FUNCTION require_append_only();
