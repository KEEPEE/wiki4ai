# Runbook: hromadné nasadenie `main` → produkcia `.4` (koniec šprintu)

**D-87/5.** Autor: M1 · Review: M3 · Cesta: prísna — návod na zmenu produkcie.
Stav faktov v tomto dokumente je overený **v repozitári k commitu `daf2003` (main, 2026-11-21)**
git príkazmi nižšie — **nie** na hostiteľoch. Kto overuje kroky na `.4`/`.219`, je v každej
sekcii napísané. Dokument nepridáva migráciu ani kód.

> **Aktualizácia M2, 2026-11-23, k commitu `d052779f830b6762b01b8f273396f9233c0034a7`
> (main, tip 2026-11-23 07:42 UTC).** Dokument bol pôvodne písaný na hranici **V29**;
> main je dnes na hranici **V49** a prod má za oknom **24 migrácií (V26–V49)** a
> **493 commitov k `d052779`**. Počty sú záber v čase, nie trvalá vlastnosť:
> `git rev-list --count 4db5cfe8..origin/main` vráti aktuálne číslo (k `a6babda` je to **510**),
> preto §3.2 opakuje meranie tesne pred deploy. Toto je aditívna aktualizácia M1-štruktúry, nie prepis:
> baseline (§1), rebrík a klasifikácia migrácií (§3.1–3.4), kompatibilitná brána (§6.2),
> rollback a časové okno (§7) a proces (§10) sú preaktualizované na súčasné fakty;
> **nové** sú sekcie **§11 Premenné prostredia a secrety od V25** a
> **§12 Checklist vlastníka (owner) pred nasadením**.
> Overovacie metódy: git príkazy v izolovanom worktree + **read-only SQL (`SELECT` len)**
> na dev kópii prod dát (`.219`, kontajner `wiki4ai-db`). Na `.4` sa nespustilo nič,
> na `.219` sa nič nezmenilo ani nevytvoril ďalší stack — pozri §9.
> Skutočné **namerané časy** 23 z 24 migrácií na prod objemoch sú v §3.4
> (`flyway_schema_history.execution_time` z dev) — časový odhad okna v §7.3 vychádza z nich.
> **Doplnenie M3, 2026-11-23:** V49 na dev **už behla** — `GET /api/v1/projects/{slug}/escalation-policy`
> na `.219:3016` vracia pole `autoApprovalPolicy`, čo bez stĺpca z V49 nie je možné
> (validácia entity by padla pri štarte). §3.4 ju preto nemá premeranú len preto, že M2 meral
> skôr; jej `execution_time` je v `flyway_schema_history` a rádový odhad okna to nemení
> (jedna `ALTER TABLE … ADD COLUMN` bez `DEFAULT` a bez `UPDATE`).

> **Generálka 2026-11-23 (riaditeľ, `.219`):** skúšobné nasadenie prešlo na **presnej
> kópii prod dát**. Cieľ ostrého nasadenia je **pevne `05ac1b6c`** (frontier SQL V49 +
> Java V40, pipeline 3500 success) — všetko, čo sa do mainu zlúčí **po** tomto SHA, do
> tohto deploy **nejde**; kontrola §3.2 sa redukuje na overenie, že tip mainu je stále
> `05ac1b6c`. Namerané časy generálky sú v §7.3, opravy príkazov z generálky v §5 a §6.1.

## 0. Pravidlá, ktoré tento runbook predpokladá

- Produkciu **počas šprintu nenasadzuje nikto** — ani riaditeľ. Nasadzuje sa **raz, na konci
  šprintu, hromadne, so súhlasom vlastníka**.
- Pipeline `.4` **nikdy nezasahuje**: `SERVER_IP: "192.0.2.219"` a komentár
  „Production .4 is NEVER touched by the pipeline“ (`.gitlab-ci.yml:25-26`, zopakované
  `.gitlab-ci.yml:403-404`; k `daf2003` to bolo `:17-18`/`:156`). Nasadenie na `.4` robí
  **ručne iba riaditeľ** so vlastníkom.
- Deploy job `deploy-to-server` (`.gitlab-ci.yml:406`) bol od 11.11. pokazený
  (`Permission denied` na dockge `compose.yaml`) a **je opravený** — v repozitári na to nie je
  commit. Dôkaz (overené 2026-11-23 na `6396d5d`):
  `git log origin/main -S 'compose.yaml.bak-pipeline' --oneline -- .gitlab-ci.yml` vráti iba
  `e0a06b4` (staré presmerovanie na `.219`) a
  `git log origin/main -S 'chmod' --oneline -- .gitlab-ci.yml` vráti iba `256b638` (Docker
  konfigurácia, nie zásah do CI) — žiadny commit teda v repozitári nemení práva na
  `compose.yaml`. **Na toto tvrdenie sa nepoužíva `-S 'dockge/stacks'`**: vráti dva commity
  (`e0a06b4` **a `bd28bd6`**, D-86), lebo `bd28bd6` presmeroval deploy na stack
  `wiki4ai-prod-copy` a presúva tie isté cesty — práva na `compose.yaml` nerieši. Fix bol
  **na hostiteľovi** (práva na stack adresár). Dôkaz, že funguje: pipeline na `main` po fixe
  nasadzovali na dev. Toto tvrdenie overuje **riaditeľ** (bez SSH ho overiť nemožno).
- Prístupové údaje: SSH `.4` = vault záznam **4**, SSH `.219` = vault záznam **74**,
  GitLab PAT = vault záznam **24**, prihlásenie do WebUI prod = vault záznam **91**,
  MCP token dev `.219:8099` = vault záznam **101**, agent tokeny koordinácie = vault
  záznamy **132–136**. Nikdy heslá/tokeny nepis do dokumentov, skriptov ani výstupov.
- **Pred deployom musia byť v prostredí prod stacku veci, ktoré V25 nepotrebovala** —
  najmä `WIKI4AI_WAKE_SECRET_KEY` a tokeny externých trackerov (tie sa na prod zatiaľ
  **nevyplňajú**). Úplný zoznam s tým, čo presne padne/nespadne keď chýbajú, je **§11**;
  to, čo musí pred deploy urobiť vlastník, je **§12**.

## 1. Čo presne sa nasadzuje (fact baseline — over si sám, nepredpokladaj)

```bash
# z checkoutu repozitára; všetky príkazy fungujú aj v worktree
git fetch origin --prune
# KOREKCIA M2 (overené 2026-11-23): ak je clone **shallow**, `4db5cfe8` v repozitári
# nie je a príkazy nižšie zlyhajú na „unknown revision“. Over a oprav:
git rev-parse --is-shallow-repository        # true →
git fetch --unshallow origin --prune         # dočíta históriu (len číta z origin)
git log -1 --format='%h %ad %s' --date=short 4db5cfe8      # prod baseline: 2026-10-11
git rev-list --count 4db5cfe8..origin/main                  # 493 commitov (k d052779)
git ls-tree -r --name-only 4db5cfe8 -- backend/src/main/resources/db/migration/ \
  | sed -E 's/.*\/(V[0-9]+)__.*/\1/' | sort -V | tail -1    # V25  ← schéma na prod
# POZOR M2: migrácie nie sú len v `resources/db/migration` — **V40 je Java migrácia**
# (`backend/src/main/java/db/migration/V40__migrate_label_dependencies_to_native.java`).
# Príkaz nižšie (len resources) ju nevidí; pre frontier používaj tento:
git ls-tree -r --name-only origin/main | grep -E '/db/migration/V[0-9]+__' \
  | sed -E 's/.*\/(V[0-9]+)__.*/\1/' | sort -V | tail -1    # V49  ← schéma v main
```

- Produkcia beží na commite **`4db5cfe8`** = `4db5cfe8f52caf31ebe9ababe27cd1eeac4b35b8`
  (11. 10. 2026). Tag obrazu v prod compose je **8-miestny short SHA**
  (`CI_COMMIT_SHORT_SHA`, `.gitlab-ci.yml:454`), takže tag `4db5cfe8` *je* tento commit —
  overiteľé aj bez SSH príkazom `git log -1 --format='%H' 4db5cfe8`. Najvyššia migrácia
  v tomto commite je **`V25__create_resources_and_reservations.sql`** → prod schéma je **V25**.
  (Pozor: skutočná schéma na `.4` sa overuje až SQL v sekcii 2.3 — `flyway_schema_history`.)
- `main` (tip `d052779f830b6762b01b8f273396f9233c0034a7`, 2026-11-23 07:42 UTC) má migrácie
  po **V49**. Delta, ktorá na prod **prejde pri štarte backendu**, je **V26 → V49**
  (24 migrácií, vrátane **V40**, čo je Java migrácia robujúca dátovú zmenu — §3.3).
  Pôvodné tvrdenie tohto runbooku (V26–V29 + V30 podmieneně MR `!4`) je **prekonané**:
  `!4` aj všetky ďalšie vrstvy sú v maine zlúčené.
- **Frontier sa posúva počas práce** — M2 to zachytil na vlastnej koži: k prvému fetchu
  bol tip `d32c637` (V48), o minútu neskôr bol `!132` zlúčený a tip je `d052779` (V49).
  Preto sa číslo a zoznam migrácií overujú **znova tesne pred deploy** (§3.2).
- Migrácie spúšťa **Flyway automaticky pri štarte backendu** (`application-postgres.yml:41-44`,
  `baseline-on-migrate: true`); Hibernate je na `ddl-auto: validate`
  (`application-postgres.yml:49`) — pri nesúlade entity↔schéma backend **neštartuje**.

## 2. Záloha pred čomkoľvek (na `.4`; robí riaditeľ)

Bez overenej zálohy sa nenasadzuje. Repozitár má na to dva hotové skripty —
`scripts/wiki4ai-db-backup.sh` a `scripts/wiki4ai-db-restore.sh`; používaj ich, nepis vlastné
pg_dump invokácie navyše.

### 2.1 DB záloha (na `.4`)

```bash
# na .4 (SSH — vault 4), z adresára repozitára/checkoutu na hostovi:
~/backups  # adresár podľa konvencie docs/dev-runbook.md:57-63
scripts/wiki4ai-db-backup.sh ~/backups
# výstup: ~/backups/wiki4ai_<hostname>_<timestamp>.dump  (pg_dump custom format)
```

Skript (v repozitári, over `git show origin/main:scripts/wiki4ai-db-backup.sh`) robí
`docker exec wiki4ai-db pg_dump -U wiki4ai -d wiki4ai --format=custom` a `docker cp` von.
Ak sa na `.4` menuje kontajner inak, volá sa s `WIKI4AI_DB_CONTAINER=<meno>`; predvolené
mená skriptov sú `wiki4ai-db` / `wiki4ai-backend` (`scripts/wiki4ai-db-restore.sh`,
hlavička) a `wiki4ai-db` potvrdzuje aj `docs/dev-runbook.md:41`. Aktuálne mená na `.4`
vždy over `docker ps --format '{{.Names}}'`.

Ekvivalent surovými príkazmi (ak skript na hostovi nie je):

