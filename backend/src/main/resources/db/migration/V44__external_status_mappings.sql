-- WIKI4AI-231 MR2: per-projektove mapovanie externého stavu -> wiki4ai stav
-- (karta: "mapovanie stavov konfigurovateľné per projekt"). Mapovanie je
-- konfigurácia projektu, nie konštanta — preto tabuľka, nie kód. Bez seedov:
-- prázdna množina je platný stav (compareStatus z nej urobí
-- UNMAPPED_WIKI_STATUS, nie tichú zhodu).
--
-- Aditívne (D-85): nová tabuľka, žiadny ALTER, žiadny zásah do
-- work_items.external_ref (V20) — identitou ostáva external_ref.
-- Idempotentné (IF NOT EXISTS + pomenované UNIQUE): druhý beh nepridá
-- duplikáty. CHECK (source IN ...) zrkadlí kľúče ExternalSource — vzor V31,
-- stráž v ExternalStatusMappingMigrationTest. TIMESTAMP, nie TIMESTAMPTZ.
-- Rebrík: V41 = 232 (WI 6 #1077), V42 = 233 (WI 6 #1081), V43 = 251 availability
-- (WI 6 #1084, v main cez !112), V44 = 231 MR2 (pôvodná rezervácia WI 6 #1087,
-- prečíslené z V43 na V44 — WI 6 #1092, lebo V43 vzal 251 v !112; D-104/D-105).

CREATE TABLE IF NOT EXISTS external_status_mappings (
    id BIGSERIAL PRIMARY KEY,
    project_id BIGINT NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
    source VARCHAR(16) NOT NULL CHECK (source IN ('jira', 'github')),
    wiki_status VARCHAR(32) NOT NULL,
    external_status VARCHAR(64) NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT now(),
    updated_at TIMESTAMP NOT NULL DEFAULT now(),
    CONSTRAINT uq_esm_project_source_wiki UNIQUE (project_id, source, wiki_status)
);

CREATE INDEX IF NOT EXISTS ix_esm_project
    ON external_status_mappings (project_id);
