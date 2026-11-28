-- WIKI4AI-225 MR2: idempotencia dorucenia platiaca aj napriec behom + zlučovacie okno.
--
-- V46 (WI 6 comment 1097, D-115): originally reserved as V45 (comment 1096); V45
-- belongs to WIKI4AI-251 MR2 (M2, !120) by the director's ruling. Renumbered while
-- unmerged — D-105 allows exactly this and nothing more. V46 may only reach main
-- after V45 has (Flyway outOfOrder=false).
--
-- Dva aditivne stlpce na EXISTUJUCOM logu wake_deliveries (V33). Ziadna nova tabela:
-- karta zakazuje druhu identitu dorucenia, a idempotencia, ktora by zijla len v pamati
-- procesu, by pri druhom behu zadelivo dorucila druhy krat. Stlpec je jedine miesto,
-- kde "dva procesy -> jeden efekt" prezije restart.
--
-- `idempotency_key` je kľúč z DeliveryRequest (225 MR1). UNIQUE bez WHERE: Postgres
-- aj H2 povoluju neobmedzene mnozstvo NULL, takze stare riadky z toku WIKI4AI-218
-- (ktore kľúč nemaju) nie su dotknute a novy tok ich nemoze zamenit.
--
-- `message_sha256` je odtlačok spravy, nie jej text: zlučovacie pravidlo "dva blizke
-- dorucenia tej istej spravy" potrebuje porovnavat identitu, nie citat text spravy
-- v logu (operator-facing detail zostava vecny, nie surovy).
--
-- Casove stlpce sa pridavaju nove — iba sa pouziva existujuci created_at.

ALTER TABLE wake_deliveries ADD COLUMN idempotency_key VARCHAR(128);
ALTER TABLE wake_deliveries ADD COLUMN message_sha256 CHAR(64);

CREATE UNIQUE INDEX uq_wake_deliveries_idempotency_key
    ON wake_deliveries(idempotency_key);

CREATE INDEX idx_wake_deliveries_message_recent
    ON wake_deliveries(actor_id, message_sha256, created_at DESC);
