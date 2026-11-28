-- WIKI4AI-232: hlásenia zdravia agentov a záznamy upozornení.
--
-- Dve tabuľky: `actor_events` je surový fakt, ktorý adaptér harnessu vidí vo
-- vlastných logoch (zlyhaný ťah, vyčerpaný kontext, zlyhaná kompakcia, zlyhaný
-- subagent, zaseknutá relácia); `actor_alerts` je rozhodnutie, ktoré z toho vyplynulo.
-- Nie sú stĺpcami na `actors`: heartbeat (V17) odpovedá „je živý", runtime profil (V39)
-- „kde beží" — obe majú jednu aktuálnu hodnotu, zatiaľčo pád sa dá predvídať len zo
-- SEKVENCIE (dve zlyhané kompaktičky za sebou).
--
-- Time columns are TIMESTAMP without a time zone, mapped to LocalDateTime (SPEC rule
-- 11b) — no TIMESTAMPTZ, no Instant, same as V25, V30 and V33.
--
-- `event_type` má CHECK, na rozdiel od `adapter_type` (V33) či `harness_type` (V39).
-- Tie dve sú otvorené slovníky cudzích systémov, kde nový prvok znamená nový modul.
-- Slovník zdravia je uzavretý: každá hodnota má pravidlo, ktoré na ňu reaguje, takže
-- prijať nový reťazec bez napísaného pravidla je presne tá tichá diera, ktorú táto
-- karta zaviera. CHECK je zrkadlený aj ako @Check na entite, lebo testovací profil
-- stavia schému z entít (Flyway je na H2 vypnutý) — usporiadanie z V25 a V30.
--
-- `context_pct` je stĺpec, nie jsonb blob. Karta navrhovala `payload jsonb`, ale
-- jediné číslo, ktoré sa počítava, je percento kontextu; sčítať „koľkokrát zlyhala
-- kompakcia" cez blob znamená textové hľadanie namiesto indexovaného stĺpca.
--
-- Ladder (D-104, D-105): V34 (!65), V35 (!72), V36 (!85), V37 (!90), V38, V39
-- (WIKI4AI-224) a V40 = 236 label→native (!101, WI 6 comment 1073 — prvá Java
-- migrácia) sú v maine. Toto je V41, rezervované na work iteme 6 ako comment id 1077
-- PRED prvým commitom, ktorý ho nesie. Poradie nie je kozmetické: Flyway beží s
-- outOfOrder=false, takže V41 mohla vzniknúť až keď je V40 v maine. Testy bežia na H2
-- s vypnutým Flyway; vykonáva ich len pipeline (migrate-postgres, D-106).

CREATE TABLE actor_events (
    id BIGSERIAL PRIMARY KEY,
    actor_id BIGINT NOT NULL REFERENCES actors(id) ON DELETE CASCADE,
    event_type VARCHAR(32) NOT NULL,
    context_pct INT,
    detail VARCHAR(512),
    session_ref VARCHAR(128),
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT ck_actor_events_type CHECK (event_type IN ('turn_error','context_usage','compaction_failed','subagent_failed','stuck')),
    CONSTRAINT ck_actor_events_context_pct CHECK (context_pct IS NULL OR context_pct BETWEEN 0 AND 100)
);

-- Chronologická postupnosť jedného aktéra je to, čo číta pravidlo aj strážny pes.
-- Rovnaký tvar indexu ako idx_wake_deliveries_actor_recent z V33.
CREATE INDEX idx_actor_events_actor_recent
    ON actor_events(actor_id, created_at DESC);

CREATE TABLE actor_alerts (
    id BIGSERIAL PRIMARY KEY,
    actor_id BIGINT NOT NULL REFERENCES actors(id) ON DELETE CASCADE,
    rule_key VARCHAR(64) NOT NULL,
    detail VARCHAR(512) NOT NULL,
    resolved BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_actor_alerts_actor_recent
    ON actor_alerts(actor_id, created_at DESC);
