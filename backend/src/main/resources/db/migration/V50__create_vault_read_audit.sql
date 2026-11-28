-- WIKI4AI-264 (P0 bezpečnosť): auditný log čítaní vaultu API tokenom.
--
-- Incident 2026-11-24: agent token (w4a_, actor 5) si cez GET /api/v1/vault/entries/{id}
-- prečítal entry so SSH/sudo heslom hostiteľa a prihlásil sa SSH. Otázka „kto aké entry
-- čítal" nemala kam odpovedať — api_tokens.last_used_at hovorí, že token niečo robil,
-- nie ČO. Bez tohto logu je aj dodatočná analýza incdentu nemožná: pravidlo D-67 bolo
-- inštrukcia a nikto nevidel, že sa porušila.
--
-- Táto tabela je LOG, nie rozhodnutie. Žiadny kód na jej riadkoch nekonštruuje akciu —
-- rovnako ako resource_action_results (V47) je to dôkaz, nie spúšťač.
--
-- Píše sa LEN pre čítania API tokenom (w4a_). Čítania ľudskou session (JWT) sa neauditujú
-- zámerne: frontend číta zoznam entries pri každom otvorení vault stránky, audit by rástl
-- nad všetky hranice a incidentská otázka znie „čo čítali AGENTY". Hranica je tá istá,
-- ktorú drží VaultScopeAuthorizationManager: detail je w4a_ token.
--
-- `granted` rozlišuje dve veci, ktoré sa v logu nesmú zliesť: agentovi POVOLENÉ čítanie
-- (granted=true) a agentov POKUS o entry mimo jeho scope (granted=false, entry_id je
-- pokus, nie odovzdaný obsah). Forenzika incdentu sa pýta práve na pokusy.
--
-- `entry_id` je nullable: audit zoznamu/vyhľadávania/exportu bez jedinej scoped entry
-- musí mať riadok, inak „agent čítal zoznam" zmizne z logu práve vtedy, keď bol výsledok
-- prázdny. `sensitive` zaznamenáva príznak entry v čase čítania (V51), aby sa dal
-- zistiť aj dodatočne dotaz „kto kedy čítal citlivé entry" bez inbox-notifikácie —
-- notifikácia je follow-up, lebo inboxové streamy (WIKI4AI-245) sú viazané na work
-- items a vault čítanie work item nie je.
--
-- `actor_id`/`token_id` sú nullable s ON DELETE SET NULL: audit musí prežiť revokáciu
-- tokenu aj archiváciu actora — mazať dôkazy revokáciou je presne tá trieda straty,
-- ktorú V18 (revocable tokens) zavrela na druhej strane. `user_id` NOT NULL s CASCADE:
-- audit bez vlastníka vaultu nemá zmysel a používateľský account sa v tejto inštalácii
-- nemaže bez revokácie tokenov.
--
-- Časové stĺpce nasledujú SPEC pravidlo 11b: TIMESTAMP bez časovej zony mapovaný na
-- java.time.LocalDateTime — žiadne TIMESTAMPTZ, žiadny Instant, rovnako ako V25, V30,
-- V41, V47. postgres profil beží s ddl-auto: validate a nesúlad typov zastaví backend
-- pri štarte.
--
-- `operation` má CHECK a CHECK je zrkadlený aj ako @Check na entite, lebo testovací
-- profil stavia schému z entít (Flyway je na H2 vypnutý) — usporiadanie z V25, V30,
-- V41, V45, V47. Slovník je uzavretý: len štyri hodnoty, ktoré VaultController skutočne
-- audituje (detail/list/search/export); prijať piatu bez napísaného pravidla by bola
-- tá istá tichá diera, ktorú V41 zavrela pre actor_events.
--
-- Ladder (D-104, D-105): frontier bol V49 (WIKI4AI-238 zvyšok, auto approval policy,
-- v maini).
-- V50 je rezervovaná na work iteme WIKI4AI-264 PRED prvým commitom, ktorý ju nesie, a to
-- spolu s V51 (príznak `sensitive` na vault_entries) v tom istom MR. Ďalšie voľné číslo
-- je V52. Testy bežia na H2 s vypnutým Flyway; vykonáva ich len pipeline (migrate-postgres, D-106).

CREATE TABLE vault_read_audit (
    id BIGSERIAL PRIMARY KEY,
    actor_id BIGINT REFERENCES actors(id) ON DELETE SET NULL,
    token_id BIGINT REFERENCES api_tokens(id) ON DELETE SET NULL,
    user_id BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    entry_id BIGINT REFERENCES vault_entries(id) ON DELETE SET NULL,
    operation VARCHAR(16) NOT NULL,
    granted BOOLEAN NOT NULL DEFAULT TRUE,
    sensitive BOOLEAN,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT ck_vault_read_audit_operation CHECK (operation IN ('detail','list','search','export'))
);

-- Dva prístupové vzory, jeden index na každý: „čítania jedného actora, od najnovšieho"
-- (forenzika: čo urobil tento agent) a „čítania jednej entry, od najnovšieho" (forenzika:
-- kto siahol na túto entry). Rovnaký tvar ako idx_resource_action_results_resource_recent
-- (V47): index vedie subjektom a nesie čas, pretože otázka je vždy „kto/čo posledne".
CREATE INDEX idx_vault_read_audit_actor_recent ON vault_read_audit (actor_id, created_at);
CREATE INDEX idx_vault_read_audit_entry_recent ON vault_read_audit (entry_id, created_at);
