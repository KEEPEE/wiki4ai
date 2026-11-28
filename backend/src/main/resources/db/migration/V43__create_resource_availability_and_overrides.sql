-- WIKI4AI-251 (MR1): availability schedule + temporary overrides of a resource.
--
-- Aditive: nothing in V1..V42 is touched. `resources` keeps its meaning — a capacity
-- ledger of slots — and gains a sibling table that answers a different question:
-- WHEN is this resource meant to be up. MR1 computes that; it never switches anything.
--
-- Time columns follow SPEC rule 11b: TIMESTAMP without a time zone mapped to
-- java.time.LocalDateTime (override windows are instants, stored UTC), TIME mapped to
-- java.time.LocalTime (the recurring window is a wall-clock time of day, exactly like
-- calendar_events.start_time of V13). No TIMESTAMPTZ, no Instant: the postgres profile
-- on dev runs with ddl-auto: validate and a type mismatch stops the backend at startup.
--
-- The window is deliberately NOT constrained to from_time < to_time. A window whose
-- close is at or before its open crosses midnight (22:00-06:00 is a night shift, not a
-- mistake); the service rejects only from_time == to_time, which is neither.
--
-- The CHECK below is mirrored as @Check on the entity, because the test profile builds
-- the schema from the entities (Flyway is off on H2) and an invariant that only exists
-- in PostgreSQL cannot be tested.
--
-- Two columns of resource_overrides answer two different questions, and reading one as
-- the other is the mistake this note exists to prevent:
--   mode  — the DIRECTION of the exception. 'on' makes the resource available for the
--           window, 'off' takes it away. This is what the schedule computation reads,
--           and it is the field the REST body, the MCP tool, the CLI and the clients all
--           call `mode`.
--   state — whether the exception row is still an open one ('open') or has been closed
--           out ('closed'). It says nothing about availability. MR1 has no operation
--           that closes a row: a window expires by comparison with to_at, with no reaper
--           and no flag, so every row MR1 writes is 'open' and the column is only the
--           activity marker a later story would move.
--
-- `mode` has no DEFAULT on purpose. The direction is the one thing a caller has to
-- state; a default would let "off for maintenance" be forgotten into "on".

CREATE TABLE resource_availability (
    id BIGSERIAL PRIMARY KEY,
    resource_id BIGINT NOT NULL REFERENCES resources(id) ON DELETE CASCADE,
    days VARCHAR(64) NOT NULL,
    from_time TIME NOT NULL,
    to_time TIME NOT NULL,
    tz VARCHAR(64) NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT now(),
    updated_at TIMESTAMP NOT NULL DEFAULT now(),
    CONSTRAINT uq_resource_availability_resource UNIQUE (resource_id),
    CONSTRAINT chk_resource_availability_days CHECK (length(days) > 0)
);

CREATE TABLE resource_overrides (
    id BIGSERIAL PRIMARY KEY,
    resource_id BIGINT NOT NULL REFERENCES resources(id) ON DELETE CASCADE,
    from_at TIMESTAMP NOT NULL,
    to_at TIMESTAMP NOT NULL,
    mode VARCHAR(8) NOT NULL,
    state VARCHAR(8) NOT NULL DEFAULT 'open',
    note VARCHAR(255),
    created_at TIMESTAMP NOT NULL DEFAULT now(),
    CONSTRAINT chk_resource_override_window CHECK (to_at > from_at),
    CONSTRAINT chk_resource_override_mode CHECK (mode IN ('on', 'off')),
    CONSTRAINT chk_resource_override_state CHECK (state IN ('open', 'closed'))
);

-- Two access patterns, both per resource: "the schedule of one resource" (the unique
-- key above serves it) and "overrides of one resource that are not over yet", which is
-- what the schedule computation reads. An override that already ended is history; it is
-- never read again, so the index leads with the resource and carries the expiry.
CREATE INDEX idx_resource_overrides_resource_window ON resource_overrides (resource_id, to_at);
