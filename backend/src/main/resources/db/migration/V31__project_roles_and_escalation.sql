-- WIKI4AI-228 (D-97): aditívne aliasy rolí a eskalačná politika projektu.
--
-- ## Prečo alias, nie premenovanie
--
-- `project_actors.role` (V16) je schopnostný strop: viewer < worker < planner < admin,
-- a poradie nad ním drží ProjectActorService.hasAtLeast. Jira WIKI4AI-228 menuje šesť
-- mien (owner, director, manager, worker, reviewer, observer) — päť z nich v kóde nie je.
-- Premenovať existujúce hodnoty by rozbilo každý riadok `project_actors.role`, každé
-- volanie hasAtLeast a každého klienta, ktorý rolu číta. D-85 to zakazuje (iba aditívne
-- zmeny) a D-97 to zakazuje menovite: „Nič sa nepremenúva. Nové mená rolí sú aditívne
-- aliasy na existujúci strop.“
--
-- Preto: `role` ostáva nedotknuté a `role_alias` je **vedľa** neho. Alias hovorí, kým
-- herec v projekte JE (director/owner/reviewer...), rola hovorí, ČO SMIE ROBIŤ.
-- Mapovanie aliasu na strop je výhradne v kóde (ProjectActor.ALIAS_TO_ROLE), nie v SQL,
-- lebo strop sa meniť nesmie — SQL tu nič neprekladá.
--
-- ## Prečo je alias indexovaný UNIQUE cez čiastočný index
--
-- Eskalácia sa dá robiť len vtedy, je-li adresát jednoznačný. Dva aliasy `director`
-- v jednom projekte by znamenali, že sa otázka doručí dvom, alebo nikomu. Čiastočný
-- index (`WHERE role_alias IS NOT NULL`) strážia práve túto invariantu a ponecháva
-- neobmedzený počet riadkov bez aliasu — väčšina actorov alias nemá a nemá zmysel
-- ich kvôli tomu indexovať.
--
-- ## project_escalation_policy: politika je dáta, nie kód agenta
--
-- Jira vyžaduje, aby mandát directora a zoznam vyhradených kategórií boli editovateľné
-- vo wiki, nie v kóde agenta. Preto sú v tabuľke, nie v konštante. `reserved_categories`
-- je TEXT s JSON polom tokenov — rovnaký spôsob, akým V23 drží payload komentára, a
-- entity to mapuje cez columnDefinition = "TEXT" (H2 `create-drop` inak dostane
-- varchar(255) a postgres `ddl-auto: validate` by sa nezhodol).
--
-- Adresát eskalácie sa **ukladá** v politike ako `director_actor_id`, ale zdroj pravdy je
-- alias: politika je k nemu priradenie iba *zrkadlí* pri zápise, v jednom
-- transaction. Dôvod: Jira akceptácia „výmena directora = zmena priradenia roly“
-- a zároveň D-97 menuje `director_actor_id` ako súčasť politiky. Obe sa dajú splniť,
-- len ak sa zapisujú spolu — preto to robí jedny dvere (ProjectEscalationPolicyService),
-- nie dve. Pravidlo priorit je testované, nie deklarované.
--
-- ## TIMESTAMP, nie TIMESTAMPTZ
--
-- Rovnaké ako V1..V30: postgres profil beží s `spring.jpa.hibernate.ddl-auto=validate`
-- a entita má java.time.LocalDateTime. TIMESTAMPTZ za LocalDateTimeom by backend
-- odradil pri štarte.
--
-- ## Čo sa v testoch NEAPLIKUJE (a preto to strážia testy servisy)
--
-- Testovací profil má Flyway vypnuté a schému tvorí Hibernate z entít, takže
-- `ck_project_actors_role_alias` ani `uq_pa_project_role_alias` v H2 nevzniknú.
-- Služba ich preto zrkadlí (400 pre neznámy alias, 409 pre duplicitný alias v projekte)
-- a test ProjectEscalationPolicyContractTests číta tento súbor a overuje, že zoznam
-- aliasov v SQL je zhodný so zoznamom v Jave. To je ten istý druh stráže, akú vyžaduje
-- dvojity zdroj pravdy pri druhoch komentára.

ALTER TABLE project_actors
    ADD COLUMN role_alias VARCHAR(16);

ALTER TABLE project_actors
    ADD CONSTRAINT ck_project_actors_role_alias
    CHECK (role_alias IS NULL OR role_alias IN
        ('owner', 'director', 'manager', 'worker', 'reviewer', 'observer'));

CREATE UNIQUE INDEX uq_pa_project_role_alias
    ON project_actors (project_id, role_alias)
    WHERE role_alias IS NOT NULL;

CREATE TABLE project_escalation_policy (
    project_id BIGINT PRIMARY KEY REFERENCES projects(id) ON DELETE CASCADE,
    director_actor_id BIGINT REFERENCES actors(id) ON DELETE SET NULL,
    reserved_categories TEXT NOT NULL DEFAULT '[]',
    mandate TEXT,
    updated_at TIMESTAMP NOT NULL DEFAULT now()
);

-- Výchozie hodnoty sú DAJTA, nie konštanta v kóde: existujúce projekty dostanú
-- tri vyhradené kategórie zo zadania (peniaze, inštalácie na vyhradených strojoch,
-- zmena tvrdých pravidiel) a majiteľ projektu si ich vo wiki upraví. Nový projekt
-- riadok dostane pri prvej eskalácii, preto LEFT-side absent nie je chyba.
INSERT INTO project_escalation_policy (project_id, reserved_categories, mandate)
SELECT p.id,
       '["money","dedicated-machine-install","hard-rule-change"]',
       'Rozhoduje za ownera v rámci mandátu; owner môže rozhodnutie prepísať.'
FROM projects p;
