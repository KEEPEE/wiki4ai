-- WI 104 (follow-up WIKI4AI-218): `actor_wake_configs.secret` sa ukladal plaintextom.
--
-- Server potrebuje secret pri doručení v čistej podobe (HMAC podpis webhooku,
-- Bearer token DSH adaptéra), takže end-to-end šifrovanie ako pri vaulte (V29)
-- tu nie je použiteľné — server by si sám nepodpísal vlastnú správu. To, čo
-- použiteľné je, je šifrovanie v kľude na serveri: AES-256-GCM, kľúč drží
-- backend (wiki4ai.wake.secret-key / WIKI4AI_WAKE_SECRET_KEY), nie klient.
--
-- Čisto aditívne (D-84): nový stĺpec, existujúce sa nemenia. `secret` zostáva
-- pre legacy plaintextové riadky, kým ich app-level backfill nepresunie do
-- `secret_ciphertext`; potom ostáva NULL. Backfill nemôže byť SQL príkaz tu:
-- Flyway nepozná kľúč aplikácie a vložiť kľúč do migrácie by bol ten istý
-- únik ako plaintext, proti ktorému karta bojuje.
--
-- Rebrík migrácií: V34 (!65) → V35 (!72) → V36 (!85) → V37 (tento).
-- out-of-order=false (runbook prod-deploy §204): táto migrácia sa NESMIE
-- nasadiť skôr než V34 je v main a aplikovaná.

ALTER TABLE actor_wake_configs ADD COLUMN secret_ciphertext VARCHAR(1024);
