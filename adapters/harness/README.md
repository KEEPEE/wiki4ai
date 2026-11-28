# Referenčný adaptér harnessu (WIKI4AI-223)

**Nič z tohto adresára sa nikam nenasadzuje.** Repozitár obsahuje referenciu: adaptér,
jeho testy a ukážku inštalácie. Kto mení harness, mení tento adresár — nie procesy okolo
neho.

## Čo je „výmenný adaptér“ a prečo existuje 223

Wiki nevie, v akom harnessu agent beží. Vie len to, čo jej adaptér nahlási: že actor je
živý, čo vidí vo vlastnej relácii, na čom stojí, a čo potrebuje od človeka. Tvrdenie karty
je:

> **výmena harnessu = výmena adaptéra, nie prerábka procesov**

Tento adresár je dôkaz toho tvrdenia. Jeden súbor, iba štandardná knižnica, žiadna
predpokladaná identita harnessu. Volá výhradne operácie, ktoré sú v snapshote
`docs/openapi/coordination-api.json` a ktoré má backend vo svojich kontraktoch
(`WorkItemCommentContract`, `ActorHealthService`, `ActorService`).

```
harness (hocjaký)                adaptér (tento adresár)          wiki4ai
────────────────                 ───────────────────────          ───────
tieň relácie, tool-use   ──►     adapter.py heartbeat      ──►    POST /api/v1/actors/{id}/heartbeat
compact, context okno    ──►     adapter.py event          ──►    POST /api/v1/actors/{id}/events
„nesmiem to urobiť sám“  ──►     adapter.py ask-approval   ──►    POST /work-items/{id}/comments
                                                                        kind=approval_request
„potrebujem odpoveď“     ──►     adapter.py ask-question   ──►    POST /work-items/{id}/comments
                                                                        kind=question
čakám na rozhodnutie     ──►     adapter.py wait-answer    ──►    GET  /work-items/{id}/comments
rozhodnutie človeka      ◄──     (rozhoduje človek, nie adaptér) ◄── POST /work-items/{id}/approvals/{requestId}/decision
predávam reláciu         ──►     adapter.py handoff        ──►    POST /work-items/{id}/comments
                                                                        kind=handoff
```

Adaptér **nie je** klient wiki UI ani MCP server. Je to jediná vrstva, ktorá pozná slová
konkrétneho harnessu (`running`, `compact`, `turn_error`). Všetko za ňou je kontrakt,
ktorý platí bez ohľadu na to, kto ho volá.

## Harness-koncept → kontrakt wiki4ai

| Koncept v harnessi | Kontrakt wiki4ai (overené v `main`) | Kľúče |
|---|---|---|
| **Žijem / som obsluhovateľný** (presence) | `POST /api/v1/actors/{id}/heartbeat` | `status` (`idle`\|`working`\|`busy`; `running` je alias `working`), `note` ≤ 256. Obe voliteľné. `state` je druhé meno pre tú istú slovnú zásobu (harnessy, ktoré to volajú „state“) — platí len keď `status` chýba. `sessionRef` a `contextUsedPct` sa **akceptujú a validujú, ale neukladajú**: kontext patrí do `event --type context_usage --pct`, relácia do `PUT /actors/{id}`. Server **škrtí druhé volanie do 30 s** a vráti 204 bez zápisu — nie je to chyba. |
| **Relácia** (sessionRef) | `PUT /api/v1/actors/{id}` | `sessionRef` ≤ 128. **Heartbeat ju neukladá** — akceptuje a validuje, stĺpec patrí runtime profilu (V39). Kto chce, aby relácia niekde bola, posielá ju týmto PUT. `--session-ref` to robí za vás. |
| **Čo vidím vo vlastnej relácii** (zdravie, 232) | `POST /api/v1/actors/{id}/events` | `eventType` ∈ `turn_error`\|`context_usage`\|`compaction_failed`\|`subagent_failed`\|`stuck`; `pct` 0..100 **povinné pri `context_usage`**; `detail` ≤ 512; `sessionRef` ≤ 128. **Neškrtí sa** — zlyhaná kompakcia je presne tá, ktorú by throttle prehltil. |
| **Pending decision: zmena na hostiteľovi** (240) | `POST /api/v1/work-items/{id}/comments`, `kind=approval_request` | payload `host`, `command`, `reason`, `risk`, `rollback`, `verification` — **všetkých šesť povinných**, všetky text. Voliteľné `patch`, `deadline`. Tajnú hodnotu do payload nepíš — referencuj ju (id vault entry). |
| **Pending decision: otázka** (246) | `POST .../comments`, `kind=question` | payload `blocking` (boolean), `deadline` (ISO 8601 date alebo date-time), `default_if_no_answer` (text) — **tri povinné**. Otázka bez termínu a fallbacku nie je otázka, je to `blocker`. |
| **Odpoveď prišla** (238/240/246) | `GET /api/v1/work-items/{id}/comments` (stránkované, `createdAt` ASC) | hľadaný záznam je `kind=decision` s payload kľúčom `approval_request_comment_id` == id **mojej** žiadosti, alebo `answers_question_id` == id **mojej** otázky. Auto-resolve má navyše `auto_resolved`/`policy_rule` — berieme ho rovnako, je to tá istá odpoveď, len ju napísala politika. |
| **Rozhodnem** (len človek) | `POST /api/v1/work-items/{id}/approvals/{requestId}/decision` | `{decision: approve\|deny, reason}`. Kľúče `approval_request_comment_id`/`approval_outcome` **nie sú pisateľné rukou** do komentára (422) — píše ich len tento door, a rozhodnúť môže len `human` actor, nie autor žiadosti. |
| **Predávam reláciu** (handoff) | `POST .../comments`, `kind=handoff` | payload `to_handle` (handle aktívneho actora tohto projektu), `context`. Voliteľný `checkpoint` blok: `goal`, `done[]`, `remaining[]`, `next` (WIKI4AI-226). |

