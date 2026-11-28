# dev-smoke.py — trojstavová smoke brána pre dev (.219:8086)

Skript overí **funkcie nasadené na dev**, nie text v repozitári. Karty 225, 231,
236, 237, 238, 244 majú podmienku „dev overenie“ — tento skript je ten
opakovateľný kus kódu, ktorý ju uzatvára.

## Prečo tri stavy

Deploy na dev je mimo hranice agenta, takže smoke sa volá aj **pred** deployom.
Každá kontrola hlási jedno slovo:

| slovo | význam | vplyv na návratový kód |
|---|---|---|
| `PASS` | nasadené a sedí, doložené odozvou (nie len 200) | — |
| `NOT_DEPLOYED` | na nasadenej build-e to ešte nie je (404 „No endpoint“, alebo 200 bez nového poľa) | **nie je chyba** |
| `FAIL` | prostredie odpovedalo a správa sa nesprávne, alebo vôbec neodpovedalo | 1 |
| `SKIP` | dôkaz dnes nie je možné vytvoriť (bez kredenciala, base nie je dev, adaptér zdroja nenakonfigurovaný) | — |

Rozhoduje **jediná funkcia** `classify()` v `ci/dev-smoke.py`; jej test je
`ci/tests/test_dev_smoke_classifier.py` — práve tam vznikajú klamné zelené, ak
sa `NOT_DEPLOYED` zamieňa za `FAIL` (brána pred deployom) alebo za `PASS`
(falošná istota po deployi). Skript končí 0, ak nie je žiadne `FAIL`.

## Spustenie

```bash
WIKI4AI_TOKEN=<token agenta> python3 ci/dev-smoke.py --base http://192.0.2.219:8086
# test klasifikátora (čistá funkcia, bez siete):
uv run --with pytest pytest ci/tests/test_dev_smoke_classifier.py
```

Len štandardná knižnica, žiadne závislosti. Token **výhradne z prostredia**
(`--token-env NAME` pre iný názov premennej) — nikdy argument, nikdy výstup.

## Bezpečnostné stráže

- Mutácie len keď `--base` obsahuje `192.0.2.219`; mimo dev všetky
  mutačné kontroly `SKIP`-nú. Na `.4` skript nič neprepíše.
- Prvý zápis predchádza `GET /api/v1/actors/whoami`.
- Voľný obsah má predponu `smoke-` (projekt `smoke-dev-smoke`, actor
  `smoke-dev-smoker`, položky `smoke-item-a|b`, externalRef `SMOKE-9…`).
- Idempotentné: druhý beh data znovupoužije, nič cudzie nemaže.
- Externý tracker sa zámerom dotkne len kontroly `ext-create-*` — na dev bez
  adaptera odpovedajú explicitnou 503/409, žiadna sieť von neprenechá.

## Pokryté kontroly

`kinds-validation-236-238` (400 s 9 kindmi), `deadline-escalation-inbox-238`
(stream `escalation` v inboxe ownera), `deadline-in-approvals-238`,
`waiting-ms-approvals-238` / `waiting-ms-questions-238` (hodnota rastie s
vekom), `extref-valid/invalid/clear-237`, `ext-create-already-bound/unconfigured-237`,
`mappings-empty-231`, `drift-zero/decreased-231-237`, `wake-log-225` (žiadne
tajomstvo v odpovedi), `queue-get/set/dense-244` (dva POST → husté pozície
1..n bez duplicít), `inbox-get-no-write-238` (GET neposunie seen-marker).

## Prečo nie je v `.gitlab-ci.yml`

CI job by bežal na čerstvom runneri bez dev kredenciala a bez istoty, že dev
obsluhuje práve zliatý main — tlak napojiť ho do pipeline by viedol k uloženiu
tokenu do CI a k zelenej, ktorá nič netvrdí. Nech sa volá ručne po deployi;
napojenie na dohodu s riaditeľom (token v CI + health-check dev pred jobom).
