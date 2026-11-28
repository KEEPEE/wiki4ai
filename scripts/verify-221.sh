#!/usr/bin/env bash
# WIKI4AI-221 — overenie na DEV zásobe, NIE na produkcii.
#
# Kto to spúšťa: manažér, ktorému bola karta pridelena, POTOM, čo CI nasadila
# main na dev zásobu wiki4ai na .219 (D-93, WI 6 #803: „CI potom nasadí main na
# dev a M3 tam spustí verify-221.sh; akceptácia v Jire (Done) príde až po overení
# na dev"). Director explicitne povedal „Na produkciu .4 a na hostiteľa .219
# nesiahaš" — skript preto nič nenasadzuje a nič nepíše, iba číta a overuje.
#
# Skript je iba čítací (GET). Nepíše, nemaže, netvorí. Pred akoukoľvek
# ďalšou prácou nad tou ktorou zásobou je povinná kontrola identity
# (GET /actors/whoami, D-86) — produkčný token funguje aj na dev, takže
# základná adresa je jediné, čo odlišuje zásobu od zásoby.
#
# Použitie:
#   BASE=http://192.0.2.219:8086 W4A_TOKEN=w4a_xxx bash scripts/verify-221.sh
#   (MCP časť overuje samostatný skript scripts/verify-221-mcp.py, lebo MCP
#    hovorí SSE a potrebuje python klienta, nie curl.)
set -uo pipefail

BASE="${BASE:-http://192.0.2.219:8086}"
PROJ="${PROJ:-128}"          # coordination projekt, kde sú work items
fails=0

say() { printf '%s\n' "$*"; }
fail() { say "  FAIL: $*"; fails=$((fails+1)); }

# --- guard proti omylu v adrese (riaditeľ, WI 6 #789, 21. 11. 2026) ---------
# Produkčné tokeny fungujú aj na dev (D-86 revízia), takže jediné, čo odlišuje
# zásobu od zásoby, je base URL. `.4` je adresa produkčnej koordinácie — aj
# tento skript je len čítací, ale pravidlo platí pre **všetky** overovacie
# skripty, lebo zajtra v ňom bude zápis. Odmietame skôr, než urobíme prvý
# request, aby sa omyl v premennej `BASE` nedal prehliadnuť výstupom.
case "$BASE" in
  *192.0.2.4*)
    say "SKONČIL SOM: base URL $BASE ukazuje na produkčnú koordináciu (.4)."
    say "Overovanie behá iba na dev zásobe wiki4ai na .219 (UI 3016, API 8086, MCP 8099)."
    say "Ak si istý, že to tak má byť, uprav skript — nie tento guard."
    exit 90
    ;;
esac
# Ak tento skript niekedy rozšíriš o zápis (vytvorí work item pre meranie),
# každý ním vytvorený prvok musí mať v názve prefix `smoke-` a skript ho musí
# po sebe zmazať (riaditeľ, WI 6 #789). Zatiaľ tu žiadny zápis nie je.

# Token sa vyžaduje až PO guarde. Guard musí odmietnuť produkčnú adresu aj
# vtedy, keď token v prostredí nie je — inak skript zomrie na chýbajúcom
# tokene skôr, než sa vôbec dozvieš, že mieriš na produkciu. (Napravené
# 21. 11. 2026 12:25Z: predtým bol `${W4A_TOKEN:?}` na riadku 21 a test
# guardu prešiel len vtedy, keď bol token náhodou exportovaný.)
TOK="${W4A_TOKEN:?W4A_TOKEN prostredie s tokenom agenta}"

say "=== 0) kontrola identity a adresy (D-86) ==="
say "base = $BASE"
WHO=$(curl -s --max-time 20 "$BASE/api/v1/actors/whoami" -H "Authorization: Bearer $TOK")
say "whoami: $WHO"
case "$WHO" in *'"actorId"'*) ;; *) fail "whoami neodpovedá — zlá adresa alebo token";; esac

