-- WIKI4AI-220: deklarované dotknutia work itemu (touches) a varovanie pri prekryve.
--
-- Manageri si dnes súbory, ktoré menia, vymenúvajú ručne v komentároch, aby sa im
-- druhý manager vyhhol. Nič to nekontroluje. Karta pridáva pole `touches` —
-- zoznam globov a `branch:` odkazov kódovaný ako TEXT rovnako ako `labels`
-- (čiarkou oddelené; cesty ani globy čiarku neobsahujú, pravidlo je už v shéme
-- osvedčené a bez novej tabuľky sa zaobíde aj N:N relácia).
--
-- Čisto aditívne (D-84): nový stĺpec, existujúce sa nemenia, žiadny index —
-- prekryv sa zisťuje v rámci jedného projektu (radovo desiatky itemov), nie
-- globovým hľadaním cez celú tabuľku.
--
-- Rebrík migrácií: V34 (!65) → V35 (!72) → V36 (!85) → V37 (!90) → V38 (tento).
-- out-of-order=false (runbook prod-deploy §204).

ALTER TABLE work_items ADD COLUMN touches VARCHAR(1024);
