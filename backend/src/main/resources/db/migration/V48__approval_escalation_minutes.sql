-- WIKI4AI-238 (M1, reservation WI 6 comments 1117/1133): the per-project escalation
-- budget N for the director -> owner stage of an undecided approval_request.
--
-- NULL means "no per-project value": the configured default
-- (wiki4ai.escalation.approval-minutes, application.yml) decides. The budget is
-- configuration data, not a domain constant — the right N depends on how fast the
-- project's director answers, and retuning it must not need a release.
--
-- The deadline itself is NOT a column: it is the optional 'deadline' key of the
-- approval_request comment payload (same key as 'question', WIKI4AI-246), stored
-- in the payload TEXT of V22. This migration adds exactly one column.
--
-- Idempotent by construction: ADD COLUMN IF NOT EXISTS carries the CHECK inline,
-- so a second application of this file is a no-op — no duplicate column, no
-- duplicate constraint.

ALTER TABLE project_escalation_policy
    ADD COLUMN IF NOT EXISTS approval_escalation_minutes INTEGER
        CHECK (approval_escalation_minutes IS NULL OR approval_escalation_minutes > 0);