say
say "=== 1) REST odpoveď: naivné pole + UTC dvojník ==="
COMMENTS=$(curl -s --max-time 20 "$BASE/api/v1/work-items?projectId=$PROJ&limit=1" -H "Authorization: Bearer $TOK")
# Prázdna/nehodnotná odpoveď (nezbedaný port, nedostupná zásoba) musí spadnúť
# na jasné FAIL, nie na traceback v JSON parsery — inak čitateľ vidí stopu
# Pythonu a hľadá chybu v kóde, pritom je to nedostupná adresa.
WI=$(printf '%s' "$COMMENTS" | python3 -c "
import sys, json
try:
    d = json.load(sys.stdin)
except Exception:
    print(''); raise SystemExit(0)
# GET /work-items vracia HOLÝ zoznam, nie stránovaný objekt. Kto by čakal
# 'content'/'results', ten dostane AttributeError uprostred overenia.
if isinstance(d, list):
    r = d
else:
    r = d.get('results') or d.get('content') or []
print(r[0]['id'] if r else '')")
if [ -z "$WI" ]; then
  fail "žiadny work item v projekte $PROJ — skript nemá čo kontrolovať (nedostupná adresa, zlý token, alebo zlý projekt)"
else
  WI_JSON=$(curl -s --max-time 20 "$BASE/api/v1/work-items/$WI" -H "Authorization: Bearer $TOK")
  # JSON ide premennou prostredia, nie rurou: heredoc už zaberá stdin, a
  # rúra by sa k interpretu nedostala — tichá chyba, ktorá by tvárila ako
  # „žiadne pole".
  WI_JSON="$WI_JSON" WI_ID="$WI" python3 - <<'PY'
import sys, json, re, os
raw = os.environ["WI_JSON"]; wi = os.environ["WI_ID"]
from datetime import datetime
d = json.loads(raw)
ok = True
def check(cond, msg):
    global ok
    print(("  OK  " if cond else "  FAIL") + " " + msg)
    ok = ok and cond

check("createdAt" in d, f"WI {wi}: naivné createdAt stále existuje (spätná kompatibilita)")
naive = d.get("createdAt", "")
check(re.fullmatch(r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d+)?", naive or "") is not None,
      f"WI {wi}: naivné pole má stále rovnaký tvar bez zóny: {naive!r}")
check("createdAtUtc" in d, f"WI {wi}: pribudol dvojník createdAtUtc")
utc = d.get("createdAtUtc", "")
check(utc.endswith("Z"), f"createdAtUtc končí na Z: {utc!r}")
try:
    parsed = datetime.fromisoformat(utc.replace("Z", "+00:00"))
    check(parsed.tzinfo is not None, "datetime.fromisoformat dá aware čas (akceptácia karty)")
except Exception as e:
    check(False, f"fromisoformat zlyhal: {e}")
if "leaseExpiresAt" in d and d["leaseExpiresAt"]:
    check("leaseExpiresAtUtc" in d, "leaseExpiresAt má dvojníka leaseExpiresAtUtc")
sys.exit(0 if ok else 1)
PY
  [ $? -eq 0 ] || fails=$((fails+1))
fi

say
say "=== 2) OpenAPI: dvojník má formát date-time a naivné pole odkazuje ==="
APIJSON=$(mktemp)
trap 'rm -f "$APIJSON"' EXIT
# Dve pasce na tej istej riadkovej úrovni, obe zmerané 21. 11. 2026:
# 1) `/v3/api-docs` vyžaduje Authorization — bez tokenu vráti 401 o 37 bajtoch
#    a tvári sa to ako „OpenAPI nie je". S tokenom: 200, 163 076 bajtov.
# 2) `curl … | python3 - <<'PY'` **nikdy** nefunguje: heredoc je stdin, takže
#    rúra z curlu sa zahodí a python číta prázdny vstup (presne to som dostal:
#    „dostupné 0 bajtov"). Dáta preto idú cez súbor, program cez heredoc.
curl -s --max-time 30 -H "Authorization: Bearer $TOK" "$BASE/v3/api-docs" -o "$APIJSON"
APIJSON_PATH="$APIJSON" python3 - <<'PY'
import json, os
path = os.environ["APIJSON_PATH"]
raw = open(path, encoding="utf-8", errors="replace").read()
try:
    doc = json.loads(raw)
except Exception:
    # prázdny odpoveď = OpenAPI nie je dostupné (zlá adresa, vypnutý api-docs)
    print("  FAIL   /v3/api-docs neodpovedá (dostupné %d bajtov)" % len(raw))
    raise SystemExit(1)
schemas = (doc.get("components") or {}).get("schemas") or {}
utc = [(n, p) for n, s in schemas.items() for p, v in (s.get("properties") or {}).items()
       if p.endswith("Utc")]
print(f"  UTC vlastností v dokumente: {len(utc)}")
bad = [p for n, p in utc if (schemas[n]["properties"][p].get("format") != "date-time")]
print(("  OK   všetky majú format date-time" if not bad else f"  FAIL bez formátu: {bad[:5]}"))
naive_with_twin = [(n, p) for n, s in schemas.items() for p in (s.get("properties") or {})
                   if not p.endswith("Utc") and (p + "Utc") in (s.get("properties") or {})]
undocumented = [p for n, p in naive_with_twin
                if (p + "Utc") not in (schemas[n]["properties"][p].get("description") or "")]
# INFO, nie kritérium karty: že naivné pole v popise odkazuje na dvojníka som
# si vymyslel ako doplnkovú kontrolu. Karta 221 to nevyžaduje a aditivita (D-85)
# zakazuje prepisovať existujúce popisy — táto kontrola preto nesmie padnúť.
print(("  INFO naivné polia s dvojníkom hovoria, kam sa pozerať"
       if not undocumented else
       f"  INFO popis neodkazuje (nie je to kritérium): {len(undocumented)} z {len(naive_with_twin)}"))
raise SystemExit(0 if (utc and not bad) else 1)
PY
[ $? -eq 0 ] || fails=$((fails+1))

say
say "=== 3) MCP: Local pečiatka (Europe/Bratislava) ==="
say "  MCP sa overuje cez klientu (mcp-server tests alebo live MCP session);"
say "  tu len kontrola, že obraz má IANA databázu — bez nej je _LOCAL_TZ None"
say "  a Local sa ticho nepridáva (chyba, ktorú test_timestamps.py nechytí na"
say "  produkčnom obraze, lebo tam je tzdata nainštalovaná)."
say "  over: docker exec <mcp-kontajner> python -c \"from zoneinfo import ZoneInfo;print(ZoneInfo('Europe/Bratislava'))\""

say
if [ "$fails" -eq 0 ]; then
  say "VÝSLEDOK: WIKI4AI-221 overené na $BASE"
else
  say "VÝSLEDOK: $fails kontrol padlo na $BASE"
fi
exit "$fails"