## Príkazy

```
python3 adapter.py heartbeat    --actor 2 [--status working] [--note TEXT] [--session-ref REF]
python3 adapter.py event        --actor 2 --type context_usage --pct 87 [--detail TEXT] [--session-ref REF]
python3 adapter.py ask-approval --item 6 --host H --command C --reason R --risk K --rollback V --verification X [--patch P] [--deadline ISO]
python3 adapter.py ask-question --item 6 --text T --deadline ISO --default TEXT [--blocking]
python3 adapter.py wait-answer  --item 6 --request-comment ID [--timeout S] [--interval S]
python3 adapter.py decide       --item 6 --request ID --decision approve|deny --reason R
python3 adapter.py handoff      --item 6 --to HANDLE --context TEXT [--checkpoint FILE]
```

Každý subpríkaz má svoje `--dry-run`, `--base-url`, `--token` — píšu sa **za** subpríkaz (`adapter.py heartbeat --actor 2 --dry-run`), nie pred ním.

Premenné prostredia (nikdy nie na príkazovom riadku):

| premenná | význam |
|---|---|
| `WIKI4AI_BASE_URL` | základ API, napr. `http://192.0.2.219:8086/api` |
| `WIKI4AI_TOKEN` | agent token `w4a_…` viazaný na `actorId` — bez neho je heartbeat 401 |

Exit kódy: `0` operácia prebehla (heartbeat preskočený throttle oknom je tiež 0) ·
`1` API odpovedalo chybou alebo nie je dostupné · `2` zlý vstup **skôr, než sa volalo**,
alebo `wait-answer` vypršal čas.

## Idempotencia — a kde zámerne nie je

| Subpríkaz | Opakované spustenie |
|---|---|
| `heartbeat` | server škrtí druhé volanie do 30 s: 204, nič sa nezapíše. Adaptér to ani nehlási. |
| `event` | **neškrtí sa** — každá udalosť je samostatné deja-vu. Dvakrát `compaction_failed` = dve zlyhania, a presne to pravidlo pre alert potrebuje. |
| `ask-approval`, `ask-question`, `handoff` | **bez dedupu.** Komentáre sú append-only (WIKI4AI-148) a identita žiadosti je *id komentára*, ktoré adaptér vypíše. Harness volá **raz na rozhodovací bod**; druhé zavolanie vytvorí druhú žiadosť, a to je správne — nie je to tá istá veta. |
| `wait-answer` | read, idempotentné. |
| `decide` | idempotentné na serveri: druhý pokus **nenapíše druhý auditný záznam**, vráti súčasný pohľad. Zmeniť už vynesené rozhodnutie sa nedá — nahradzuje sa registrom rozhodnutí (WIKI4AI-229). |

## Príklad: generický harness

Pred nástrojom, ktorý mení hostiteľa — a len pred ním:

