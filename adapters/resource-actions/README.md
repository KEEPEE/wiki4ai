# Referenčný adaptór akcií na hranici okna (WIKI4AI-251, časť E)

**Nič z tohto adresára sa nikam nenasadzuje.** Repozitár obsahuje referenciu: adaptér,
jeho allowlist a ukážku inštalácie na stroj `.207`. Kto ho chce prevádzkovať, kopíruje
súbory sám a sám rozhoduje, kam.

## Čo toto je

Wiki deklaruje a publikuje; adaptér vykonáva a hlási.

```
wiki                                   adaptér (tento adresár, na hostiteľovi)
────                                   ───────────────────────────────────────
resource_actions (V45)   ──publikuje──► GET /api/v1/resources/due-actions?now=
  okno Po–Pi 07:00–21:30                 → [{resourceKey, action: on_start|on_stop,
  boundary z kalkulátora ±2 min            kind: wol|command|webhook, payload, at, atUtc}]

resource_action_results (V47) ◄─potvrdí─ POST /api/v1/resources/{key}/action-results
                                          → {action, kind, at, status, detail, adapter}
```

Wiki **nikdy** nič nevykoná. V tomto repozitári nie je žiadny kód, ktorý by poslal
magic packet, otvoril shell alebo odoslal webhook na základe plánu. Presne preto je
`resource_actions` dátový riadok a nie hook: wiki sa môže mýliť o hostiteľovi bez toho,
aby sa ho niekedy dotkol.

## Príkaz

```
python3 adapter.py run-once --resource demo-pc-207 [--dry-run] [--since ISO] [--no-since]
```

Jeden cyklus: prečíta due-actions, vyfiltruje akcie tohto zdroja, vykoná ich a výsledok
potvrdí späť na wiki. Beží z cronu alebo systemd timeru **po 1 minúte** — a aj pri dlhšom
intervale už hranicu nestratí, lebo sa pýta „čo pribudlo od posledného behu“ (kapitola
*Pásmo, interval a medzira* nižšie, WIKI4AI-257).

Premenné prostredia (nikdy nie na príkazovom riadku):

| premenná | význam |
|---|---|
| `WIKI4AI_BASE_URL` | základ API, napr. `http://192.0.2.219:8086/api` |
| `WIKI4AI_TOKEN`    | bežný token adaptéra (`w4a_…`) — **nie** admin |
| `WIKI4AI_ADAPTER_ID` | voliteľné ID, ktoré sa posiela v hlásení (default hostname) |

Exit kódy: `0` nič nebolo `failed` · `1` aspoň jedna akcia zlyhala alebo je pokazený
allowlist · `2` wiki API nie je dostupné.

## Bezpečnostné pravidlo: reťazec z DB nie je príkaz

Toto drží celý adaptér a je to pravidlo, ktoré sa nedá uvoľniť „len rýchlo“:

- `payload.cmd` z due-actions je **meno** (`night-off`), nie príkazový reťazec.
- Spustí sa **iba** ak je to meno v `allowlist.json` **vedľa adaptéra**, a to ako argv
  zoznam (`[cesta]`), **bez `shell=True`**. Žiadne metaznaky, žiadne delenie reťazca.
- Mimo allowlistu adaptér akciu odmietne a nahlási `skipped_allowlist`. To nie je chyba —
  je to bezpečnostné rozhodnutie hostiteľa, a preto je to samostatný status v logu.
- Prázdny allowlist je platný a bezpečný default: hostiteľ, ktorý nič nemenuje,
  nespustí nič.

Dôsledok: admin (ani kompromitovaný admin) nemôže cez wiki spustiť na `.207` nič, čo
`.207` sám nemenuje. **Hostiteľ rozhoduje, čo vykoná; wiki to nevie vynútiť** — a wiki
na to nemá ani kredenciál.

```json
{
  "night-off": "/usr/local/sbin/night-off.sh"
}
```

