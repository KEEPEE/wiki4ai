-- WIKI4AI-251 (MR2): akcie na hranici okna zdroja + availability a výnimky aktéra.
--
-- Aditívne: V1..V43 sa nemenia. V43 zodpovedá na otázku „KEDY má zdroj byť hore".
-- Táto migrácia pridáva dve veci, ktoré na ňu nadväzujú a nijako ju neprepisujú:
--
--   resource_actions — čo s tým zdrojom má ADAPTÉR urobiť, keď sa okno otvorí
--     (direction 'start') a keď sa zavrie (direction 'stop'). Wiki tieto akcie
--     NIKDY nevykonáva. Ukladá ich a publikuje ich cez
--     GET /api/v1/resources/due-actions; vykonáva ich cudzí adaptér (Mac mini WoL,
--     night-off na .207). Práve preto je tu slovník `kind` otvorený novému prvku
--     len spolu s novým pravidlom v adaptéri — wiki žiadne pravidlo pre vykonanie
--     nemá a žiadne si nevynachádza.
--
--   actor_availability / actor_overrides — tá istá otázka „KEDY" položená nad
--     aktérom. Plánovací gating (claim work itemu) a inbox udalosť 'window_closing'
--     potrebujú okno aktéra; bez neho by gating mohol povedať len „zdroj sa uzatvára".
--     Štruktúra je zámerne rovnaká ako V43 (days + from_time + to_time + tz, a
--     výnimka s from_at/to_at/mode), lebo kalkulátor je jeden a zdieľaný — dve
--     rozdielne tvary by znamenali dve aritmetiky a dva sady testov tej istej veci.
--
-- Časové stĺpce nasledujú SPEC pravidlo 11b: TIMESTAMP bez časovej zony mapovaný na
-- java.time.LocalDateTime (okná výnimiek sú okamihy, uložené v UTC), TIME mapovaný na
-- java.time.LocalTime (rekurentné okno je stena hodín v zóne, presne ako
-- calendar_events.start_time vo V13 a ako from_time/to_time vo V43). Žiadne
-- TIMESTAMPTZ, žiadny Instant: postgres profil na dev beží s ddl-auto: validate
-- a nesúlad typov zastaví backend pri štarte.
--
-- Okno nie je zámerne obmedzené podmienkou from_time < to_time. Okno, ktorého
-- uzavretie je v čase otvorenia alebo pred ním, prechádza cez polnoc
-- (22:00-06:00 je nočná zmena, nie chyba). Servis odmieta len from_time == to_time,
-- čo nie je ani okno, ani prechod.
--
-- Každý CHECK je na JEDNOM riadku a zrkadlený ako @Check na entite, lebo testovací
-- profil stavia schému z entít (Flyway je na H2 vypnutý) — usporiadanie z V25, V30
-- a V43. Strážca MigrationSqlSyntaxTest kontroluje, že riadok v zozname stĺpcov je
-- buď stĺpec, alebo jeden pomenovaný CONSTRAINT; CHECK rozložený na viac riadkov by
-- bol tá istá trieda chyby, ktorú V33 pustila do dev.
--
-- `payload` je TEXT, nie jsonb. Nie je to ústupok: H2 2.2.224 (testovací profil)
-- typ JSONB nepozná — overené priamo na ňom — a schému testov stavia Hibernate
-- z entít, takže jsonb by schému na H2 nevytvoril. Rovnaké rozhodnutie už zdôvodnila
-- V41 (karta navrhovala payload jsonb). Slovník príkazov je uzavretý a platí aj tu:
-- `kind` má CHECK, lebo každá hodnota má napísané pravidlo, čo jej payload musí
-- obsahovať (wol → mac, command → host+cmd, webhook → url). Samotný payload sa
-- overuje v servise podľa typu a ukladá sa ako kanonický JSON text — rovnako ako
-- payload komentára (work_item_comments.payload TEXT, V22). Adaptér si ho číta
-- presne v tom tvare, v akom bol napísaný.

CREATE TABLE resource_actions (
    id BIGSERIAL PRIMARY KEY,
    resource_id BIGINT NOT NULL REFERENCES resources(id) ON DELETE CASCADE,
    direction VARCHAR(8) NOT NULL,
    kind VARCHAR(16) NOT NULL,
    payload TEXT,
    created_at TIMESTAMP NOT NULL DEFAULT now(),
    updated_at TIMESTAMP NOT NULL DEFAULT now(),
    CONSTRAINT uq_resource_actions_resource_direction UNIQUE (resource_id, direction),
    CONSTRAINT chk_resource_actions_direction CHECK (direction IN ('start', 'stop')),
    CONSTRAINT chk_resource_actions_kind CHECK (kind IN ('wol', 'command', 'webhook'))
);

CREATE TABLE actor_availability (
    id BIGSERIAL PRIMARY KEY,
    actor_id BIGINT NOT NULL REFERENCES actors(id) ON DELETE CASCADE,
    days VARCHAR(64) NOT NULL,
    from_time TIME NOT NULL,
    to_time TIME NOT NULL,
    tz VARCHAR(64) NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT now(),
    updated_at TIMESTAMP NOT NULL DEFAULT now(),
    CONSTRAINT uq_actor_availability_actor UNIQUE (actor_id),
    CONSTRAINT chk_actor_availability_days CHECK (length(days) > 0)
);

CREATE TABLE actor_overrides (
    id BIGSERIAL PRIMARY KEY,
    actor_id BIGINT NOT NULL REFERENCES actors(id) ON DELETE CASCADE,
    from_at TIMESTAMP NOT NULL,
    to_at TIMESTAMP NOT NULL,
    mode VARCHAR(8) NOT NULL,
    state VARCHAR(8) NOT NULL DEFAULT 'open',
    note VARCHAR(255),
    created_at TIMESTAMP NOT NULL DEFAULT now(),
    CONSTRAINT chk_actor_override_window CHECK (to_at > from_at),
    CONSTRAINT chk_actor_override_mode CHECK (mode IN ('on', 'off')),
    CONSTRAINT chk_actor_override_state CHECK (state IN ('open', 'closed'))
);

-- Dva prístupové vzory, oboje per aktér: „plán jedného aktéra" (slúži mu UNIQUE kľúč
-- vyššie) a „výnimky aktéra, ktoré ešte neskončili" — to číta zdieľaný kalkulátor.
-- Výnimka, ktorá už skončila, je história a nikdy sa nečíta znova, preto index vedie
-- aktérom a nesie expiráciu. Rovnaký tvar ako idx_resource_overrides_resource_window
-- vo V43, lebo aj otázka je tá istá.
CREATE INDEX idx_actor_overrides_actor_window ON actor_overrides (actor_id, to_at);

-- Ladder (D-104, D-105): V43 = WIKI4AI-251 MR1 (WI 6 comment 1084) je v maine cez !112.
-- V44 = 231 MR2 per-projektové mapovanie externých stavov (WI 6 poznámky 1087/1092) je
-- v maine. Toto je V45 = WIKI4AI-251 MR2: rezervované na work iteme 6 poznámkou 1087
-- PRED prvým commitom, ktorý ho nesie — pôvodne ako V44, prečíslované na V45 pri merge-i
-- mainu, lebo V44 dovtedy doviezol 231 MR2 a D-105 nedovoľuje siahať na číslo, ktoré už
-- je v maine. Rovnaké pravidlo, rovnaký dôvod, akým sa 231 MR2 prečíslovalo z V43 na V44.
-- Ďalšie voľné číslo je V46 a ten si môže niekto
-- vziať až po rezervácii na work iteme 6.
