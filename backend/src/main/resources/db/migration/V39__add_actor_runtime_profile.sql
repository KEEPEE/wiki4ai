-- WIKI4AI-224: runtime profile of an agent — the register of its running environment.
--
-- Six additive columns on the `actors` table of V15, plus one named CHECK. No table is
-- created, no row is rewritten, so the file runs both on a database built from zero and
-- on one that already applied V38, which is the head of the ladder in main today.
--
-- The migration ladder (D-104, D-105): V34 = 236 layer 1 (MR !65, WI 6 comment 1000),
-- V35 = 213 (MR !72, WI 6 comments 1014/1015), V36 = 236 layer 2 (MR !85, WI 6 comment
-- 1038), V37 = wake secret encryption (MR !90, WI 104, WI 6 comment 1052) and V38 = WI 30
-- (WI 6 comment 1059) are all in main. This is V39, reserved on work item 6 as comment id
-- 1069 BEFORE the first commit carrying it. The number is not cosmetic and neither is the
-- order: Flyway runs with outOfOrder=false, so V39 could only be written once V37 and V38
-- had landed — the ladder arrived as !65 → !72 → !85 → !90 → !94, and this file sits on
-- top of it.
--
-- What these columns are NOT: they are not a heartbeat and not a liveness state. Presence
-- (V17) and the wake configuration (V33) stay exactly as they are. This is only what an
-- agent says about the environment it runs in.
--
-- `capacity` is the only NOT NULL column and the only invariant: an agent that can hold
-- zero concurrent work is not describable, so >= 1. The CHECK is declared here AND
-- mirrored as @Check on the Actor entity, because the test profile builds its schema from
-- the entities (Flyway is off on H2) and an invariant that exists only in PostgreSQL
-- cannot be tested. Same arrangement as V25 and V30. Its DEFAULT 1 is why no backfill
-- UPDATE is needed: a row that predates this migration gets a value, and an INSERT from
-- an image that never names the column — a rolled-back image — still lands.
--
-- `harness_type` deliberately has NO CHECK and no enum anywhere in the domain model. The
-- vocabulary of harnesses is not closed: a new harness arrives as a new value, not as a
-- migration. The same decision V33 records for `adapter_type`.
--
-- No time column here. Where this project has one it is TIMESTAMP without a time zone
-- mapped to java.time.LocalDateTime (SPEC rule 11b); V39 adds none.
--
-- Tests run on H2 with Flyway disabled, so this file is normally executed only by the
-- pipeline on dev. ActorRuntimeProfileMigrationTest replays it here in both revisions —
-- from zero, and on a database that already ran the ladder up to V36 — because editing an
-- applied migration fails the next start with a checksum mismatch and nothing else can
-- see it.

ALTER TABLE actors ADD COLUMN harness_type VARCHAR(64);
ALTER TABLE actors ADD COLUMN endpoint VARCHAR(512);
ALTER TABLE actors ADD COLUMN model VARCHAR(128);
ALTER TABLE actors ADD COLUMN context_window INTEGER;
ALTER TABLE actors ADD COLUMN capacity INTEGER NOT NULL DEFAULT 1;
ALTER TABLE actors ADD COLUMN session_ref VARCHAR(128);

ALTER TABLE actors ADD CONSTRAINT chk_actors_capacity CHECK (capacity >= 1);
