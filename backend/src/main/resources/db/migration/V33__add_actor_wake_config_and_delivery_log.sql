-- WIKI4AI-218 (v rámci 225): prebudenie nečinného agenta a log doručení.
--
-- Dve tabuľky, nie stĺpce na `actors`. Konfigurácia aj log majú vlastnú životnú úroveň:
-- konfigurácia sa mení zriedka a patrí jednému aktérovi, log pribúda pri každom
-- prebudení a rastie donekonečna. Dať ich vedľa seba do jedného radca by znamenalo,
-- že audit doručení rastie v rovnakej tabuľke ako nastavenie, ktoré sa číta pri každom
-- tiknutí scheduleru.
--
-- `webhook_url` na tabuľke `actors` zostáva nedotknutý. Patrí inému príbehu a meniť mu
-- význam by tichou zmenou porušilo pravidlo „iba pridávaj, existujúce polia sa nemenia".
--
-- Time columns are TIMESTAMP without a time zone and map to java.time.LocalDateTime in
-- the entities (SPEC rule 11b). No TIMESTAMPTZ, no Instant — rovnako ako V25 a V30.
--
-- CHECK constraints are declared here AND mirrored as @Check on the entity, because the
-- test profile builds the schema from the entities (Flyway is off on H2). Same
-- arrangement as V25/V30.
--
-- Deliberately NOT a CHECK: `adapter_type`. Karta 225 definuje adaptéry ako moduly —
-- generický webhook, CLI, DSH, Claude Code — a ďalší harness má prísť ako nový modul,
-- nie ako migračné povolenie. Slovník stráže vrstva služieb, kde neznámy typ dostane
-- jasnú chybu namiesto porušenia databázového obmedzenia.
--
-- `outcome` CHECK je naopak zámerne: je to uzatvorená množina výsledkov, kto sa
-- rozhoduje v jednom kóde a ktorej sa rozšírenie musí prejaviť v testoch.

CREATE TABLE actor_wake_configs (
    id BIGSERIAL PRIMARY KEY,
    actor_id BIGINT NOT NULL UNIQUE REFERENCES actors(id) ON DELETE CASCADE,
    adapter_type VARCHAR(32) NOT NULL,
    url_template VARCHAR(512) NOT NULL,
    secret VARCHAR(255),
    params VARCHAR(255),  -- adapter-specific JSON, e.g. {"sessionId":"abc"}; no secrets
    window_minutes INT NOT NULL DEFAULT 10,
    policy_kinds VARCHAR(255),  -- NULL/empty = the card's default set
                                -- 'mention,decision,blocker,handoff,lease_reaped'
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    last_cursor VARCHAR(255),
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT chk_actor_wake_window CHECK (window_minutes BETWEEN 1 AND 1440)
);

CREATE INDEX idx_actor_wake_configs_enabled
    ON actor_wake_configs(enabled, id);

CREATE TABLE wake_deliveries (
    id BIGSERIAL PRIMARY KEY,
    actor_id BIGINT NOT NULL REFERENCES actors(id) ON DELETE CASCADE,
    adapter_type VARCHAR(32) NOT NULL,
    outcome VARCHAR(16) NOT NULL,
    entry_count INT NOT NULL DEFAULT 0,
    streams VARCHAR(128),
    detail VARCHAR(512),
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT chk_wake_delivery_outcome
        CHECK (outcome IN ('sent', 'coalesced', 'busy', 'failed', 'skipped'))
);

CREATE INDEX idx_wake_deliveries_actor_recent
    ON wake_deliveries(actor_id, created_at DESC);
