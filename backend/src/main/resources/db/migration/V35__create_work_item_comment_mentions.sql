-- WIKI4AI-213: @mention v komentári sa nedoručí spomenutému aktérovi, ak úloha nie je jeho.
--
-- Do tejto migrácie o mentionoch nebolo nič: nie je tabela, nie je stĺpec, nie je "@name"
-- syntax. mention stream v ActorInboxService vyberá handoff komentáre s payload "to_handle"
-- a len z úloh, ktoré má aktér vo svojom dosahu (priradené alebo vytvorené). Nahlásená
-- chyba je presne ten priesečník: komentár s @handle na úlohe, ktorú spomenutý aktér
-- nemá priradenú, sa do jeho inboxu nikdy nedostane.
--
-- Teda: bez tabely by delivery znamenala LIKE scan cez payload cez celú tabuľku
-- komentárov pri každom poll-i inboxu. S touto tabelou je poll jeden indexovaný dotaz
-- na (actor_id, comment_id) — rovnaký kľúčový tvar ako ostatné streamy inboxu.
--
-- Time columns are TIMESTAMP without a time zone and map to java.time.LocalDateTime
-- in the entity (SPEC rule 11b). No TIMESTAMPTZ, no Instant — rovnako ako V25/V30/V33/V34.
--
-- UNIQUE je deklarovaný tu AJ zrkadlený na entite (@UniqueConstraint), lebo testovací
-- profil stavia schému z entít (Flyway je na H2 vypnutý). Rovnaké usporiadanie ako
-- V25/V30/V33/V34.
--
-- Aditívne: žiadna existujúca tabela sa nemení, žiadne existujúce pole sa nemení,
-- žiadne DML. Pozície cursoru inboxu ("mention:<id>") ostávajú nad comment_id,
-- takže existujúce cursory nepotrebujú prechod.

CREATE TABLE work_item_comment_mentions (
    id BIGSERIAL PRIMARY KEY,
    comment_id BIGINT NOT NULL REFERENCES work_item_comments(id) ON DELETE CASCADE,
    work_item_id BIGINT NOT NULL REFERENCES work_items(id) ON DELETE CASCADE,
    actor_id BIGINT NOT NULL REFERENCES actors(id) ON DELETE CASCADE,
    -- Handle as it appeared in the text. Redundant with actor_id on purpose: when an
    -- actor is renamed or deleted, the row still says what the author wrote.
    handle VARCHAR(64) NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_work_item_comment_mentions UNIQUE (comment_id, actor_id)
);

-- The inbox poll of the mentioned actor: "every mention of me with comment id above the
-- cursor, oldest first". Without this index the poll scans the table, and the table
-- grows with every comment that names an actor.
CREATE INDEX idx_wic_mentions_actor_comment
    ON work_item_comment_mentions(actor_id, comment_id);

-- The other direction, "who was named by this comment", is what the write path needs
-- to keep the UNIQUE constraint cheap and to make a retraction auditable.
CREATE INDEX idx_wic_mentions_comment
    ON work_item_comment_mentions(comment_id);
