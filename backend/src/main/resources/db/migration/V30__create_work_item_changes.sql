-- WIKI4AI-230: work item ↔ MR/PR (review a merge workflow).
--
-- Jeden riadok = jedna zmena (MR/PR) jedného work itemu. Work item preto vie povedať
-- „2 MR, CI zelené, review OK → pripravené na merge v poradí !6 → !7" bez toho, aby
-- to niekto zisťoval ručne cez GitLab API. Riadky sú fakt; pohľad `changes[]` na work
-- iteme sa z nich iba skladá.
--
-- Time columns are TIMESTAMP without a time zone and map to java.time.LocalDateTime
-- in the entities (SPEC rule 11b). No TIMESTAMPTZ, no Instant: the postgres profile on
-- dev runs with ddl-auto: validate and a type mismatch stops the backend at startup.
-- Same rule as V25.
--
-- CHECK constraints are declared here AND mirrored as @Check on the entity, because the
-- test profile builds the schema from the entities (Flyway is off on H2) and an
-- invariant that only exists in PostgreSQL cannot be tested. Same arrangement as V25.
--
-- Deliberately NOT a CHECK: `provider`, `state`, `ci_status`. The card says other VCS
-- providers arrive as plugins, so pinning the vocabulary here would be a wall that the
-- next adapter has to break. The vocabulary is documented in WorkItemChange and
-- validated in the service layer, where an unknown value is a clear error instead of a
-- database constraint violation. `has_conflicts` and `behind_main` are the two columns
-- whose range is a real invariant, so those do get a CHECK.

CREATE TABLE work_item_changes (
    id BIGSERIAL PRIMARY KEY,
    work_item_id BIGINT NOT NULL REFERENCES work_items(id) ON DELETE CASCADE,

    -- 'gitlab' | 'github' today, extensible by plugin. Lowercase, no aliases: the
    -- adapter that writes a row owns the spelling.
    provider VARCHAR(32) NOT NULL,
    -- Provider-scoped project identifier: path ('services/wiki4ai') or numeric id, as
    -- the adapter reports it. Kept as text because GitLab addresses projects by path
    -- in URLs and by id in the API, and a workflow that mixes both must not lose one.
    project_ref VARCHAR(128) NOT NULL,
    -- MR/PR number inside the project (!6, #123). Numeric in both providers.
    iid BIGINT NOT NULL,
    url VARCHAR(512),
    branch VARCHAR(128),
    target_branch VARCHAR(128) NOT NULL DEFAULT 'main',

    -- Mirrored state of the change, written by the adapter, never by hand.
    state VARCHAR(32) NOT NULL DEFAULT 'opened',
    ci_status VARCHAR(32) NOT NULL DEFAULT 'unknown',
    has_conflicts BOOLEAN NOT NULL DEFAULT FALSE,
    behind_main INTEGER NOT NULL DEFAULT 0,

    -- Stacked MRs: the change that must merge first. Self-reference, so the order
    -- !6 → !7 is data and not a convention someone remembers.
    depends_on_change_id BIGINT REFERENCES work_item_changes(id) ON DELETE SET NULL,

    created_at TIMESTAMP NOT NULL DEFAULT now(),
    updated_at TIMESTAMP NOT NULL DEFAULT now(),

    -- One row per change. An adapter that re-reads the same MR updates this row
    -- instead of inserting a second one; without this key the "2 MR" count would be
    -- a count of polls.
    CONSTRAINT uq_wic_provider_project_iid UNIQUE (provider, project_ref, iid),
    CONSTRAINT chk_wic_behind_nonneg CHECK (behind_main >= 0),
    -- A change may not depend on itself. Longer cycles are rejected in the service,
    -- where the whole chain is visible; a DB constraint cannot see them without a
    -- recursive check that PostgreSQL would have to run on every write.
    CONSTRAINT chk_wic_no_self_dependency CHECK (depends_on_change_id IS NULL OR depends_on_change_id <> id)
);

-- The read path of the card is "give me the changes of this work item, in stack order".
CREATE INDEX idx_wic_work_item ON work_item_changes (work_item_id, depends_on_change_id);
-- The adapter's upsert key lookup when it polls a provider.
CREATE INDEX idx_wic_provider_project ON work_item_changes (provider, project_ref);

-- D-99 (WI 6 #893): a project may require that a change's base is up to date before
-- the change counts as mergeable. Default FALSE — the calculator reports a stale base
-- (behind_main above) and lets it through, which is the behaviour the tests pin.
--
-- This column rides inside V30 on purpose. The code that reads it merges with V30, and
-- a separate number (V33) would sit numerically above V31 (228) and V32 (229) while
-- merging before them — Flyway with out-of-order=false refuses exactly that at node
-- start. Integer ladder, no gaps, no out-of-order: the ladder is what the runbook and
-- D-97 treat as locked.
ALTER TABLE projects
    ADD COLUMN require_up_to_date_base BOOLEAN NOT NULL DEFAULT FALSE;