Cesta je absolútna a súbor patrí rootovi (`chmod 755`), aby ho nemohol prepísať
niekto, kto má právo do wiki.

## Pásmo, interval a medzira (WIKI4AI-257)

`GET /resources/due-actions` hľadá hranicu v pásme `[now-2min, now+2min]` — široké je
**4 minúty**. Timer po 5 minútach je o minútu dlhší, než pásmo dokáže prehľadať:

```
beh 21:27  →  pásmo 21:25 … 21:29
beh 21:32  →  pásmo 21:30 … 21:34   (21:30 sedí na dolnej hrane, ešte ju vidí)
beh 21:28  →  pásmo 21:26 … 21:30   (21:30 sedí na hornej hrane)
beh 21:33  →  pásmo 21:31 … 21:35   (21:30 už mimo — nikto ju nevidel)
```

Ktorá z tých dvoch ciest nastane, závisí od toho, kedy timer nabehol. Pri druhej hranica
**neponúkne nikomu** a poweroff o 21:30 sa proste nekoná — ticho, bez chyby. Presne to sa
stalo pri prvom nasadení na Mac mini (2026-11-23) a obišli sme ho timerom po 60 s.
Obe opravy patria sem:

1. **interval 1 minúta** — pri pásme ±2 min žiadnu hranicu neprepustí a tá istá hranica sa
   vidí viackrát, čo dedup rovnako overí;
2. **`since`** — adaptér si do `state.json` píše okamih posledného sweepu a ďalší beh sa
   pýta od neho. Pásmo sa posunie dozadu, nie dopredu: adaptér nepotrebuje vedieť
   budúcnosť a interval časovača prestáva byť pretek s dĺžkou pásma.

Okamih, ktorý sa ukladá, je **ten, ktorého odpovedal server** (`nowUtc` z odpovede), nie
lokálne hodiny hostiteľa — hostiteľ s ponáhľanými hodinami by inak dostal
`400 since is after now` a adaptér by tvrdohlavo zlyhával. Server sa pozerá dozadu
najviac **15 minút** (`wiki4ai.availability.due-lookback-max-minutes`) a keď siahne na
strop, odpoveď povie `sinceCapped: true` a adaptér to vypíše do logu. Vynechaná hranica
tak nikdy nevyzerá ako „nič nebolo na čas“.

Odpoveď navyše vracia `windowStart` a `windowEnd` — pásmo, ktoré sa naozaj prevetrilo.
Konzument číta `windowStartUtc` / `windowEndUtc` (WIKI4AI-221): naivný tvar je UTC, ale
bez `Z`, a pásmo, ktoré sa musí interpretovať, je presne tá nejasnosť, kvôli ktorej
pásmo v odpovedi je.
`--since <ISO>` je operatorov zásah pri otázke „prečo sa to nevykonal“, `--no-since`
vráti staré správanie ±window okolo teraz.

## Idempotencia

Tá istá hranica sa vidí viackrát — pri 1-minútovom intervale aj štyrikrát. `state.json`
vedľa adaptéra si pamätá posledné spracované `at` pre dvojicu `(resource, action)`.
Druhý pohľad akciu nevykoná, nahlási `skipped_duplicate`. Je to práve dedup, kto drží
akciu na **práve raz** vtedy, keď `since` ukáže tú istú hranicu dvakrát.

Ten druhý riadok v `resource_action_results` nie je šum — je to dôkaz, že dedup funguje.
Preto backend nemá `UNIQUE(resource_id, direction, boundary_at)`: dve položky tej istej
hranice (`ok`, potom `skipped_duplicate`) sú očakávaný tvar logu.

Stav zaznamenáva hranicu ako **videnú**, nie ako **úspešnú**. Zlyhaná akcia sa na ďalšom
kole neopakuje, pretože WoL bez odpovedy a WoL, ktorý fungoval, vyzerajú z pohľadu
adaptéra rovnako — a opakovať akciu každú minútu je presne ten vedľajší účinok, ktorý
tento adaptér nerobí. Zlyhanie sa nahlási (`failed`) a operátor koná.

