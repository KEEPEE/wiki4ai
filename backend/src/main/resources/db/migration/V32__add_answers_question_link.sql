-- WIKI4AI-246: an answer is a decision that names the question it answers.
--
-- The link is a column, not a key inside the payload JSON. Two reasons, both measured
-- on this schema: the open-questions list is served instance-wide (GET
-- /projects/{id}/questions?state=open), and a JSON blob stored as TEXT cannot be
-- indexed for that lookup in a way that survives both Postgres and H2. And a real
-- column keeps the rule that answering never rewrites the question: the answer is a
-- new row pointing at the old one.
--
-- ON DELETE SET NULL, not CASCADE: deleting a comment must not silently delete the
-- record of what was decided.
ALTER TABLE work_item_comments
    ADD COLUMN answers_question_id BIGINT REFERENCES work_item_comments (id) ON DELETE SET NULL;

CREATE INDEX idx_wic_answers_question ON work_item_comments (answers_question_id);