```bash
set -euo pipefail
ADAPTER="python3 /opt/wiki4ai/adapters/harness/adapter.py"

# 1) opýtať sa a nechať žiadosť na wiki (nie v proze, nie v terminali)
#    id žiadosti je to, čo adaptér vypíše na prvom riadku — sed je ukotvený na
#    prvý riadok, lebo druhý riadok môže byť „rozhodnuté okamžite“ a má iné id
ASK=$($ADAPTER ask-approval --item 6 \
        --host gpu-box-01 \
        --command "apt-get install -y cowsay" \
        --reason "ukážka, že adaptér nevie nič o hostiteľovi" \
        --risk     "nainštaluje balík navyše" \
        --rollback "apt-get remove -y cowsay" \
        --verification "cowsay hot" | sed -n '1s/.*komentár \([0-9]*\).*/\1/p')

# 2) počkať, kým rozhodnutie nepríde do relácie; JSON na stdout
if ANSWER=$($ADAPTER wait-answer --item 6 --request-comment "$ASK" --timeout 900); then
  OUTCOME=$(printf '%s' "$ANSWER" | python3 -c 'import json,sys; print(json.load(sys.stdin)["payload"].get("approval_outcome"))')
  [ "$OUTCOME" = "approved" ] && apt-get install -y cowsay || echo "zamietnuté, nepúšťam to"
else
  # 2 = nikto nerozhodol. Fallback je NIE „done“: blocker, alebo default otázky.
  echo "rozhodnutie neprišlo, stojím" >&2; exit 1
fi
```

Rovnaký tok v Python harnessi — adaptér je podproces, nie knižnica, takže ho ovláda
hocjaký jazyk:

```python
import json, subprocess

ADAPTER = ["python3", "/opt/wiki4ai/adapters/harness/adapter.py"]

def guarded(command, **fields):
    ask = subprocess.run(ADAPTER + ["ask-approval", "--item", "6",
                                    "--command", command] +
                         [x for k, v in fields.items() for x in (f"--{k}", v)],
                         capture_output=True, text=True, check=True).stdout
    request_id = int(ask.split("komentár ")[1].split()[0])
    wait = subprocess.run(ADAPTER + ["wait-answer", "--item", "6",
                                     "--request-comment", str(request_id),
                                     "--timeout", "900"],
                          capture_output=True, text=True)
    if wait.returncode != 0:
        raise RuntimeError("rozhodnutie neprišlo")
    return json.loads(wait.stdout)["payload"]["approval_outcome"] == "approved"
```

Heartbeat a zdravie patria do slučky harnessu, nie do rozhodovacieho bodu:

```python
subprocess.run(ADAPTER + ["heartbeat", "--actor", "2", "--status", "working",
                          "--session-ref", session_id], check=False)
# tesne pred tým, než relácia praskne:
subprocess.run(ADAPTER + ["event", "--actor", "2", "--type", "context_usage",
                          "--pct", str(pct)], check=False)
```

## Inštalácia: systemd service + timer (heartbeat každú minútu)

Adaptér je jednorazový proces — žiadny daemon. Opakovanie je vecou timeru, a preto je
presne taká istá vecou timeru aj zmena frekvencie.

`/etc/systemd/system/wiki4ai-harness-heartbeat.service`:

```ini
[Unit]
Description=wiki4ai harness heartbeat (actor 2)
After=network-online.target
Wants=network-online.target

[Service]
Type=oneshot
ExecStart=/usr/bin/python3 /opt/wiki4ai/adapters/harness/adapter.py heartbeat --actor 2 --status working
EnvironmentFile=/etc/wiki4ai/harness.env
# Exit 1 = API nedostupné. Nechceme, aby systemd z toho robil stav „unit je pokazený“:
# heartbeat, ktorý sa nepodarí, je fakt o dostupnosti wiki, nie o tomto stroji.
SuccessExitStatus=0 1
```

`/etc/systemd/system/wiki4ai-harness-heartbeat.timer`:

```ini
[Unit]
Description=wiki4ai harness heartbeat every minute
Requires=wiki4ai-harness-heartbeat.service

[Timer]
OnBootSec=30s
OnUnitActiveSec=60s
RandomizedDelaySec=10s
Unit=wiki4ai-harness-heartbeat.service

[Install]
WantedBy=timers.target
```

`/etc/wiki4ai/harness.env` — **nikdy nie priamo v unit súbore**:

```ini
WIKI4AI_BASE_URL=http://192.0.2.219:8086/api
WIKI4AI_TOKEN=w4a_…z prostredia, nie z tohto súboru do repozitára…
```