## `--dry-run`

```
python3 adapter.py run-once --resource demo-pc-207 --dry-run
```

Žiadny socket, žiadny proces, žiadny POST, žiadny zápis do `state.json`. Vypíše sa, čo by
adaptér urobil. (GET due-actions je read — ten sa vykoná, lebo bez neho adaptér nevie, čo
by robil.)

## Ukážka: stroj `.207` (demo-pc-207) a Mac mini

Dva hostitelia, dva rôzne allowlisty, jeden adaptér.

| | Mac mini | `.207` |
|---|---|---|
| rola | ráno zobudí herný PC | večer sa sám vypne |
| akcie | `on_start` = `wol` na MAC `.207` | `on_stop` = `command` `night-off` |
| allowlist | **prázdny** — WoL a webhook nepotrebujú allowlist | `{"night-off": "/usr/local/sbin/night-off.sh"}` |
| timer | po 1 minúte | po 1 minúte |

Deklarácia na wiki (admin, raz):

```
PUT /api/v1/resources/demo-pc-207/availability
    {"days": "Mon-Fri", "fromTime": "07:00", "toTime": "21:30", "tz": "Europe/Bratislava"}

PUT /api/v1/resources/demo-pc-207/actions
    {"onStart": {"kind": "wol",     "payload": {"mac": "AA:BB:CC:DD:EE:FF"}},
     "onStop":  {"kind": "command", "payload": {"host": "herne-207", "cmd": "night-off"}}}
```

O 07:00 padne `on_start` → Mac mini pošle magic packet. O 21:30 padne `on_stop` → `.207`
si spustí `night-off` **len preto, lebo ho má vo svojom allowliste**.

### `.207` — systemd (nie cron)

`OnCalendar=*-*-* 00/1:00:00` by bol omyl — to je každú 1 **hodinu**. Opakovanie po
1 minúte je `OnUnitActiveSec`, a ten vyžaduje `OnBootSec` v `[Timer]`, nie kalendár.
(Pred WIKI4AI-251 tu bolo 5 minút. Pásmo `due-actions` je široké 4 minúty, takže
5-minútový timer dokáže hranicu minúť — kapitola *Pásmo, interval a medzira*.)

`/etc/systemd/system/wiki4ai-adapter@.service`:

```ini
[Unit]
Description=Wiki4AI resource-action adapter (%i)
Wants=wiki4ai-adapter@%i.timer

[Service]
Type=oneshot
# Adaptér je Python 3.12+ a potrebuje iba štandardnú knižnicu.
ExecStart=/usr/bin/python3 /opt/wiki4ai/adapters/resource-actions/adapter.py run-once --resource %i
EnvironmentFile=/etc/wiki4ai/adapter.env
User=wiki4ai
Group=wiki4ai
# Tvrdé hranice: adaptér nepotrebuje write do /etc, ani write kamkoľvek okrem svojho
# adresára (state.json). Allowlist je pre neho read-only.
NoNewPrivileges=yes
ProtectSystem=strict
ReadWritePaths=/opt/wiki4ai/adapters/resource-actions
PrivateTmp=yes
# Príkaz z allowlistu je jediné, čo smie vzniknúť; žiadny shell z DB reťazca.
RestrictAddressFamilies=AF_INET
```

`/etc/systemd/system/wiki4ai-adapter@.timer`:

```ini
[Timer]
# Každú minútu od aktivácie unit — nie kalendár. (OnCalendar=*-*-* 00/1:00:00
# by znamenalo každú 1 HODINU.) WIKI4AI-257: 5 minút tu bolo preto, lebo pásmo
# due-actions je ±2 min — no 4-minútové pásmo pri 5-minútovom intervale má medziru
# a hranica sa nikdy neponúkne. 1 minúta medziru nenecháva.
OnBootSec=2min
OnUnitActiveSec=1min
# systemd default je AccuracySec=1min, čo by z 1-minútového timeru urobilo až
# 2-minútové oneskorenie. 10 s drží interval blízko skutočných 60 s.
AccuracySec=10s
Unit=wiki4ai-adapter@%i.service

[Install]
WantedBy=timers.target
```

