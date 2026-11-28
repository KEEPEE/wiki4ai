-- WIKI4AI-251 (časť E, referenčný adaptér): výsledky akcií, ktoré adaptér vykonal.
--
-- Aditívne. V1..V46 sa nemenia. V45 publikuje deklaráciu („pri otvorení okna urob WoL“)
-- a GET /api/v1/resources/due-actions hovorí adaptéru, čo má práve teraz spustiť. Tomu
-- chýbala druhá polovica okruhu: nikde nebol záznam o tom, čo sa na hostiteľovi SKUTOČNE
-- stalo. Bez neho je due-actions otázka bez odpovede — operátor vidí, že wiki niečo
-- deklaroval, a nevidí, či to niekto vykonal, odmietol alebo zopakoval.
--
-- Táto tabela je LOG, nie deklarácia. Riadok píše ADAPTÉR o svojom výkone; wiki ho iba
-- perzistuje a zobrazí. Wiki na základe neho nerobí nič — žiadny kód tu nekonsumuje
-- status a nadväzuje naň akciu. To je tá istá hranica ako vo V45: wiki publikuje a
-- zaznamenáva, vykonáva cudzí adaptér s vlastnými kredenciálmi.
--
-- Smer (`direction`) je 'start'/'stop' — tá istá abeceda ako v resource_actions (V45),
-- nie `on_start`/`on_stop` z API tela. API hovorí slovníkom karty, ktorým adaptér akciu
-- čítal z due-actions; schéma hovorí slovníkom, ktorý už v tejto databáze pre ten istý
-- pojem existuje. Preklad je na jednom mieste (ResourceActionResultService), a práve
-- preto, že existuje jeden, sa nemôže rozísť v dvoch kópiách.
--
-- `status` má CHECK, lebo každá hodnota má napísané pravidlo, čo znamená: 'ok' = vykonané,
-- 'failed' = adaptér sa o to pokúsil a zlyhal, 'skipped_allowlist' = adaptér odmietol,
-- lebo príkaz nie je v JEGO allowliste na tom hostiteľovi (nie chyba — bezpečnostné
-- rozhodnutie hostiteľa), 'skipped_duplicate' = hranica už bola spracovaná (adaptér beží
-- z cronu po 5 min, okno due-actions je ±2 min, takže tá istá hranica sa vidí dvakrát).
-- Štvrtý status bez CHECK by znamenal riadok, ktorému nikto neverí.
--
-- `boundary_at` je hranica z due-actions (`at` v API), nie čas zápisu. Práve ona je
-- identita udalosti: adaptér deduplikuje podľa nej, nie podľa toho, kedy sa mu spustil
-- timer. `created_at` je čas, kedy wiki riadok prijal — dve rôzne veci, preto dva stĺpce.
--
-- ŽIADNY UNIQUE(RESOURCE_ID, DIRECTION, BOUNDARY_AT): log smie obsahovať dve položky tej
-- istej hranice práve preto, lebo `skipped_duplicate` je jeden zo statusov. Dva riadky
-- tej istej hranice — prvý 'ok', druhý 'skipped_duplicate' — sú dôkaz, že dedup funguje,
-- nie porucha. Klúč by z neho urobil chybu, ktorú by adaptér musel zámerne nezapisovať.
--
-- Časové stĺpce nasledujú SPEC pravidlo 11b: TIMESTAMP bez časovej zony mapovaný na
-- java.time.LocalDateTime (hranica prichádza ako okamih v UTC, uložený naive v UTC —
-- rovnako ako ResourceScheduleCalculator.toUtcLocal(...) ju produkuje). Žiadne
-- TIMESTAMPTZ, žiadny Instant: postgres profil na dev beží s ddl-auto: validate
-- a nesúlad typov zastaví backend pri štarte.
--
-- Každý CHECK je na JEDNOM riadku a zrkadlený ako @Check na entite, lebo testovací
-- profil stavia schému z entít (Flyway je na H2 vypnutý) — usporiadanie z V25, V30,
-- V43 a V45. Strážca MigrationSqlSyntaxTest kontroluje, že riadok v zozname stĺpcov je
-- buď stĺpec, alebo jeden pomenovaný CONSTRAINT; CHECK rozložený na viac riadkov by
-- bol tá istá trieda chyby, ktorú V33 pustila do dev.
--
-- `detail` je VARCHAR(500), nie TEXT: je to veta pre operátora, nie dokument. Strop je
-- v servise (hlasné 400 nad ním) aj v adaptéri (skratiť pred odoslaním), lebo log,
-- ktorý nikto neprečíta, preto že je dlhý, nič nehovorí.

CREATE TABLE resource_action_results (
    id BIGSERIAL PRIMARY KEY,
    resource_id BIGINT NOT NULL REFERENCES resources(id) ON DELETE CASCADE,
    direction VARCHAR(8) NOT NULL,
    kind VARCHAR(16) NOT NULL,
    boundary_at TIMESTAMP NOT NULL,
    status VARCHAR(24) NOT NULL,
    detail VARCHAR(500),
    adapter VARCHAR(64),
    created_at TIMESTAMP NOT NULL DEFAULT now(),
    CONSTRAINT chk_resource_action_results_direction CHECK (direction IN ('start', 'stop')),
    CONSTRAINT chk_resource_action_results_kind CHECK (kind IN ('wol', 'command', 'webhook')),
    CONSTRAINT chk_resource_action_results_status CHECK (status IN ('ok', 'failed', 'skipped_allowlist', 'skipped_duplicate'))
);

-- Jeden prístupový vzor: „výsledky jedného zdroja, od najnovšieho“ — číta to
-- GET /api/v1/resources/{key}/action-results pre UI a ladenie. Rovnaký tvar ako
-- idx_wake_deliveries_message_recent (V46) alebo idx_actor_overrides_actor_window (V45):
-- index vedie subjektom a nesie čas, pretože otázka je vždy „čo posledne“.
CREATE INDEX idx_resource_action_results_resource_recent ON resource_action_results (resource_id, created_at);

-- Ladder (D-104, D-105): V45 = WIKI4AI-251 MR2 (WI 6, !120) a V46 = 225 MR2
-- (WI 6 poznámky 1096/1097, D-115) sú obe v maine — frontier bol pred prvým commitom
-- tohto MR overený na V46. Toto je V47 = WIKI4AI-251 časť E (referenčný adaptér,
-- adapters/resource-actions/): aditívny log výsledkov, bez ktorého by adaptér nemal kam
-- potvrdiť, čo vykonal. Rezervované na work iteme 6 PRED prvým commitom, ktorý ho nesie.
-- Ďalšie voľné číslo je V48 a to si môže niekto vziať až po rezervácii na work iteme 6.
