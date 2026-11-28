-- WIKI4AI-236: natívne závislosti work itemov a kampane.
--
-- Karta chce zásobník, v ktorom úloha s nesplnenou závislosťou nedá sa dať do
-- 'ready' ani claimnúť, a kampane (skupiny položiek naprieč projektmi) s vlastnou
-- závislosťou na inej kampani. Do 236 žili závislosti len ako labely 'after:<ref>'
-- (WIKI4AI-244) — tie ostávajú nedotknuté a spätné kompatibilné; táto migrácia
-- pridáva natívny pár, ktorý platí pri ready/claim, nie len pri scane fronty.
--
-- Time columns are TIMESTAMP without a time zone and map to java.time.LocalDateTime
-- in the entities (SPEC rule 11b). No TIMESTAMPTZ, no Instant — rovnako ako V25/V30/V33.
--
-- CHECK a UNIQUE sú deklarované tu AJ zrkadlene na entitách (@Check,
-- @UniqueConstraint), lebo testovací profil stavia schému z entít (Flyway je na H2
-- vypnutý). Rovnaké usporiadanie ako V25/V30/V33.
--
-- Cykly nekontroluje databáza — rekurzívny closure nie je prenosný medzi H2 a
-- Postgres bez WITH RECURSIVE rozdielov; stráž je vrstva služieb (WorkItemDependencyService),
-- kde neplatný pár dostane jasnú 409 s výpisom namiesto porušenia obmedzenia.

CREATE TABLE work_item_dependencies (
    id BIGSERIAL PRIMARY KEY,
    work_item_id BIGINT NOT NULL REFERENCES work_items(id) ON DELETE CASCADE,
    depends_on_item_id BIGINT NOT NULL REFERENCES work_items(id) ON DELETE CASCADE,
    created_by_actor_id BIGINT REFERENCES actors(id) ON DELETE SET NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_work_item_dependencies UNIQUE (work_item_id, depends_on_item_id),
    CONSTRAINT chk_work_item_dependency_not_self CHECK (work_item_id <> depends_on_item_id)
);

-- Druhý smer dotazu ("kto čaká na mňa") a scany blokovaných položiek.
CREATE INDEX idx_work_item_dependencies_target
    ON work_item_dependencies(depends_on_item_id);

CREATE TABLE campaigns (
    id BIGSERIAL PRIMARY KEY,
    name VARCHAR(255) NOT NULL UNIQUE,
    created_by_user_id BIGINT REFERENCES users(id) ON DELETE SET NULL,
    created_by_actor_id BIGINT REFERENCES actors(id) ON DELETE SET NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE campaign_items (
    id BIGSERIAL PRIMARY KEY,
    campaign_id BIGINT NOT NULL REFERENCES campaigns(id) ON DELETE CASCADE,
    work_item_id BIGINT NOT NULL REFERENCES work_items(id) ON DELETE CASCADE,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_campaign_items UNIQUE (campaign_id, work_item_id)
);

-- "Je táto položka v nejakej kampani?" je dotaz, ktorý robí gate pri každom
-- ready/claim; bez indexu by rástol s počtom členstiev.
CREATE INDEX idx_campaign_items_item
    ON campaign_items(work_item_id);

CREATE TABLE campaign_dependencies (
    id BIGSERIAL PRIMARY KEY,
    campaign_id BIGINT NOT NULL REFERENCES campaigns(id) ON DELETE CASCADE,
    depends_on_campaign_id BIGINT NOT NULL REFERENCES campaigns(id) ON DELETE CASCADE,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_campaign_dependencies UNIQUE (campaign_id, depends_on_campaign_id),
    CONSTRAINT chk_campaign_dependency_not_self CHECK (campaign_id <> depends_on_campaign_id)
);
