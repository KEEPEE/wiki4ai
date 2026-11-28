-- WIKI4AI-233: notifikačné kanály s politikou — kanál je konfigurácia, nie konštanta agenta.
--
-- ## Voľba (a): deklarovaný cieľ, nie odosielateľ
-- wiki4ai je zdroj pravdy o tom, KAM má rozhodnutie/otázka ísť a KEDY sa neposiela.
-- Skutočné odoslanie (SMTP/Telegram/Slack socket) robí externý odosielateľ, ktorý si
-- vyzdvihne riadky statusu `pending` z `notifications`. wiki4ai si nepožaduje tajomstvá
-- tretích strán ani sieť — hranice agenta aj testov zostávajú. Akceptácia karty
-- („výmena Telegramu za iný kanál bez zmeny agentov“) je splnená presne týmto:
-- agent volá len notify(kind, text); zmenu kanála robí admin projekt POST-om na
-- notification_channels, agenti sa nemenia.
--
-- ## Tri tabuľky, aditívne
-- - notification_channels: adresát (role owner/director — dve role, ktoré karta menuje;
--   eskalačný aktor projektu je director z WIKI4AI-228) + typ kanála + cieľ (adresa).
--   UNIQUE (project_id, role) — jeden kanál na rolu, výmena kanála je Upsert na tej
--   istej rolí. Dva kanály na rolu by znamenali dve doručenia tej istej udalosti, čo
--   karta zakazuje („jeden kanál, nie dva“).
-- - notification_policies: event_type -> role. UNIQUE (project_id, event_type) —
--   deterministické smerovanie: otázka smerujúca directorovi sa NIKDY nedostane
--   ownerovi, lebo pre ňu nie je druhý riadok.
-- - notifications: outbox. `dedup_key` + UNIQUE (project_id, event_type, dedup_key)
--   (čiastočný index, WHERE dedup_key IS NOT NULL) je vzor WIKI4AI-239: notifikácia
--   sama je pamäť epizódy — dvojité vyhodnotenie tej istej udalosti napíše jeden riadok,
--   nie dva. Služba pravidlo zrkadlí (testovací profil má Flyway vypnuté, index
--   v H2 nevzniká) a stráž je v teste servisy, nie v indexe.
--
-- ## TIMESTAMP, nie TIMESTAMPTZ
-- Rovnaké ako V1..V41: postgres profil beží s ddl-auto=validate a entity majú
-- LocalDateTime. Rebrík: V40 = 236 (WI 6 #1073), V41 = 232/M2 (WI 6 #1077),
-- V42 = 233 (WI 6 #1081, rezervácia PRED prvým commitom, D-104/D-105).

CREATE TABLE notification_channels (
    id BIGSERIAL PRIMARY KEY,
    project_id BIGINT NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
    role VARCHAR(16) NOT NULL CHECK (role IN ('owner', 'director')),
    channel_type VARCHAR(32) NOT NULL,
    target VARCHAR(255) NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMP NOT NULL DEFAULT now(),
    updated_at TIMESTAMP NOT NULL DEFAULT now()
);

CREATE UNIQUE INDEX uq_nc_project_role
    ON notification_channels (project_id, role);

CREATE TABLE notification_policies (
    id BIGSERIAL PRIMARY KEY,
    project_id BIGINT NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
    event_type VARCHAR(64) NOT NULL,
    role VARCHAR(16) NOT NULL CHECK (role IN ('owner', 'director')),
    created_at TIMESTAMP NOT NULL DEFAULT now(),
    CONSTRAINT uq_np_project_event UNIQUE (project_id, event_type)
);

CREATE TABLE notifications (
    id BIGSERIAL PRIMARY KEY,
    project_id BIGINT NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
    work_item_id BIGINT REFERENCES work_items(id) ON DELETE SET NULL,
    event_type VARCHAR(64) NOT NULL,
    role VARCHAR(16) NOT NULL,
    channel_type VARCHAR(32) NOT NULL,
    target VARCHAR(255) NOT NULL,
    body TEXT NOT NULL,
    dedup_key VARCHAR(128),
    status VARCHAR(16) NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'sent')),
    created_at TIMESTAMP NOT NULL DEFAULT now(),
    sent_at TIMESTAMP
);

-- Epizóda žije v kľúči, nie v stave: kým kľúč existuje, druhá notifikácia tej istej
-- udalosti nevznikne. Nová epizóda = nový kľúč (volajúci ho odvodzuje, napr. od
-- začiatku epizódy), preto nič nevyprší a nie čo upratovať.
CREATE UNIQUE INDEX uq_notif_dedup
    ON notifications (project_id, event_type, dedup_key)
    WHERE dedup_key IS NOT NULL;

CREATE INDEX ix_notif_project_status
    ON notifications (project_id, status);