```bash
systemctl enable --now wiki4ai-adapter@demo-pc-207.timer
systemctl list-timers 'wiki4ai-adapter@*'
journalctl -u wiki4ai-adapter@demo-pc-207.service -n 50
```

`/etc/wiki4ai/adapter.env` (root:root, `chmod 600`) — token nikdy nie v unit súbore,
lebo ten čítajú aj tí, čo by ho mali vidieť v `systemctl cat`:

```ini
WIKI4AI_BASE_URL=http://192.0.2.219:8086/api
WIKI4AI_TOKEN=w4a_…
WIKI4AI_ADAPTER_ID=herne-207
```

### Mac mini — launchd

`~/Library/LaunchAgents/org.wiki4ai.adapter.plist` (skratka; `StartInterval` 60 s —
WIKI4AI-257, predtým 300 s, čo je viac než 4-minútové pásmo `due-actions`):

```xml
<?xml version="1.0" encoding="UTF-8"?>
<plist version="1.0"><dict>
  <key>Label</key><string>org.wiki4ai.adapter</string>
  <key>ProgramArguments</key><array>
    <string>/usr/bin/python3</string>
    <string>/opt/wiki4ai/adapters/resource-actions/adapter.py</string>
    <string>run-once</string><string>--resource</string><string>demo-pc-207</string>
  </array>
  <key>StartInterval</key><integer>60</integer>
  <key>RunAtLoad</key><true/>
  <key>StandardOutPath</key><string>/tmp/wiki4ai-adapter.log</string>
  <key>EnvironmentVariables</key><dict>
    <key>WIKI4AI_BASE_URL</key><string>http://192.0.2.219:8086/api</string>
    <key>WIKI4AI_TOKEN</key><string>…z prostredia, nie z tohto súboru…</string>
    <key>WIKI4AI_ADAPTER_ID</key><string>mac-mini</string>
  </dict>
</dict></plist>
```

`StartInterval` počas spánku netickne. Po prebudení nabehne adaptér raz a `since` z
`state.json` doplní, čo medzitým pribudlo — no strop 15 minút je tu zámeraný: hranica
pred ôsmimi hodinami sa vykonávať nemá (stroj je dávno prebudený sám) a adaptér to povie
cez `sinceCapped`, nie ticho.

Na Mac mini je `allowlist.json` **prázdny** (`{}`): WoL a webhook nepotrebujú allowlist,
lebo adaptér nepúšťa žiadny proces. Prázdny allowlist tam nie je chyba — je to presne
ten stav, ktorý hovorí „tento hostiteľ nespustí nič“.

## Testy

```
python3 -m pytest adapters/resource-actions/tests -q
```

Bez siete: socket, subprocess a urllib sú mocknuté. Pokryté: magic packet na oba porty,
allowlist allow/deny, webhook POST, `--dry-run` bez vedľajších účinkov, dedup cez
`state.json`, tvar reportovaného tela.

Od WIKI4AI-257 aj to, čo robí rozdiel medzi „nič nebolo na čas“ a „nikto nám to nedal“:
falošný server (`BandServer`) **počíta pásmo** rovnako ako backend, takže test dokazuje,
že hranicu priniesol `since` — behy 21:25 a 21:30 s hranicou 21:27:30, vykonaná práve
raz; hranica videná dvakrat hlási `ok` a potom `skipped_duplicate`; kurzor v `state.json`
je serverový `nowUtc`, nie lokálne hodiny; beh, ktorý sa nedovolal, kurzor neposunie;
strop lookupu sa ozve do stderr a `--since` / `--no-since` sú v `--help`.