```bash
docker exec wiki4ai-db pg_dump -U wiki4ai -d wiki4ai --format=custom -f /tmp/prod.dump
docker cp wiki4ai-db:/tmp/prod.dump ~/backups/wiki4ai-prod-$(date +%Y%m%d_%H%M%S).dump
docker exec wiki4ai-db rm -f /tmp/prod.dump
```

### 2.2 Uploady / prílohy (na `.4`)

Uploady nie sú v DB — backend ich píše do `UPLOAD_DIR` (predvolene `/uploads` v kontajneri,
`backend/src/main/resources/application.yml:129`) a na `.4` sú bind-montované z
`/mnt/ssd240/docker/dockge/stacks/wiki4ai/uploads` (`docs/dev-runbook.md:48`). **Cestu pred
zálohou over, nepredpokladaj:**

```bash
docker inspect wiki4ai-backend --format '{{json .Mounts}}' | python3 -m json.tool
# a/alebo v compose súbore stacku:
grep -n -A3 'uploads' /mnt/ssd240/docker/dockge/stacks/wiki4ai/compose.yaml
tar Cf ~/backups/wiki4ai-prod-uploads-$(date +%Y%m%d_%H%M%S).tar \
    -C /mnt/ssd240/docker/dockge/stacks/wiki4ai uploads
```

### 2.3 Snímka stavu (na `.4`) — pre porovnanie po nasadení aj pre rollback

```bash
docker exec wiki4ai-db psql -U wiki4ai -d wiki4ai -c \
  "SELECT version, description, success FROM flyway_schema_history ORDER BY installed_rank;"
docker exec wiki4ai-db psql -U wiki4ai -d wiki4ai -c \
  "SELECT 'users' t,count(*) FROM users UNION ALL SELECT 'projects',count(*) FROM projects \
   UNION ALL SELECT 'documents',count(*) FROM documents \
   UNION ALL SELECT 'work_items',count(*) FROM work_items \
   UNION ALL SELECT 'vault_entries',count(*) FROM vault_entries;"
# výstup oboch príkazov ulož do ~/backups/state-$(date +%Y%m%d).txt
```

### 2.4 Overenie, že záloha je **čitateľná** (nie len že súbor existuje) — robí riaditeľ na `.219`

Záloha, ktorú nikto neobnovil, nie je záloha. Overenie beží **na `.219`** v dočasnom
kontajneri — nikdy nie restore do ostrednej dev DB:

```bash
# 1) kopiu zálohy prenes z .4 na .219 (SSH — vault 4 → vault 74):
scp <subor.dump> deploy@192.0.2.219:~/backups/

# 2) na .219: dočasná PG (heslo je jednorazové lokálne, nie žiadne tajomstvo):
docker run -d --name w4a-verify-restore -e POSTGRES_PASSWORD=$(openssl rand -hex 16) \
  -e POSTGRES_DB=verify pgvector/pgvector:pg16
sleep 10
# 3) štrukturálna kontrola (prečíta TOC, nič nespustí):
docker exec -i w4a-verify-restore pg_restore -l /dev/stdin < ~/backups/wiki4ai-prod-*.dump | head -20
# 4) skutočný restore do dočasnej DB:
docker cp ~/backups/wiki4ai-prod-*.dump w4a-verify-restore:/tmp/prod.dump
docker exec w4a-verify-restore pg_restore -U postgres -d verify --no-owner /tmp/prod.dump
# 5) porovnaj počty s snímkou zo 2.3 (musia sedieť, inak je záloha zlomená):
docker exec w4a-verify-restore psql -U postgres -d verify -c \
  "SELECT 'documents',count(*) FROM documents UNION ALL SELECT 'work_items',count(*) FROM work_items;"
# 6) upratanie:
docker rm -f w4a-verify-restore
```

Kritérium: `pg_restore` bez chýb a počty rows zhodné so snímkou zo 2.3. Až potom pokračuj.

## 3. Poradie migrácií a pravidlo čísloovania (najčastejšie miesto, kde sa to pokazí)

### 3.1 Poradie

Flyway aplikuje migrácie **podľa čísla verzie, jedna po druhej, pri štarte backendu**:
na prod prejdú **`V26 → V27 → … → V49`** (24 migrácií; k `daf2003` to boli štyri).
Netriedi sa to ručne — poradie je dané súbormi v
`backend/src/main/resources/db/migration/` **a Java migráciami v
`backend/src/main/java/db/migration/`** (V40) a je treba ho len **skontrolovať pred nasadením**:

```bash
# obe lokality naraz (príkaz k daf2003 nevidel V40):
git ls-tree -r --name-only origin/main | grep -E '/db/migration/V[0-9]+__' | sort -V
```

**Medzera v rebríku je skutočná a nie je chyba:** v `main` **nie je V40 ako `.sql`** —
V40 existuje ako Java migrácia. `sort -V` preto ukáže `V39`, `V40` (java), `V41`.
Flyway berie verziu z názvu súboru bez ohľadu na jazyk, takže rebrík je spojitý
V25→V49 bez diery. (Pôvodný text spomínal rezervácie V30/V31/V32 podľa D-97 — tie
všetky dosadli presne tak, ako boli rezervované: `V30` = WIKI4AI-230, `V31` = WIKI4AI-228,
`V32` = WIKI4AI-229.)

### 3.2 Číslo novej migrácie sa overuje **v `main`**, nikdy nie z produkcie

Pravidlo pre akúkoľvek migráciu, ktorá vo šprinte ešte vznikne:

```bash
# najvyššie číslo v main (to je jediná autoritatívna odpoveď):
git ls-tree -r --name-only origin/main -- backend/src/main/resources/db/migration/ \
  | sed -E 's/.*\/V([0-9]+)__.*/\1/' | sort -n | tail -1        # k daf2003: 29
# a čo si berú otvorené MR (musí byť započítané, lebo sa zlučujú do main).
# DÔLEŽITÉ: diff voči CIEĽOVEJ VETVE toho ktorého MR, nie voči main —
# pri vrstvenom MR (napr. !5 → vetva !4) inak vyjde falošná kolízia.
# Token ber zo shell premennej (vault záznam 24), NIKDY ho nevkladaj priamo
# do príkazu — dostal by sa do `ps` a do histórie.
git fetch origin 'refs/merge-requests/*/head:refs/remotes/mr/*'
# otvorené MR si vypíš, nemenuj ich z pamäte (zoznam k daf2003 bol !4 !5 !7 !8 !9 !11–!17):
curl -s --header "PRIVATE-TOKEN: $GITLAB_TOKEN" \
  'https://git.example.com/api/v4/projects/87/merge_requests?state=opened&per_page=100' \
  | python3 -c 'import json,sys;print(" ".join(str(m["iid"]) for m in json.load(sys.stdin)))'
for m in <iid-y z predchádzajúceho príkazu>; do
  tgt=$(curl -s --header "PRIVATE-TOKEN: $GITLAB_TOKEN" \
        "https://git.example.com/api/v4/projects/87/merge_requests/$m" \
        | sed -n 's/.*"target_branch":"\([^"]*\)".*/\1/p')
  case "$tgt" in main) base=origin/main;; *) base="origin/$tgt";; esac
  echo "!$m (cieľ $tgt):"
  git diff --name-status $(git merge-base "$base" mr/$m) mr/$m -- backend/src/main/resources/db/migration/
done
# a to isté pre Java migrácie (V40 by iný MR opakovane pridelil nepovšimnutý):
#   … -- backend/src/main/java/db/migration/
```

Stav k daf2003 (dôkaz, opakuj príkazy sám — mení sa to každý deň):

| MR | migrácie | dôkaz |
|---|---|---|
| `!4` (WIKI4AI-230) | **Pridáva `V30__create_work_item_changes.sql`** | `git diff --name-status $(git merge-base origin/main mr/4) mr/4 -- …/migration/` → `A …/V30__create_work_item_changes.sql` |
| `!5` (WIKI4AI-230 testy) | **žiadna migrácia** — je to **vrstvené MR** s cieľovou vetvou `wiki4ai-230-changes-model` (vetva `!4`), v diffe voči cieľovej vetve je len test `+267` | `git diff --name-status mr/4 mr/5 -- backend/src/main/resources/db/migration/` → prázdne; `git diff --name-status mr/4 mr/5` → len `A …/WorkItemChangeTests.java` |
| `!7` (WIKI4AI-243) | **žiadna migrácia** | diff voči merge-base je prázdny |
| `!8` (WIKI4AI-217) | **žiadna migrácia** | diff voči merge-base je prázdny |
| `!9` (WIKI4AI-230 diel 4a) | **žiadna migrácia** | diff voči merge-base je prázdny |

**Stav k `d052779` (M2, 2026-11-23) — aktuálny, tento platí pri nasadení:** všetky MR z
tabuľky vyššie sú **zlúčené** a rebrík dosadol na **V49**. Otvorené MR s migráciou v diffe
nie je (overené diffom voči cieľovej vetve každého otvoreného MR). Platí presne to, čo
pravidlo hore: **V49 pridalo MR `!132` (WIKI4AI-238 zvyšok, vetva `m3-238-auto-policy`)
a bolo zlúčené 2026-11-23 07:42 UTC** — presne počas práce na tomto dokumente, pričom
minútu predtým bol frontier **V48**. Preto:

> **V49 už nie je „príde s !132“ — V49 je v maine.** Pred nasadením **over znova frontier
> v maine** príkazmi v sekcii 3.2 (a `git ls-tree … | grep '/db/migration/V[0-9]+__' | sort -V | tail -1`
> v sekcii 3.1). Ak medzitým niekto zlúči ďalšie MR s migráciou, delta na prod je V26–V50+
> a časový odhad v §7.3 sa prepočíta podľa §3.4. Nikdy nepoužívaj číslo migrácie ani počet
> migrácií zaznamenané v tomto dokumente ako autoritatívne — autoritatívny je výstup
> príkazu spusteného v deň nasadenia.

`!132` bol docs+kód MR cudzieho autora (M3); tento runbook sa ho nedotýka, iba konštatuje,
že jeho migrácia je v maine.

**Prečo sa číslo nesmie hádať z produkcie:** prod je na V25, ale autoritatívna miera
pokroku je `main` (V29) plus to, čo si berú otvorené MR. Kto by číslooval od produkcie,
pridelil by V26 — a tá už v `main` existuje. Kto by číslooval od `main` bez otvorených MR,
pridelil by V30 — a tá už patrí `!4` (WIKI4AI-230). Flyway berie verziu ako kľúč — druhá
migrácia s rovnakým číslom bedá pri štarte (a po zlúčení dvoch MR, ktoré pridali ten istý
súbor, nastáva konflikt už v gite). Nové číslo preto vždy je **najvyššie číslo v `main` ∪
otvorené MR, +1**.

