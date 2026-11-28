<!-- Šablóna z D-87.3. Vyplň všetky riadky — prázdny riadok nie je „neplatí“,
     to chýbajúca informácia. Prísna cesta (D-47) sa nevolí názorom, ale tým,
     čoho sa MR dotýka. -->

**Autor:** M_
**Review:** _meno reviewera (pri prísnej ceste reviewer aj zlúči)_
**Cesta:** rýchla / prísna — _prečo, jedna veta_
**Kompatibilita:** _čo pribudlo. Potvrdenie: existujúce polia, nástroje a endpointy sa nemenia ani neodstraňujú, iba pribúdajú (D-85)._
**Migrácia:** áno / nie — _ak áno: číslo migrácie a kde je overená (dev kópia na .219). DB migrácie majú review od M2._
**Jira kľúč:** WIKI4AI-___

## Čo to robí a prečo

_Dve až päť viet. Nie opis diffu — dôvod, prečo to existuje a čo sa bez toho nedalo._

## Dôkaz

- [ ] lokálne brány spustené, počty napísané do MR (backend: `cd backend && mvn -q test`; frontend: `npm test` a `npm run build`; MCP: `python -m pytest tests/ -q`)
- [ ] overené na dev zásobe `wiki4ai` na `.219` (UI `:3016`, API `:8086`, MCP `:8099`) — **nie** na `.4`
- [ ] žiadny nasadenie na produkciu `.4` počas šprintu (D-85 doplnok 2)
- [ ] diff do 400 riadkov, alebo rozdelený na menšie MR (D-87.6)
- [ ] commity majú trailer `Agent: M_` (D-84)
- [ ] žiadne tajomstvá v diffu ani v popise (odkazy iba na vault záznamy)

## Prísna cesta — len ak sa MR dotýka

auth/authz alebo práv · DB migrácie alebo formátu perzistencie · peňazí · importu/exportu · mazania · nasadenia · tajomstiev

- [ ] reviewer ≠ autor a **ten istý reviewer zlúči**
- [ ] jedno MR robí jednu vec
- [ ] **nikto neposielal `PUT …/merge` ani `merge_when_pipeline_succeeds`** — auto-merge (D-80) patrí iba do rýchlej cesty