```
systemctl enable --now wiki4ai-harness-heartbeat.timer
systemctl list-timers wiki4ai-harness-heartbeat.timer
```

Minútový timer je proti 30s throttle oknu zbytočne štedrý — a je to v poriadku:
druhé, štvrté, šieste volanie server len preskočí a vráti 204. Frekvencia, ktorá sa
nemusí ladiť na throttle, je frekvencia, ktorú nikto nepokazí.

## Ako pripojiť nový harness

**Implementujte** (to je celý kontrakt adaptéra):

1. `heartbeat` — každých ≤ 30 s, alebo pri každom tool-use. Bez neho je actor pri
   čítaní `offline` (server to odvodzuje z veku `last_seen_at`) a nikto nepozná, že je
   nažive — čo je presne ten dôvod, prečo 224 existuje.
2. `event` pri každom zlyhaní, ktoré vidí len harness: chyba otáčky, vyčerpané okno,
   nevydarená kompakcia, stratený subagent, zaseknutá relácia. Watchdog (232) preto
   nemusí čítať logy v kontajneri.
3. `ask-approval` **pred** akoukoľvek zmenou na hostiteľovi a `wait-answer` **po** nej.
   Nie `blocker` komentár s otázkou v texte: ten nemá štruktúru, o ktorej môže človek
   rozhodnúť dverami, a preto sa na ňu nedá vzťahovať ani politika (238).
4. `handoff` pri predaní relácie, ideálne s `checkpoint` blokom.

**Nepresúvajte** (nie je to práca adaptéra, a keby ju prevzal, procesy by sa prerábali):

* schvaľovanie sám sebe — `decide` existuje len preto, aby ho spustil človek; agent
  dostane 403 a je to správne. Kľúče `approval_request_comment_id`/`approval_outcome`
  do komentára rukou nepíšte, je to 422.
* deduplikáciu žiadostí v adaptéri — append-only stream je audit; zrážať ho v klientovi
  znamená klamať o tom, koľkokto sa na tohto hostiteľa siahlo.
* vlastné HTTP volania okrem tých, ktoré mapuje `mcp-server/wiki4ai_client.py`. Pridáte
  REST operáciu → pridáte ju do snapshotu a do klienta v tom istom MR, nie sem.
* stavové súbory. Adaptér nemá `state.json`: nevie nič, čo by si musel pamätať, a
  stav, ktorý by si pamätal, by bol druhá kópia pravdy o actorovi.

## Testy

```
python3 -m pytest adapters/harness/tests -q
```

Bez siete: `CoordinationClient` je vstrúknutá záznamová trieda a `urllib.request.urlopen`
je mocknutý navyše, takže test padne, ak by sa niečo omylem dostalo na sieť. Pokryté:
telo heartbeatu a alias `running`, sessionRef cez PUT (nie telom heartbeatu), `pct`
validované skôr než volanie, všetkých šesť polí `approval_request` a každé z nich
chýbajúce, tri polia otázky, `wait-answer` nájde rozhodnutie podľa
`approval_request_comment_id` a ignoruje cudzie, prechádza stránky, berie auto-resolve,
timeout je exit 2, `decide` ide dverami pre human actora, checkpoint handoffu,
`--dry-run` u každého subpríkazu nepošle ani bajt a skončí 0.

Testovací súbor sa volá `test_harness_adapter.py`, nie `test_adapter.py`, a adaptér
načítava zo súboru pod unikátnym menom modulu. Nie je to rozmar:
`adapters/resource-actions/tests/test_adapter.py` existuje, vkladá svoj adresár do
`sys.path` a robí `import adapter` — a v jednom behu (`pytest adapters`) by sa mená
zrazili, čo pytest ukončí skôr, než začne merať. Obe sady preto spolu prejdú:

```
python3 -m pytest adapters -q          # 69 testov: 44 harness + 25 resource-actions
```

> **CI tento adresár zatiaľ nespúšťa.** Job `test-mcp` v `.gitlab-ci.yml` volá
> `python -m pytest adapters/resource-actions/tests -q` — konkrétnu cestu. Začleniť
> `adapters/harness/tests` je jedna zmena v `.gitlab-ci.yml`, teda mimo rozsah tejto
> karty (223 nesmie siahať mimo `adapters/harness/`). Testy preto bežia lokálne a v
> MR sú ticho; kto mení adaptér, spustí ich sám, kým sa ten jeden riadok nepridá.
