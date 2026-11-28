-- WIKI4AI-236 vrstva 2: definition of done per projekt.
--
-- Karta chce, aby projekt definoval, čo musí 'done' obsahovať — napr. "done len
-- s result komentárom s odkazom na test na dev" (payload kľúč 'tested'). Bez
-- splnenia vráti prechod na 'done' 422. Projekty bez definície (NULL) sa správajú
-- presne ako doteraz — invariant WIKI4AI-150 (result komentár, inak 409) ostáva
-- nedotknutý, D-85.
--
-- Rebrík migrácií (D-104/D-105): V34 = 236 vrstva 1 (!65, rezervácia WI 6 #1000),
-- V35 = 213 (!72, rezervácia WI 6 #1014/#1015). Toto je V36, rezervovaná
-- decision komentárom id 1038 na WI 6 PRED prvým commitom.
--
-- Aditívny nullable stĺpec — žiadny existujúci stĺpec sa nemení, žiadny backfill
-- sa nepíše (NULL je platný a významový stav: projekt bez definície). Testovací
-- profil stavia schému z entít, zrkadlo je na Project#definitionOfDone.

ALTER TABLE projects ADD COLUMN definition_of_done VARCHAR(255);