**Ako sa to meria správne (korekcia po review M3, pozn. 1700):** verzia migrácie sa zisťuje
**diffom voči cieľovej vetve toho ktorého MR**, nie voči `main` — pri vrstvených MR inak
vyjde **falošná kolízia**. Pôvodná verzia tohto runbooku tvrdila, že `V30` pridávajú `!4` aj
`!5` (zhodné md5). To platilo len pre meradlo `git merge-base origin/main mr/<iid>`, ktoré
pri vrstvenom MR zahŕňa aj model z nižšej vrstvy. Zmerané diffom voči cieľovej vetve:
`!4` pridáva `V30`, **`!5` nemá v diffe žiadnu migráciu** (len test), `!7`/`!8`/`!9` tiež
žiadnu. **V30 teda nie je obsadená dvomi MR.**

**Rezervácie podľa D-97 (WI 6 #863) — poradie je uzamknuté:** **V30 = WIKI4AI-230 (`!4`)**,
**V31 = WIKI4AI-228 (`!12`–`!17`)**, **V32 = WIKI4AI-229**. Ak by niekto podľa tohto runbooku
prečísloval `V30` na `V31`, narazí na rezerváciu a **narobí medzeru v rebríku**. Ďalšia voľná
verzia po `!4`+`!12`–`!17` je **V32**, po `!11` (WIKI4AI-229) **V33**.

**Poradie merge, ktoré z toho vyplýva:** `!4` a `!5` sa zlučujú **ako pár a v poradí `!4` →
`!5`** (`!4` sám neobsahuje testy — main bez `!5` by mal entitu a migráciu V30 bez jedinej
stráže), a **oba pred `!12`–`!17` (V31)**. Flyway s `outOfOrder=false` pri out-of-order
migrácii **zrazí štart uzla** — neticho preskočí.

### 3.3 Čo migrácie V26–V49 skutočne robia s dátami (zo SQL súborov, nie odhadom)

Podklad pre rollback-rohodovanie (sekcii 7). Citácie sú `súbor:riadok` z `main`.
**Legendou (požiadavka riaditeľa), triedené pri každej migrácii:**

- **(a) čisto aditívna** — `CREATE TABLE` / `ADD COLUMN` / indexy, žiadny `UPDATE`,
  `INSERT` ani zásah do existujúcich riadkov. Starý obraz ju neprečíta, preto je
  rollback obrazom bez obmedzenia.
- **(b) dátová zmena** — `UPDATE`/`INSERT`/backfill nad existujúcimi dátami.
- **(c) riskantná** — prepisuje existujúce stĺpce, `NOT NULL` bez defaultu, alebo `DROP`.

**Žiadna migrácia V26–V49 nie je (c).** V celom rebríku nie je jediné `DROP TABLE`,
`DROP COLUMN` ani `ADD COLUMN … NOT NULL` bez defaultu. Jediné `DROP` je
`DROP NOT NULL` vo V29 (uvoľnenie obmedzenia, nie dát) a spomienka na `DROP TABLE`
vo vlastnom komentári V28 ako *návod na rollback*, nie ako vykonaný príkaz.
Indexy sa **nedajú** robiť `CONCURRENTLY`, pretože Flyway spúšťa SQL migrácie
v transakcii (Postgres `CREATE INDEX CONCURRENTLY` v transakcii nesmie bežať) —
preto sú všetky indexy bežné a blokujú zápis po dobu svojej stavby.

- **V26** `V26__add_pinning_and_sort_order.sql`: **(b) dátová zmena** (backfill, ale len
  do nových stĺpcov) — aditívne stĺpce
  (`:27-31` `ADD COLUMN pinned/sort_order` s konštantným DEFAULT), **backfill UPDATE
  `:33-52`** — ale ten píše **iba do nových stĺpcov** (`SET sort_order = …`), žiadny
  existujúci stĺpok sa nemení; indexy `:59-60`. Starý obraz nové stĺpce nečíta → unaffected.
- **V27** `V27__add_embedding_queue.sql`: **(a)** čisto aditívne — nový tabuľka
  `embedding_queue_entries` (`:27-40`) + indexy (`:43-45`, `:54`). Žiadny ALTER/UPDATE
  existujúcich tabuliek (v súbore nie je).
- **V28** `V28__create_user_project_order.sql`: vlastný komentár
  (`:21-23`): „purely additive: no DROP, no ALTER of an existing column, no UPDATE of an
  existing row. Rollback is `DROP TABLE user_project_order`“. Nová tabuľka `:58-67`,
  index `:69-70`.
- **V29** `V29__vault_crypto_v2.sql`: aditívne stĺpce `vault_entries` (`:77-83`) a `users`
  (`:96-100`), **uvoľnenie** `NOT NULL` na `password_encrypted`/`iv` (`:85-86`), CHECK
  CONSTRAINTy (`:88-94`) a **trigger** `vault_entries_guard_v2` (`:102-121`). Vlastný
  rollback plán v hlavičke (`:4`): „pin the previous image again“ — starý obraz číta/píše
  len v1 stĺpce a trigger mu nevadí. **Kľúčový háčik pre rollback:** riadok s
  `crypto_version=2` (vznikne, keď používateľ po nasadení prešifruje vault pod v2, alebo
  vytvorí nový záznam pod v2) nemá v1 kópiu — starý obraz mu nerozumie
  (`:10-17`: v1 kópia sa drží do D3, starý frontend pri v2 bloboch renderuje
  `[decryption failed]`). Detail v sekcii 7.
- **V30** (v maine od `!4`, zlúčené) `V30__create_work_item_changes.sql`: **(a)** čisto
  aditívne — nový tabuľka `work_item_changes` (`:24-64`) + indexy (`:66`, `:68`).
  **Doplnok M2:** M1 text vynechal `ALTER TABLE projects ADD COLUMN
  require_up_to_date_base BOOLEAN NOT NULL DEFAULT FALSE` (v súbore za indexmi) —
  aditívne s konštantným defaultom, teda bez zámku a bez backfillu.
- **V31** `V31__project_roles_and_escalation.sql`: **(b) dátová zmena.** Aditívny stĺpec
  `project_actors.role_alias` + CHECK + parciálny unikátny index, nový tabuľka
  `project_escalation_policy` a **`INSERT … SELECT` cez všetky existujúce projekty**
  (backfill politiky pre každý projekt). Na prod objeme (počet projektov, §3.4) je to
  stovky riadkov — sekundová operácia. Rollback: dáta politiky sa obnovia len dumpom.
- **V32** `V32__add_answers_question_link.sql`: **(a)** jeden `ADD COLUMN
  answers_question_id … ON DELETE SET NULL` (nullable, bez defaultu) + index na
  `work_item_comments`.
- **V33** `V33__add_actor_wake_config_and_delivery_log.sql`: **(a)** dve nové tabuľky
  (`actor_wake_configs`, `wake_deliveries`) + indexy. Žiadny ALTER existujúcich tabuliek.
  Pozor pre §11: stĺpec `actor_wake_configs.secret` je **plaintext** stĺpec (V37 k nemu
  pridá šifrovaný ekvivalent).
- **V34** `V34__create_work_item_dependencies_and_campaigns.sql`: **(a)** štyri nové
  tabuľky (`work_item_dependencies`, `campaigns`, `campaign_items`,
  `campaign_dependencies`) + indexy.
- **V35** `V35__create_work_item_comment_mentions.sql`: **(a)** nová tabuľka
  `work_item_comment_mentions` + 2 indexy.
- **V36** `V36__add_project_definition_of_done.sql`: **(a)** jeden nullable `ADD COLUMN
  definition_of_done VARCHAR(255)` na `projects`.
- **V37** `V37__add_wake_secret_ciphertext.sql`: **(a)** jeden nullable `ADD COLUMN
  secret_ciphertext VARCHAR(1024)` na `actor_wake_configs`. Dáta neprepisuje — to urobí
  až aplikácia pri štarte (backfill, §11).
- **V38** `V38__add_work_item_touches.sql`: **(a)** jeden nullable `ADD COLUMN touches
  VARCHAR(1024)` na `work_items`.
- **V39** `V39__add_actor_runtime_profile.sql`: **(a)** 5 nullable + 1 `NOT NULL DEFAULT 1`
  stĺpec na `actors` (`harness_type`, `endpoint`, `model`, `context_window`, `capacity`,
  `session_ref`) + CHECK `capacity >= 1`. Default je konštanta, preto Postgres
  pri `ADD COLUMN … DEFAULT` celú tabuľku neprepisuje (PG 11+).
- **V40** `V40__migrate_label_dependencies_to_native.java` (Java migrácia, nie SQL):
  **(b) dátová zmena, jediná v rebríku, ktorá prepisuje význam existujúcich dát.**
  Preloží existujúce **štítky** na work itemoch (konvencia WIKI4AI-244) na natívne
  `work_item_dependencies`, `campaign_items`, `campaigns` a `campaign_dependencies`
  (WIKI4AI-236). Idempotentné, cykly/nezresolvované referencie/self-dependencie odmietne
  a **každú hranu vypíše do logu na INFO** (`[V40 label→native] …`), takže log migrácie
  je auditný záznam. Štítky po migrácii **zostávajú** (spätná kompatibilita) — preto
  rollback obrazom nič neničí, ale **nové natívne hrany zostanú** a starý obraz ich
  nezobrazí. Spúšťa sa znova pri každom štarte, kde ešte nebola aplikovaná; po aplikácii
  už nie.
- **V41** `V41__create_actor_events_and_alerts.sql`: **(a)** dve nové tabuľky
  (`actor_events`, `actor_alerts`) s CHECK na uzavretý slovník `event_type` + indexy.
- **V42** `V42__create_notification_channels.sql`: **(a)** tri nové tabuľky
  (`notification_channels`, `notification_policies`, `notifications`) + unikátne
  a kontrolné obmedzenia. Žiadny zásah do existujúcich dát.
- **V43** `V43__create_resource_availability_and_overrides.sql`: **(a)** dve nové tabuľky
  (`resource_availability`, `resource_overrides`) + index.
- **V44** `V44__external_status_mappings.sql`: **(a)** nová tabuľka
  `external_status_mappings` (`CREATE TABLE IF NOT EXISTS`) + index. Slovník zdroja je
  `CHECK (source IN ('jira','github'))` — **GitLab nie je zdroj** (§11).
- **V45** `V45__create_resource_actions_and_actor_availability.sql`: **(a)** tri nové
  tabuľky (`resource_actions`, `actor_availability`, `actor_overrides`) + index.
- **V46** `V46__wake_delivery_idempotency.sql`: **(a)** dve nullable `ADD COLUMN`
  (`idempotency_key`, `message_sha256`) na `wake_deliveries` + **unikátny index**
  na `idempotency_key`. Tabuľka je v prod prázdna, takže unikátnosť nič neblokuje.
- **V47** `V47__create_resource_action_results.sql`: **(a)** nová tabuľka
  `resource_action_results` + index.
- **V48** `V48__approval_escalation_minutes.sql`: **(a)** `ADD COLUMN IF NOT EXISTS
  approval_escalation_minutes INTEGER CHECK (… > 0)` na `project_escalation_policy`
  (nullable).
- **V49** `V49__add_project_auto_approval_policy.sql` (v maine od `!132`, 2026-11-23):
  **(a)** jeden nullable `ADD COLUMN auto_approval_policy VARCHAR(255)` na
  `project_escalation_policy` — vlastný komentár súboru potvrdzuje „Aditivny nullable
  stlpec — ziaden existujici stlpec se nemeni, zadny backfill“.


### 3.4 Objem dát a **namerané** časy migrácií (dev kópia prod, read-only)

Podklad pre odhad v §7.3. Zdroj: **dev `.219`**, kontajner `wiki4ai-db`, **výhradne
`SELECT`** (žiadny DDL/DML, žiadny nový kontajner; overované M2 2026-11-23). Dev je
objemová kópia prod — riaditeľ to berie ako podklad. Dev DB je **už na V48** a
`SELECT count(*) FROM flyway_schema_history WHERE NOT success` je **0**, teda celý rebrík
V26→V48 na týchto objemoch **jednou reálne prebehol bez chyby**.

```bash
# na .219 (SSH — vault 74), SELECT-only:
docker exec -i wiki4ai-db psql -U wiki4ai -d wiki4ai -A -F'|' -c \
  "SELECT version, execution_time FROM flyway_schema_history \
    WHERE version::int >= 26 ORDER BY installed_rank;"
```

**Namrané časy (`flyway_schema_history.execution_time`, ms) + trieda z §3.3:**

| migrácia | trieda | čas na dev (ms) | migrácia | trieda | čas (ms) |
|---|---|---|---|---|---|
| V26 | (b) | **536** | V39 | (a) | 19 |
| V27 | (a) | 8 | V40 | **(b)** | **70** |
| V28 | (a) | 6 | V41 | (a) | 21 |
| V29 | (a) | 12 | V42 | (a) | 29 |
| V30 | (a) | 63 | V43 | (a) | 14 |
| V31 | (b) | 50 | V44 | (a) | 20 |
| V32 | (a) | 6 | V45 | (a) | 25 |
| V33 | (a) | 33 | V46 | (a) | 16 |
| V34 | (a) | 35 | V47 | (a) | 17 |
| V35 | (a) | 20 | V48 | (a) | 9 |
| V36 | (a) | 11 | V49 | (a) | *nenamerané* |
| V37 | (a) | 11 | **Σ V26–V48** | — | **1 042** |
| V38 | (a) | 11 | **Σ V26–V49** (V49 ≤ 10) | — | **≈ 1 052** |

V49 nemeraná (dev je na V48, V49 sa na dev ešte nespustila). Odhad: **≤ 10 ms** —
jeden nullable `ADD COLUMN` na tabuľke s 85 riadkami; susedné migrácie rovnakého tvaru
(V36, V37, V38) merajú 11 ms. **Celá delta V26→V49 teda ~1,05 s čistej práce Flyway.**

**Objemy, z ktorých sa odhad odvodzuje (dev, 2026-11-23):**

| tabuľka | rows | | tabuľka | rows |
|---|---|---|---|---|
| `work_item_events` | 1 533 | | `project_actors` | 16 |
| `documents` | **912** (21 MB, všetky s `embedding`) | | `users` | **4** |
| `work_item_comments` | 814 | | `actors` | 6 |
| `document_links` | 404 | | `api_tokens` | 8 |
| `vault_entries` | **133** (z toho `crypto_version=2`: **0**) | | `calendar_events` | 15 |
| `work_items` | **113** (z toho so štítkami: **107**) | | `campaigns` / `campaign_items` | 2 / 87 |
| `projects` | **86** | | `work_item_dependencies` | 65 |
| `project_permissions` / `_values` | 86 / 86 | | `work_item_changes` | 0 |
| `project_escalation_policy` | 85 | | `work_item_comment_mentions` | 0 |
| `resource_actions` | 2 | | `actor_wake_configs` | **0** |
| `resource_overrides` | 2 | | `wake_deliveries` | 0 |
| `resources` / `resource_availability` | 1 / 1 | | `notifications` / `_channels` / `_policies` | 0 / 0 / 0 |
| `actor_events` / `actor_alerts` | 3 / 2 | | `external_status_mappings` | 0 |
| `reservations` | 0 | | `user_project_order` | 0 |
| `embedding_queue_entries` | 1 | | **veľkosť DB** | **35 MB** |

**Názvy tabuliek, ktoré v dotaze neboli presné (pozor pri opakovanom meraní):**
`document_versions` **neexistuje** (V11 pridal stĺpec `version` na `documents`),
`resource_reservations` sa menuje **`reservations`**, `project_roles` sa menuje
**`project_actors`** (role + `role_alias` z V31), „mentions“ je
**`work_item_comment_mentions`** a „embeddings“ nie je samostatná tabuľka — je to
stĺpec **`documents.embedding`** (`count(*) … WHERE embedding IS NOT NULL` = 912).

**Prečo tieto čísla platia aj pre prod:** najdrahšia migrácia V26 (536 ms) je backfill
dvoch `UPDATE` cez `ROW_NUMBER()` okolo 86 projektov a 912 dokumentov; V40 (70 ms)
spracováva 107 work itemov so štítkami. Prod kópia má tie isté objemy. Lineárne
prepočítanie na 10× väčší objem by znamenalo ~5 s — aj tak v rámci jedného reštartu.

## 4. Skúška na dev pred produkciou (generálka — robí riaditeľ, raz)

Až po generálke ide rad na `.4`. Generálka je celá na `.219` (dev = jediná kópia prod,
UI `:3016`, API `:8086`, MCP `:8099`):

1. **Čerstvá kópia prod** na dev: záloha z 2.1 + uploads z 2.2 sa obnovia na dev
   `scripts/wiki4ai-db-restore.sh ~/backups/wiki4ai-prod-<ts>.dump --yes-i-am-sure`
   (skript DB vyčistí, obnoví a **reštartom backendu nechá prebehnúť Flyway V26–V49 nad
   skutočnými prod dátami** — presne toto je ten test, dokumentované v hlavičke skriptu;
   k `daf2003` to bolo „V26–V29+“).
   Uploady nakopírovať na dev bind mount (`docs/dev-runbook.md:48-49`).
   Kontajnery/adresár dev stacku na `.219`: `/mnt/data/docker/dockge/stacks/wiki4ai/`
   (`.gitlab-ci.yml:205`); mená kontajnerov over `docker ps --format '{{.Names}}'`.
2. **Nasadiť `main`** na dev: bežná pipeline na `main` (job `deploy-to-server`,
   `.gitlab-ci.yml:159`) — tá vymení tagy obrazov v compose a urobí `up -d`. Flyway prebehol
   už v kroku 1; pri deployi už žiadne migrácie nebudú.
3. **Smoke + kontrola kompatibility** zo sekcie 6 proti `http://192.0.2.219:8086`.
4. Výsledok generálky (počty, smoke výstupy, log Flyway) si riaditeľ uloží — je to podklad
   pre súhlas vlastníka.

## 5. Nasadenie na `.4` (ručne, iba riaditeľ, so súhlasom vlastníka)

Predpoklady: generálka green, záloha overená podľa 2.4, vlastník povedal áno.

```bash
# 0) na .4: istota, že beží presne to, čo si myslíme
docker ps --format '{{.Names}}\t{{.Image}}'
grep -n 'image:' /mnt/ssd240/docker/dockge/stacks/wiki4ai/compose.yaml

# 1) vybraný SHA = tip main s zelenou pipeline (obrazy existujú v registry);
#    zisti z GitLab (projekt 87, PAT vault 24) alebo z logu pipeline:
SHA=<short-sha-main-s-zelenou-pipeline>

# 2) záloha compose (rovnaký vzor ako pipeline, .gitlab-ci.yml:205):
cd /mnt/ssd240/docker/dockge/stacks/wiki4ai
cp compose.yaml compose.yaml.bak-deploy-$(date +%Y%m%d_%H%M)

# 3) prepnúť tagy 4 obrazov na SHA (db sa nemení), vzor .gitlab-ci.yml:207:
sed -i -E "s#(git\.example\.com/services/wiki4ai/(backend|frontend|mcp|embedding):)[A-Za-z0-9._-]+#\1${SHA}#g" compose.yaml
grep -n 'image:' compose.yaml

# 4) stiahnuť obrazy. PRIHLÁSENIE JE SÚČASŤŤ KROKU, NIE VOLITEĽNÉ (generálka 2026-11-23):
#    deploy job v CI sa po nasadení z registry ODHLÁSI (`docker logout`, .gitlab-ci.yml)
#    a prune zmaže staré obrazy — takže na `.219` aj `.4` môže byť session neplatná a
#    ručný pull bez loginu padne na 401. Prihlásenie nesmie byť interaktívne a PAT
#    nesmie skončiť ako argument príkazu (viditeľný v `ps` a v histórii) — ide cez
#    --password-stdin. PAT je vault záznam 24; meno držiaca PAT do príkazu patrí,
#    heslo nie:
printf '%s' "$GITLAB_PAT" | docker login git.example.com -u "<username držiaca PAT>" --password-stdin
docker pull git.example.com/services/wiki4ai/backend:${SHA}
docker pull git.example.com/services/wiki4ai/frontend:${SHA}
docker pull git.example.com/services/wiki4ai/mcp:${SHA}
docker pull git.example.com/services/wiki4ai/embedding:${SHA}
# `--pull never` je nevyhnutné: compose by inak pri `up` znova siahol po registry
# (overovanie tagu) a pri prechodnom 401 by whole `up` zlyhalo, hoci obrazy už lokálne sú.
docker compose up -d --pull never

# 5) sledovať Flyway a štart backendu — TU prejdú V26–V49 (cca 1 s, §3.4):
docker logs -f wiki4ai-backend 2>&1 | grep -Ei 'flyway|Migrating schema|Started Wiki4AiApplication|V40 label'
```

**Krok 4a (M2, nové): pred `up -d` over, že stack má premenné, ktoré V25 nepotrebovala.**
Backend s chýbajúcim `JWT_SECRET` **neštartuje vôbec**; `WIKI4AI_WAKE_SECRET_KEY`
nechýba-ticho, ale wake then nie je šifrovaný. Úplný zoznam a dôsledky sú v **§11**:

```bash
# len číta, nič nespúšťa:
grep -nE 'JWT_SECRET|POSTGRES_PASSWORD|MCP_JWT_TOKEN|WIKI4AI_WAKE_SECRET_KEY|WIKI4AI_(JIRA|GITHUB)_' \
  /mnt/ssd240/docker/dockge/stacks/wiki4ai/.env 2>/dev/null || \
  echo "OK: žiadne z týchto mien nie je v .env — vyplň podľa §11 PRED up -d"
```

Disková kontrola pred pull-om (incident WIKI4AI-178: `error saving credentials: … no space
left on device` už pri `docker login`, `.gitlab-ci.yml:426-431`):

```bash
df -h / /mnt/ssd240
sh ci/prune-stale-images.sh report   # skript v repozitári, len číta
```

## 6. Overenie po nasadení (smoke + spätná kompatibilita)

### 6.1 Koordinačný smoke

Referenčný command z D-87: `scripts/coord_smoke.sh --base http://192.0.2.219:8086`.
**Skript už v repozitári je** (D-87/2). Pôvodný stav, zachovaný pre kontrolu:
`git ls-tree -r --name-only <ref> -- scripts/coord_smoke.sh` bol prázdny pre `main` aj všetky
`refs/remotes/mr/*` a `refs/remotes/origin/*` (overené k daf2003).

```bash
WIKI4AI_TOKEN=<token agenta — dev: vault 101; prod: vault 132-136> \
  scripts/coord_smoke.sh --base http://192.0.2.219:8086
```

Robí to, čo nižšie uvedený ručný postup len naznačuje: vezme zoznam operácií zo
snapshotu `docs/openapi/coordination-api.json` a overí, že **nasadená inštancia**
každú GET operáciu skutočne obsluhuje (404 s telom „No endpoint…" = operácia
nasadená nie je). Token ide výhradne prostredím, mutácie (28 z 50 operácií)
nespúšťa. Exit 0 = všetkých 22 GET operácií prítomných, 1 = chýba aspoň jedna
(vypíše ktoré), 2 = zlý vstup (base, token, snapshot). Protipríklad, ktorý treba
pozorovať: smoke na adrese, ktorá nič nepozná, hlási `CHYBAJUCA` a končí 1 —
nie 0. Skript odmieta adresu produkcie (`.4`) exitom 2; product smoke vyžaduje
vedomú úpravu guardu v skripte, nie obídenie guardu premennou — rovnaké
pravidlo ako v `scripts/verify-221.sh`.

Ak skript z akéhokoľvek dôvodu nespustíš, postupuj ručne nižšie; ručný postup
je funkčná sonda (vytvára work item), smoke je sonda na prítomnosť povrchu.

```bash
BASE=http://192.0.2.219:8086            # po generálke; na prod: http://192.0.2.4:3016
TOK=<token agenta read+write — dev: vault 101; prod: vault 132-136>
H="Authorization: Bearer $TOK"

# (a) identita — pred akoukoľvek ďalšou prácou (D-86):
curl -s "$BASE/api/v1/actors/whoami" -H "$H"
# (b) work item: create → note → decision → ready → claim → running → result → review → done
#     OPRAVENÉ PO GENERÁLKE 2026-11-23, tri chyby v pôvodnom bloku:
#     (i)  komentár vyžaduje POVINNÉ `body` — samotný `payload` je 400
#          ("body je povinny text poznamky"), a to už v baseline `4db5cfe8`;
#     (ii) `description` NIE JE pole work itemu — text ide do `body`;
#     (iii) prechod `running → done` je 409 (zoznam legálnych transitionov v tele
#          chyby); done sa dosahuje výhradne cez `review`. Pôvodný blok navyše
#          vôbec nedokončil work item, hoci green kritérium done vyžadovalo.
WI=$(curl -s -X POST "$BASE/api/v1/work-items" -H "$H" -H 'Content-Type: application/json' \
  -d '{"projectId":128,"title":"SMOKE prod-deploy '"$(date +%s)"'","body":"runbook smoke"}' \
  | python3 -c 'import json,sys;print(json.load(sys.stdin)["id"])')
curl -s -X POST "$BASE/api/v1/work-items/$WI/comments" -H "$H" -H 'Content-Type: application/json' \
  -d '{"kind":"note","body":"smoke note","payload":{"text":"smoke note"}}'
curl -s -X POST "$BASE/api/v1/work-items/$WI/comments" -H "$H" -H 'Content-Type: application/json' \
  -d '{"kind":"decision","body":"smoke decision","payload":{"what":"smoke","why":"overenie po deploy","applies_to":"runbook"}}'
curl -s -X PUT "$BASE/api/v1/work-items/$WI" -H "$H" -H 'Content-Type: application/json' -d '{"status":"ready"}'
# claim je jediná cesta k claimed (nie PUT):
curl -s -X POST "$BASE/api/v1/work-items/$WI/claim" -H "$H"
curl -s -X PUT "$BASE/api/v1/work-items/$WI" -H "$H" -H 'Content-Type: application/json' -d '{"status":"running"}'
curl -s -X POST "$BASE/api/v1/work-items/$WI/comments" -H "$H" -H 'Content-Type: application/json' \
  -d '{"kind":"result","body":"smoke result","payload":{"where":"dev","next":"none","artifacts":[]}}'
# done len z review a len s result komentárom (higher je 409):
curl -s -X PUT "$BASE/api/v1/work-items/$WI" -H "$H" -H 'Content-Type: application/json' -d '{"status":"review"}'
curl -s -X PUT "$BASE/api/v1/work-items/$WI" -H "$H" -H 'Content-Type: application/json' -d '{"status":"done"}'
# (c) inbox:
curl -s "$BASE/api/v1/actors/1/inbox" -H "$H"
# (d) 3 MCP volania (SSE, MCP dev :8099 — token vault 101):
#     list_tools, workitem_get(id=$WI), workitem_list(projectId=128,status=done)
#     — v repozitári je hotový MCP klient: python scripts/verify-221-mcp.py (uprav si WI)
```

Smoke sa počítá green, keď: `whoami` vracia `actorId`, work item prešiel
`backlog→ready→claimed→running→review→done` (done len z `review` a len s `result`
komentárom — inak 409), inbox vrátil komentáre, MCP vrátil nástroje a dáta.
Smoke work item sa done-om končí, additional rušenie netreba (pôvodný text volal
`cancelled` po done — to je nelegálny prechod).

Reponzitár má navyše read-only overovací skript **`scripts/verify-221.sh`** (+
`scripts/verify-221-mcp.py`) — spusti ho ako prvý, má v sebe guard proti omylu adresy
(odmietne `.4`, lebo je stavaný na dev; na prod smoke použij ručné curl vyššie, nie
prepisovanie guardu).

### 6.2 Kontrola spätnej kompatibility (povinná, D-85)

Na tomto API bežia **externí konzumenti, ktorí sa nesmú pokaziť**: `director_watch.py`,
MCP nástroje, DSH watchdog (agent token vault 134). Pravidlo: existujúce endpointy, polia
a MCP nástroje sa **nesmú meniť ani miznúť, iba pribúdať**. Konkrétne kontroly hneď po
deploy (porovnaj s rovnakým výstupom z dev pred deployom):

```bash
# 1) kľúčové endpointy existujú a vracajú rovnaký tvar:
curl -s "$BASE/api/v1/work-items?projectId=128&limit=1" -H "$H" | head -c 400
#    → GET /work-items vracia HOLÝ zoznam, nie stránovaný objekt (verify-221.sh:71)
curl -s "$BASE/api/v1/actors/1/inbox" -H "$H" | head -c 400
curl -s "$BASE/actuator/health"
# 2) MCP: zoznam nástrojov pred a po deploy — diff musí byť prázdny alebo len "+" riadky:
#    (list_tools cez MCP klienta; výstup ulož a diff -u pred/po)
# 3) OpenAPI snapshot:
curl -s "$BASE/v3/api-docs" -H "$H" -o /tmp/apidocs-$SHA.json   # potom diff s dev snapshotom
```

**KOREKCIA M2 (k `d052779`): snapshot `ci/compat/*` v repozitári UŽ EXISTUJE.** Pôvodné
tvrdenie tohto runbooku („neexistuje, zavedie ho MR M2“) je prekonané — `git ls-tree -r
--name-only origin/main -- ci/` dnes vráti:

```
ci/compat/check_compat.py        # brána: diff snapshotu vs. nasadený povrch
ci/compat/openapi.json           # snapshot OpenAPI
ci/compat/mcp-tools.json         # snapshot MCP nástrojov
ci/compat/dump_mcp_tools.py
ci/compat/vault-notes-heuristics.json
```

A v CI je to **brána, nie poznámka**: joby `compat-openapi` (`.gitlab-ci.yml:266`,
regeneruje `openapi.json` cez `OpenApiSurfaceTest`), `compat-mcp` (`:282`,
`dump_mcp_tools.py`) a `api_compat` (`:296-303`, `python ci/compat/check_compat.py`),
ktorý depends_on oba. To znamená: **aditívnosť povrchu už stráž pipeline** a green
pipeline na tiple `main` je dôkaz, že OpenAPI aj MCP nástroje sú voči snapshotu aditívne.
Ručný diff vyššie (`api-docs` + list_tools + holý-zoznam invariant) zostáva **backstop**
pre prod — pipeline meria repozitár, nie to, čo skutočne beží na `.4`.

### 6.3 MCP klienti po deployi (WIKI4AI-256) — **nové, aditívny krok**

Každý restart MCP kontajnera (CI `deploy-to-server` na `.219`, ručné `up -d` na `.4`)
**zneplatní session všetkých SSE klientov**. Spozná sa takto, a je to častý omyl, že
príčinou je zmena v API:

```
Error: mcp-remote: Error POSTing to endpoint (HTTP 404): Could not find session
```

Príčina nie je v backend-e: SSE pridelí `session_id` pri otvorení `GET /sse` a drží ho
len v pamäti procesu. `mcp-remote` sa po strate nevie ozvať znova a DSH ho v bežiacej
relácii nespustí — preto pomáhal až reštart celého DSH kontajnera. Od `!151` server
slúži aj **stateless Streamable HTTP na `/mcp`**, ktoré žiadne session nepidelí, a
deploy default je `--transport=both` (`/sse` aj `/mcp` na jednom porte), takže existujúci
klienti **nefungujú horšie** než predtým.

Overenie po nasadení (read-only, nič to nemení):

```bash
# 1) má nasadený MCP stateless endpoint? (token: dev vault 101, prod vault 132-136)
curl -s -o /dev/null -w '%{http_code}\n' -X POST "http://<host>:8099/mcp" \
  -H "Authorization: Bearer $TOK" -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2024-11-05","capabilities":{},"clientInfo":{"name":"runbook","version":"0"}}}'
#    200  → /mcp je live, klient na ňom prežije aj ďalší restart
#    404  → obraz je pred !151 (alebo `--transport=sse`) — klienti sú po restarte odpojení
# 2) odpovedá aj starý SSE endpoint (žiadny klient sa nesmie mať horšie):
curl -s -o /dev/null -w '%{http_code}\n' "http://<host>:8099/sse" -H "Authorization: Bearer $TOK"
#    401 bez tokenu je v poriadku — brána je fail-closed od WIKI4AI-252
```

**Čo s klientom, ktorý hlási `Could not find session`:** raz ho reštartovať (DSH
kontajner, resp. `/mcp` → Reconnect v Claude Code) a **v jeho profile prepísať
`…/sse` na `…/mcp`**. Ten reštart je jednorazový; potom ďalšie deploye klientovi
neublížią. Bez prepnutia profilu sa incident vráti pri každom deployi.

**Pozor na verzie knižníc obrazu:** `mcp-server/requirements.txt` má `fastmcp>=2.12.0`
**bez pinu**, takže každý build môže priniesť inú major verziu a tá má iné transport API
(2.x vs 4.x). Skutočnú verziu nasadeného obrazu zisti z logu jobu `build-mcp`
(`Successfully installed … fastmcp-4.2.5 … mcp-2.3.0 …`), nie z checkoutu.

## 7. Rollback (vrátane toho, čo nevie vrátiť sám)

**Základné tvrdenie:** rollback obrazu **nevracia migrácie**. Flyway nevie downgrade —
aplikované migrácie zostávajú v schéme a (pri **V26, V31 a V40**) aj v dátach. Rozhodovanie je preto
nie „ako vrátiť migrácie“, ale **„prežije starý obraz novú schému?“** — a na to odpovedá
sekcii 3.3 po súboroch:

| migrácia | mení existujúce dáta? | starý obraz po nej beží? | čo zostane po rollbacku |
|---|---|---|---|
| V26 | áno, ale **len do nových stĺpcov** (backfill `:33-52`) | áno (stĺpce nepoužíva) | stĺpce+indexy; hodnoty pin/manual, ktoré medzitým niekto nastavil, sú pre starý obraz neviditeľné |
| V27 | nie (nová tabuľka) | áno | tabuľka queue (neškodná, starý obraz ju nečíta) |
| V28 | nie (nová tabuľka, vlastný komentár `:21-23`) | áno | tabuľka; voliteľné `DROP TABLE user_project_order;` |
| V29 | nie (aditívne + uvoľnenie NOT NULL `:85-86`) | **áno, kým nikto nepoužil vault v2** — trigger `:102-121` starému obrazu nevadí | stĺpce/trigger; **pozor nižšie** |
| V30 | nie (nová tabuľka) | áno | tabuľka (neškodná) |
| V31 | **áno** — `INSERT` politiky pre každý projekt | áno | riadky `project_escalation_policy` (85 na dev objeme) |
| V32–V39 | nie (nové tabuľky / aditívne stĺpce) | áno | stĺpce a tabuľky, starý obraz ich nečíta |
| **V40** | **áno** — vytvorí hrany, členstvá a kampane zo štítkov | **áno** (štítky ostali, starý obraz číta len tie) | natívne `work_item_dependencies` / `campaign_*` riadky; **nie sú stratené**, len starý obraz ich nezobrazí |
| V41–V49 | nie (nové tabuľky / aditívne nullable stĺpce) | áno | prázdne tabuľky a NULL stĺpce |

**Zhrnutie rollbacku pre V26–V49 (M2):** starý obraz (`4db5cfe8`) na novej schéme **beží** —
Hibernate je na `ddl-auto: validate` a ten kontroluje, že *entity stĺpce existujú*, nie že
neexistujú navyše. Jediné dve miesta, kde rollback nie je neviný, sú **V29 + vault v2**
(7.2) a **V40** (natívne dáta vzniknú a zostanú; ak sa vrátiš na starý obraz a neskôr
znova nasadíš, V40 je idempotentná a nič neduplikuje).

### 7.1 Kedy stačí „späť na starý obraz“

Zlyhanie je **aplikačná regresia** (smoke neprejde, API sa správa inak), migrácie prešli
všetky a **po nasadení ešte nikto nepoužil vault v2** (žiadny riadok s
`crypto_version=2`):

```bash
# na .4 — vráť compose zo zálohy zo 5.2 a obnov staré obrazy:
cd /mnt/ssd240/docker/dockge/stacks/wiki4ai
cp compose.yaml.bak-deploy-<ts> compose.yaml
# --pull never: staré obrazy sú lokálne (prune ich nesmie zmazať pred rollbackom —
# preto sa prune robí až po potvrdení deployu, nie pred ním); bez flagu by rollback
# opäť závisel od alive registry session (§5 krok 4).
docker compose up -d --pull never
docker logs -f wiki4ai-backend 2>&1 | grep -E 'Started Wiki4AiApplication'
```

Starý obraz na aditívnej schéme beží (Hibernate `validate` kontroluje, že entity stĺpce
existujú — navyše stĺpce nevadí). **Overené generálkou 2026-11-23:** `4db5cfe8` nad
schémou po V49 štartlo za 6 s s `WARN` „schema newer“ a zápis aj čítanie fungovali —
pozri §7.3. Over smoke znova (6.1) — tentoraz očakáv, že coordination
 dáta vytvorené smoke-om počas nového obrazu zostali (aditívne migrácie nič nezlikvidovali).

### 7.2 Kedy je nutný **restore zo zálohy**

- **Zlyhanie migrácie v polovici.** PostgreSQL je transakčný aj pre DDL: nedokončená
  migrácia zanechá schému **bez zmeny**, ale Flyway si do histórie zapíše riadok
  `success=false` a **ďalší štart backendu odmietne spustiť** (hláška o failed migration).
  Spozná sa: `docker logs wiki4ai-backend | grep -i flyway` +
  `SELECT version,success FROM flyway_schema_history WHERE success=false;`.
  Dve cesty: (a) **restore zo zálohy** (2.4-overenej) — predvolená voľba, alebo
  (b) len ak je isté, že migrácia sa nezapísala (PG transakcia), zmazať failed riadok
  (`DELETE FROM flyway_schema_history WHERE success=false;`) a skúsiť znova — toto
  rozhoduje a robí **iba riaditeľ**, po porovnaní schémy so snímkom 2.3.
- **V29 + vault v2 už bol použitý.** Ak po nasadení niekto vytvoril vault záznam pod v2
  (`crypto_version=2`, v1 stĺpce NULL — CHECKe `:88-94`) alebo si menil heslo trezora pod
  v2, starý obraz tieto riadky neprečíta (`:10-17`). Rollback obrazu ich **nepoškodí**, ale
  používateľ ich uvidí prázdne/chybné. Ak to nevadí → stačí starý obraz; ak je integrita
  trezora rozhodujúca → **restore zo zálohy** (prichádzaš o zmeny od zálohy — preto sa
  záloha robí tesne pred deploy).
- **Migrácia prešla, ale dáta sedia nesedia** (počty zo 2.3 sa rozšly bez vysvetlenia) →
  restore zo zálohy, nie hádanie.

Restore na prod (rovnaký skript ako generálka, deštruktívny, vedome):

```bash
scripts/wiki4ai-db-restore.sh ~/backups/wiki4ai-prod-<ts>.dump --yes-i-am-sure
# POZOR: backend pri štarte znovu spustí Flyway — obnovuješ dump na úrovni V25 a migrácie
# prejdú znova. Ak je cieľom vrátiť aj schému na V25, musí sa nasadiť aj starý obraz
# (7.1) a restore urobiť PO ňom, inak Flyway naháňa schému dopredu.
```

### 7.3 Časový odhad celého okna (real numbers, nie odhad z prsta)

Vychádza z **nameraných** časov migrácií (§3.4) a z toho, čo skutočne robia kroky 2–5
v sekcii 5. Prod DB je malá (dev kópia: 35 MB), takže dominantné nie sú migrácie ale
pull obrazov (~2,7 GB na pull, `.gitlab-ci.yml:433`-komentár WIKI4AI-178) a reštart.

| krok | skutočná práca | odhad |
|---|---|---|
| 2.1 DB záloha (`pg_dump --format=custom` + `docker cp`) | 35 MB dát | **1–2 min** |
| 2.2 tar uploadov | bind mount `uploads`, nie DB | **1–3 min** (podľa počtu súborov) |
| 2.3 snímka stavu (2× `psql`) | 2 COUNT + history | **< 1 min** |
| 2.4 overenie čitateľnosti zálohy na `.219` | `pg_restore` do dočasnej PG | **3–6 min** (mimo okna výpadku) |
| 5.1–5.2 zálohovať compose | `cp` | **< 1 min** |
| 5.3 prepnúť tagy 4 obrazov (`sed`) | 4 riadky | **< 1 min** |
| 5.4 `docker pull` 4 obrazov | backend+frontend+mcp+embedding | **4–8 min** (sieť, dominantné); generálka `.219`: **12 s** — vrstvy boli lokálne z CI deployu, na `.4` prvé stiahnutie to nebude |
| 5.4 `docker compose up -d --pull never` | výmena kontajnerov | **< 1 min** |
| **Flyway V26→V49** | **Σ namerané 1 042 ms + V49 ≤ 10 ms** | **≈ 1,1 s**; generálka `.219` (prod dáta): **24 migrácií 0,53 s**, najdlhšia **V26 364 ms**, Java **V40 37 ms** |
| štart backendu (jar, JPA validate, wake backfill) | `Started Wiki4AiApplication` | **30–90 s** konzervatívne; generálka `.219`: **9 s** po `up -d` |
| 6.1 coord smoke (`coord_smoke.sh`, 22 GET) | read-only | **1–2 min** |
| 6.2 kompatibilitný diff (`api-docs`, list_tools) | read-only | **2–3 min** |
| **výpadok služby** (od `up -d` po smoke green) | — | **≈ 1,5–3 min** |
| **celé okna vrátane prípravy a overenia** | — | **≈ 15–25 min** |

**Namerané z generálky 2026-11-23 (`.219`, presná kópia prod dát, cieľ `05ac1b6c`):**
celý rebrík V26→V49 trval **0,53 s** (najdlhšia V26 364 ms, V40 37 ms), backend
`Started` **9 s** po `up -d`, pull 4 obrazov **12 s** (cache — na `.4` počítať 4–8 min).
**Rollback bol testovaný smerom nadol:** nasadenie `4db5cfe8` (baseline, bez V26–V49)
**nad schémou po V49** štartlo za **6 s** s `WARN` „schema newer“ (Flyway nevrací
verzie, len toleruje novšiu schému) a **zápis aj čítanie zo starej verzie fungovali**
— new columns sú nullable, takže rollback obrazom bez rollbacku schémy je funkčný
práve preto (§7.1). Okno výpadku sa generálkou potvrdzuje v spodnej polovici odhadu.

**Realistický plán:** začať **30 min** pred oknom (záloha + overenie zálohy bežia
**pred** výpadkom), výpadok sám **≤ 5 min**, po ňom 5 min sledovania logov. Ak `df -h`
pred pull-om ukáže voľné < 6 GB, pripočítaj prune (`.gitlab-ci.yml:450`,
`sh ci/prune-stale-images.sh prune …`) — inak sa incident WIKI4AI-178 zopakuje.

## 8. Čo sa pokazilo a ako sa to spozná

1. **Zlyhanie migrácie v polovici.** Spozná: backend **nikdy nenapíše
   `Started Wiki4AiApplication`** (skript restore na to čaká 60 s, tu je to signál),
   `docker logs wiki4ai-backend | grep -iE 'flyway|Migration.*failed'` ukáže verziu;
   `curl -s http://192.0.2.4:3016/actuator/health` zlyhá / frontend vráti 502.
   Konaj podľa 7.2.
2. **Smoke neprejde.** Spozná: `(a)`–`(d)` z 6.1 vracia 404/400/chýbajúce polia
   (napr. `work-items` zrazu nie je holý zoznam → porušenie 6.2). Konaj: 7.1 (starý obraz
   — aditívne migrácie to nebránia), potom **na dev** replikuj a oprav; na prod sa further
   zmeny robia znova celým runbookom, nie záplatou.
3. **Prod API odpovedá inak ako dev.** Spozná: porovnaj rovnaké curl z 6.2 na
   `http://192.0.2.4:3016` a `http://192.0.2.219:8086` a diffni `api-docs` JSON;
   potom zisti, či ide o rozdiel obrazu (`grep image:` v oboch compose) alebo schémy
   (`flyway_schema_history` oboch). Najčastejšia príčina: na prod nenasadzovali **493 commitov** (§1), takže prod obrázok ≠ main — nie regressia.
4. **Disk plný pred/cez pull** (WIKI4AI-178): `error saving credentials: … no space left
   on device` už pri `docker login`. Spozná: `df -h`; `sh ci/prune-stale-images.sh report`.
   Konaj: prune podľa `.gitlab-ci.yml:450` (na prod ručne, s rozvahou — maže tagy
   obrazov, nie dáta).
5. **Backend neštartuje vôbec, Flyway ani nezačal** (M2, nové): v logu je
   `IllegalStateException: jwt.secret is not set …` (`JwtUtil`, §11). Spozná:
   `docker logs wiki4ai-backend | grep -i 'jwt.secret'`. Konaj: doplniť premennú do
   prostredia stacku a `up -d` znova — v tom momente ešte žiadna migrácia nebola
   aplikovaná, takže stav DB sa nemenil.

## 9. Suchý prechod tohto runbooku (čo sa overilo bez SSH a čo nie)

Overené autorom k `daf2003` v izolovanom worktree (žiadne SSH, žiadny docker, žiadny prod):

- všetky `git` príkazy sekcii 1, 3.2, 6.2 (posledná veta) a 9 spustené skutočne — výstupy
  zodpovedajú textu (V25 prod / V29 main / 116 commitov / V30 len v `!4`, nič v `!5`/`!7`/`!8`/`!9`,
  `ci/compat` neexistuje, `coord_smoke.sh` nie je v žiadnej ref);
- `bash -n` na `scripts/wiki4ai-db-backup.sh`, `scripts/wiki4ai-db-restore.sh`,
  `scripts/verify-221.sh` (syntax OK);
- existancia citovaných súborov a riadkov (`git show origin/main:<súbor> | sed -n '<r>p'`);
- živé **read-only** MCP volania na koordinačné API (`actor_whoami`, `workitem_list`,
  `resource_list`) — endpopty žijú a `whoami` vracia `actorId`.

**Bez prístupu k prod sa overiť nedajú** (musí overiť riaditeľ, resp. generálka):
skutočná schéma na `.4` (`flyway_schema_history`), mená kontajnerov a bind-mount cesta
uploadov na `.4`, funkčnosť deploy jobu (fix bol na hostiteľovi), existancia
`scripts/coord_smoke.sh` na dev hostiteľovi, čitateľnosť zálohy (2.4), samotná generálka
(4) a nasadenie (5).

**Overené M2 k `d052779` (2026-11-23)** — git v izolovanom worktree + **read-only SQL**
na dev `.219` (len `SELECT`; žiadny DDL/DML, žiadny nový kontajner, žiadny zápis):

- `git fetch --unshallow` (clone bol shallow → `4db5cfe8` neexistoval), potom príkazy §1,
  §3.1, §3.2 skutočne spustené: **493 commitov**, frontier **V49**, prod frontier **V25**,
  **V40 je Java migrácia** a v `resources` nie je;
- prečítaných **24 SQL súborov V26–V49** + `V40__migrate_label_dependencies_to_native.java`
  a `LabelDependencyMigration` — klasifikácia (a)/(b)/(c) v §3.3 je zo súborov;
- `flyway_schema_history` na dev: **namerané `execution_time`** pre V26–V48 (§3.4),
  `success=false` riadkov **0**, dev je na **V48**;
- **41 COUNTov** a veľkosť DB (§3.4) — SELECT-only;
- prečítaný kód premenných: `JwtUtil`, `WakeSecretCrypto`, `WakeService`,
  `WakeSecretBackfillRunner`, `DshDeliveryAdapter`, `WebhookDeliveryAdapter`,
  `ExternalAdapterProperties`, `ExternalAdapterRegistry`, `ExternalSource`,
  `InitialAdminBootstrap`, `ImageStorageService`, `docker-compose.yml` — dôsledky
  „čo sa stane, ak chýba“ v §11 sú citácie, nie odhady;
- `ci/compat/*` **existuje** a CI má joby `compat-openapi`/`compat-mcp`/`api_compat` (§6.2).

**Bez prístupu k prod sa overiť nedajú** (musí overiť riaditeľ, resp. generálka):
skutočná schéma na `.4` (`flyway_schema_history`), mená kontajnerov a bind-mount cesta
uploadov na `.4`, **obsah prostredia/.env prod stacku** (či `JWT_SECRET`,
`POSTGRES_PASSWORD`, `MCP_JWT_TOKEN` skutočne sú — §11 tvrdí, že prod ich má, lebo prod
beží; to je inferencia, nie meranie), funkčnosť deploy jobu (fix bol na hostiteľovi),
čitateľnosť zálohy (2.4), samotná generálka (4) a nasadenie (5).
**Nenamerané:** čas V49 (dev je na V48, V49 na dev ešte nebehla) — odhad ≤ 10 ms v §3.4.
**Predpoklad, nie fakt:** že dev `.219` má objemovo rovnaké dáta ako `.4` (beriem to
ako podklad od riaditeľa); ak sa objemy líšia, prepočítaj §3.4 podľa vlastných COUNTov.

**Overené generálkou 2026-11-23 (riaditeľ, `.219` = presná kópia prod dát):** väčšina
vyššie uvedených „nedajú sa overiť“ je teraz overená na kópii — rebrík V26→V49 reálne
prebehol (0,53 s, §7.3), V49 áno behla (čas v `flyway_schema_history`, odhad §3.4
platí), mená kontajnerov a bind-mounty sedeli, `up -d` + smoke prešli, rollback
`4db5cfe8` nad V49 schémou prešiel (6 s, WARN „schema newer“, čítanie/zápis OK),
objemový predpoklad M2 sa potvrdil (kópia, nie kópia „objemovo podobná“).
**Na `.4` stále overené nie je:** skutočná schéma a `.env` prod stacku, mená
kontajnerov na `.4`, pull čas bez cache (generálovná 12 s bola na cache).

## 10. Poznámka k procesu (D-84, prísna cesta)

- Commity pôvodného MR M1 majú trailer `Agent: M1`; commity tejto aktualizácie majú
  trailer `Agent: M2`.
- **KOREKCIA M2: pipeline na MR dnes BEŽÍ.** `workflow: rules` sú
  `.gitlab-ci.yml:5-10` (`merge_request_event`, potlačenie duplicitnej branch pipeline),
  takže aj docs-only MR má test/build/compat joby a **green pipeline je podmienka zlúčenia**.
  Pôvodné tvrdenie („MR pipeline ešte nie je zavedená“) je prekonané — zavedli ju práve
  `ci/compat/*` (§6.2).
- Prísna cesta pre docs-only MR (standing príkaz riaditeľa, 2026-11-23): autor **nedrží
  review**, na zelenej pipeline zlúčí sám `PUT /projects/87/merge_requests/<iid>/merge`
  s `sha` a `should_remove_source_branch: true`, a over `git merge-base --is-ancestor`.
  Docs-only MR **nesmie** pridať migráciu ani kód — keby pridal, mení rebrík (§3.2).

## 11. Premenné prostredia a secrety, ktoré backend vyžaduje (nové od V25)

Zdroj: `backend/src/main/resources/application.yml`, `application-postgres.yml`,
`docker-compose.yml` a kód, ktorý si nevezie default. **Žiadna z týchto premenných nie je
v repozitári s hodnotou** — stráž `LiveAdapterSecretGuardTest` to drží pre externé trackery.
Stĺpec „ak chýba“ je **citácia správania kódu**, nie odhad.

**Audit citácií (M3, 2026-11-23, k commitu `a6babda`):** každá citácia `súbor:riadok` v tomto
dokumente bola prečítaná na maine — 42 citácií s uvedeným súborom plus holé `:NN` odkazy, ktoré
zdedia súbor z riadku. Sedí všetko (vrátane čísel v migračných súboroch v §3.3 a defaultov v
§11.3); **jedna citácia bola chybná a je opravená nižšie** (rotácia `JWT_SECRET`). Nová zmena
v tomto dokumente preto túto kontrolu zopakuje, ak sa posunú riadky.

### 11.1 Povinné — bez nich backend (alebo stack) nespustíš (prod ich musí mať, inak by nebežil)

| premenná | kde sa číta | povinná | čo sa stane, ak chýba |
|---|---|---|---|
| `JWT_SECRET` | `application.yml:99` → konštruktor `JwtUtil` (`config/JwtUtil.java:84-112`) | **ÁNO** | `IllegalStateException: jwt.secret is not set. Generate a long random value and export it as JWT_SECRET (at least 32 bytes)…` — **hodené v konštruktore, štart aplikácie sa abortuje**, backend neposlúži ani jeden request. Samostatné chyby: `jwt.secret is still the publicly known placeholder value…` a `jwt.secret is too short: N bytes, minimum 32`. Compose to chytí skôr: `docker-compose.yml:54` (`${JWT_SECRET:?…}`). **Rotácia invaliduje všetky JWT aj refresh tokeny** — oba typy sa podpisujú tým istým kľúčom: `JwtUtil.java:113` (`Keys.hmacShaKeyFor(secretBytes)`) a `signWith(secretKey)` pre `ACCESS` (`:44`) aj `REFRESH` (`:47`). **KOREKCIA M3 (overené 2026-11-23 na `a6babda`):** predchádzajúca citácia `(komentár :51-53)` bola **chybná** — `application.yml:51-53` je CORS blok a žiadny komentár o rotácii v YAML nie je. Tvrdenie platí, ale z podpisu tokenov, nie z YAML. |
| `POSTGRES_PASSWORD` | `docker-compose.yml:29` (backend `SPRING_DATASOURCE_PASSWORD`) a `:82` (db service) | **ÁNO** (compose `:?`) | `docker compose up` odmietne start s menom premennej. **Pasca:** `application-postgres.yml:7-8` má hardcodovaný placeholder `wiki4ai/wiki4ai` — ak prostredie premennú nenastaví, backend skúsi placeholder a padne na prihlásení (HikariPool), nie na migrácii. |
| `MCP_JWT_TOKEN` | `docker-compose.yml:138` (mcp service) | **ÁNO** (compose `:?`) | compose odmietne start. Prázdna hodnota = **OPEN** MCP endpoint bez Bearer kontroly (komentár `:117-137`) — preto `:?`. Na dev je to vault 101; prod má vlastný token. **MERANÉ 2026-11-23 (M2, read-only sonda): tvrdenie „prod má vlastný token“ NEPLATÍ** — `MCP_JWT_TOKEN` nie je nastavený v dockge stackoch `.219` ani `.4`: SSE sa otvorí bez Bearer, `tools/list` vráti 108 (dev) / 52 (prod) nástrojov a `tools/call list_projects` vráti reálne dáta. Nález + návrh opravy: **WIKI4AI-252** (owner krok: nastaviť env v oboch stackoch; kód: fail-closed default v `mcp_server.py`). Overenie po náprave: `curl -N http://<host>:8099/sse` bez hlavičky musí vrátiť **401**, nie stream. |
| `SPRING_PROFILES_ACTIVE=postgres` | `docker-compose.yml:23` | **ÁNO** (v stacku) | bez neho backend spadne na H2 dev profil a **odmietne** `jdbc:postgresql` URL (nájdené pri WIKI4AI-76). Nie je to secret, ale je to povinná premenná. |

**Kam sa `:?` vzťahuje (M2, dôležité):** vyššie uvedené `:?` je stráž **v repozitárnom
`docker-compose.yml`**. Prod `.4` beží na **dockge stacku**
(`/mnt/ssd240/docker/dockge/stacks/wiki4ai/compose.yaml`), ktorý tento súbor nepoužíva —
jeho `compose.yaml` môže `:?` mať, ale nemusí. Preto **jediná stráž, ktorá na prod
skutočne garantuje `JWT_SECRET`, je fail-fast v `JwtUtil`** (a ten padá až **po** spustení `up -d`, nie pred ním). Preto §5 pridáva krok 4a (kontrola premenných **pred** `up -d`)
a §12 bod 4 ju dáva vlastníkovi. To, že prod tieto premenné má, je **inferencia z toho,
že prod beží** — ich hodnoty sa na `.4` neoverovali (§9).

### 11.2 Nové od V25 — presne toto prod na commite `4db5cfe8` ešte nepotreboval

| premenná | kde sa číta | povinná | čo sa stane, ak chýba |
|---|---|---|---|
| **`WIKI4AI_WAKE_SECRET_KEY`** (V37 `secret_ciphertext`) | `application.yml:202` → `WakeSecretCrypto` (`service/wake/WakeSecretCrypto.java:61-81`) | **NIE pre štart** | **Štart nespadne.** Nenastavená → `log.warn("wiki4ai.wake.secret-key is not set: wake secrets are stored in plaintext. Set WIKI4AI_WAKE_SECRET_KEY to a base64 256-bit key to encrypt them at rest.")`; write path uloží secret do **plaintext** stĺpca `secret` (`WakeService.java:156-160`) a backfill je no-op (`WakeService.java:411-413`, `WakeSecretBackfillRunner`). Nastavená, ale zle (nie base64 / nie 32 B) → `log.error(… "is not a base64-encoded 32-byte key; wake secrets keep being stored in plaintext (status quo ante)")`, kľúč sa **počíta ako nenastavený**, štart opäť nespadne. Generovanie: `openssl rand -base64 32`. |
| `WIKI4AI_JIRA_BASE_URL`, `WIKI4AI_JIRA_TOKEN`, `WIKI4AI_JIRA_EMAIL` (WIKI4AI-231 MR2, nadväzuje 237) | `application.yml:265-267` → `ExternalAdapterProperties` (`external/live/ExternalAdapterProperties.java:23-27`) | **NIE** | Prázdne = **žiadny adaptér** (`isConfigured()` je false, `:55-56`). Dôsledok: volanie na tracker hodí `ExternalAdapterException("no jira adapter is configured — set wiki4ai.external.jira…")` (`ExternalAdapterRegistry.java:43-44`), čo `GlobalExceptionHandler.java:235-238`
  mapuje na `HttpStatus.SERVICE_UNAVAILABLE` = **503** (komentár `application.yml:258-260`); sync loop MR3 nič neprepíše. **Štart backendu sa nemení.** |
| `WIKI4AI_GITHUB_BASE_URL`, `WIKI4AI_GITHUB_TOKEN` | `application.yml:269-270` | **NIE** | to isté ako Jira. **Zdroj trackeru je `jira` alebo `github`** — `ExternalSource.java:16-17` a `CHECK (source IN ('jira','github'))` (V44). **GitLab adaptér neexistuje**; GitLab PAT (vault 24) nie je premenná backendu (§12). |
| `EMBEDDING_BASE_URL` | `application.yml:276` (default `http://localhost:8030`, v compose `http://embedding:8030`) | NIE | sidecar nedosiahnuteľný → vyhľadávanie **klesne na text-only**, nikdy to nie je hard failure (komentár `:273-275`). |
| `ADMIN_INITIAL_USERNAME`, `ADMIN_INITIAL_PASSWORD` | `application.yml:113-114` → `InitialAdminBootstrap` | NIE | uplatnia sa **len kým je `users` prázdna** (`userRepository.count() > 0` → skip). Na prod (4 používatelia, §3.4) **nulový efekt**. Pri prázdnej DB bez nich: `log.warn("Initial admin bootstrap SKIPPED: admin.initial.username (env ADMIN_INITIAL_USERNAME) is not set…")` a inštancia je UNINITIALIZED (first-run setup cez WebUI). |
| `AUTH_REGISTRATION_OPEN` | `application.yml:124` | NIE | default = registrácia otvorená len kým neexistuje účet, potom 403. Na prod odporučené `false`. |
| `WIKI4AI_SEED_ENABLED` | `application.yml:139` (default `true`) | NIE | seed beží len keď sú `users` **aj** `projects` prázdne → na prod **no-op**. (`FirstRunDocSeeder` vie hodiť `IllegalStateException` o chýbajúcich seed obrázkoch, ale len na čerstvej inštalácii.) |
| `UPLOAD_DIR` | `application.yml:129` (default `/uploads`) → `ImageStorageService` (`:77-91`) | NIE (ale bind-mount áno) | `@PostConstruct init()` pri nevytvoriteľnom adresári len `log.warn(… "will be created lazily on first upload")` → **štart nepadá**, ale prvé nahratie obrázka zlyhá. Na prod je to bind-mount, nie premenná — over `grep -A3 uploads compose.yaml`. |

### 11.3 Voliteľné laditeľné (defaulty stačia, produkcia ich nepotrebuje meniť)

`MULTIPART_MAX_FILE_SIZE`/`MULTIPART_MAX_REQUEST_SIZE` (`:12-13`),
`WIKI4AI_SEARCH_SEMANTIC_MIN_SIMILARITY` (`:146`), `WIKI4AI_RATE_LIMIT_RPS`/`_WINDOW_MILLIS`
(`:154-155`), `WIKI4AI_WORK_ITEMS_LEASE_MINUTES`/`_SWEEP_MILLIS`/`_SCHEDULING` (`:171-173`),
`WIKI4AI_RESOURCES_RESERVATION_TTL_MINUTES`/`_REAPER_INTERVAL_MS`/`_SCHEDULING` (`:188-190`),
`WIKI4AI_PRESENCE_STALE_MINUTES` (`:214`), `WIKI4AI_ESCALATION_APPROVAL_MINUTES` (`:227`),
`WIKI4AI_AVAILABILITY_WINDOW_CLOSING_MINUTES`/`_DUE_WINDOW_MINUTES` (`:244-245`),
`WIKI4AI_HEALTH_CONTEXT_THRESHOLD`/`_COMPACTION_THRESHOLD`/`_COMPACTION_WINDOW_MINUTES`
(`:254-256`). Všetky majú rozumný default v zátvorke `${…:default}` — bez nich backend
štartuje a správa sa podľa defaultu.

## 12. Checklist vlastníka (owner) pred nasadením

Toto **nerobia agenti ani manager** — je to vec vlastníka (prípadne riaditeľ ním poverený).
Poradie je zmysluplné: veci 1–3 sa robia **pred** deploy, nie po ňom.

1. **Rotácia GitLab PAT (vault záznam 24).** Over, že token ešte platí, inak stroskotuje
   `docker login` na registry aj API kontroly v §3.2:
   `curl -s -o /dev/null -w '%{http_code}\n' --header "PRIVATE-TOKEN: $PAT" https://git.example.com/api/v4/projects/87`
   → očakávaj `200`. Nový token **len do vaultu**, nikdy do dokumentu, skriptu ani logu.
2. **Smoke token (agent token, vault 132–136).** Smoke v §6.1 bez neho končí **exit 2**
   (`scripts/coord_smoke.sh:50-51`: „chýbajúci alebo odmietnutý token“). Over ho **pred**
   deploy proti dev: `actor_whoami` musí vrátiť `actorId`. Ak token nechceš riskovať na prod,
   vytvor **dedikovaný smoke token** s minimálnym rozsahom a po nasadení ho zruš —
   plaintext tokenu sa ukáže raz, v DB je hash (V18).
3. **Wake key: `WIKI4AI_WAKE_SECRET_KEY` — vygenerovať a nastaviť PRED deploy.**
   `openssl rand -base64 32`, vložiť do prostredia prod stacku (nie do compose súboru
   v repozitári). Dôvod poradia je v §11.2: bez kľúča wake **funguje**, ale secret leží
   plaintextom v `actor_wake_configs.secret`; ak raz začneš šifrovať a kľúč potom zmeníš
   bez re-encryptu, **wake pre tohto aktora prestane fungovať**
   (`DshDeliveryAdapter.java:74-77` / `WebhookDeliveryAdapter.java:73-76`:
   „wake secret is encrypted at rest but wiki4ai.wake.secret-key is not configured“).
   **KOREKCIA k zadaniu:** tvrdenie „bez wake key wake nefunguje“ nie je to, čo kód robí —
   bez kľúča wake funguje a len nešifruje. Nefunguje až **po** rotácii kľúča pri šifrovaných
   radoch. Preto: nastaviť pred prvým zápisom secretu a **nerotovať** bez plánu.
4. **Over, že prod stack naozaj má `JWT_SECRET`, `POSTGRES_PASSWORD`, `MCP_JWT_TOKEN`.**
   Bez `JWT_SECRET` backend **neštartuje vôbec** (§11.1, §8 bod 5). Toto je jediná premenná,
   ktorej absencia pretvorí nasadenie na výpadok. **MERANÉ 2026-11-23:** `MCP_JWT_TOKEN`
   v stackoch **nie je** (dev aj prod MCP endpoint je otvorený) — pozri §11.1 riadok
   `MCP_JWT_TOKEN` a **WIKI4AI-252**; owner krok pred ostrým deploy: nastaviť v oboch
   stackoch a overiť 401 bez Bearer.
5. **Rozhodnutie: tracker tokeny sa na prod zatiaľ NEVYPĹŇAJÚ** (rozhodnutie riaditeľa,
   2026-11-23). Dôsledok je degradácia, nie výpadok: externé volania vracajú 503, sync
   loop nič neprepíše (§11.2). Keď sa zapnú, idú **len** z prostredia.
6. **Súhlas s oknom a termínom.** Runbook predpokladá, že sa nasadzuje raz na konci šprintu
   so súhlasom vlastníka (§0). Okno: §7.3 (≈ 15–25 min vrátane prípravy, výpadok ≤ 5 min).
7. **Záloha a jej čitateľnosť (§2.1–2.4) sú podmienka.** Bez prečítaného
   `pg_restore --list` sa nenasadzuje — to isté platí pre tar uploadov (§2.2).
8. **V deň nasadenia znovu over frontier migrácií** (§3.2). V49 sa objavila deň pred
   touto aktualizáciou; zajtra môže byť V50.
