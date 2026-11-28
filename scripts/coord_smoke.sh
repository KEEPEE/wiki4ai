#!/usr/bin/env bash
# D-87/2 — coord_smoke: smoke NASADENEHO povrchu oproti snapshotu kontraktu.
#
# Prečo tento skript existuje
# ─────────────────────────────────────────────────────────────────────────────
# Snapshoty `docs/openapi/coordination-api.json`, `ci/compat/openapi.json` a
# `ci/compat/mcp-tools.json` dokazujú **tvar** kontraktu v repozitári. Brány
# (compat-openapi / compat-mcp / api_compat) porovnávajú snapshot so snapshotom,
# teda seba samého — nikdy nepovedia, že nasadená inštancia tie operácie
# skutočne obsluhuje. Aditívna zmena môže prejsť všetkými bránami, byť zliata
# na main a predsa len nenasadená (obraz sa nepostavil, tag sa neprepnul,
# kontajner beží starý). Tento skript je jediné miesto, kde sa kontrakt porovná
# so **živou inštanciou**.
#
# Preto SKUMÁ zoznam operácií zo snapshotu, nie zo zoznamu v tomto skripte.
# Ak by som tu vypísal 21 ciest ručne, bol by to ten istý omyl: test by
# potvrdzoval sám seba a nová operácia by zmizla bez povšimnutia. Jediné, čo
# skript o kontrakte vie, je, ako vyplniť parametre (kto je actor, ktorý work
# item), a tie zisťuje volaním na inštancii, nie tušením.
#
# Co to NIE je
# ────────────
# Nie je to funkčný test. Dokazuje PRÍTOMNOSŤ operácie na nasadenej inštancii:
# 2xx = operácia existuje a slúži, 401/403 = operácia existuje, ale chýba
# oprávnenie, 404 s telom „No endpoint GET …" = operácia na inštancii NIE JE
# (tvrdé zlyhanie). Iné kódy (400/409/422, business 404) vypíše, neprehliadne.
#
# Mutácie (POST/PUT/PATCH/DELETE) sa **nespúšťajú**. Smoke je o prítomnosti
# povrchu; zápis by menil cudzie dáta na dev a vytvorené veci by sa museli
# upratovať za behu, ktorý môže zomrieť uprostred. Riadky mutácií sú vypísané
# ako `skipped (write)`, aby bolo vidno, koľko povrchu sa neoverilo.
#
# Použitie
# ────────
#   WIKI4AI_TOKEN=w4a_xxx scripts/coord_smoke.sh --base http://192.0.2.219:8086
#   scripts/coord_smoke.sh --base http://192.0.2.219:8086 --token-env W4A_TOKEN
#
# Token sa berie VÝHRADNE z prostredia (predvolená premenná WIKI4AI_TOKEN,
# názov sa dá meniť cez --token-env NAME). Ako argument príkazového riadka by sa
# dostal do `ps`, do histórie shellu aj do logov CI. Ani odovzdanie curlu nie je
# výnimka: hlavička sa posiela cez `curl -K -` (config zo stdin), takže token
# nie je v argv ani v argumentoch curlu. Do repozitára token nikdy nepatrí.
#
# Exit kódy
# ─────────
#   0  každá snapshotová operácia bola potvrdená (ok / auth-only / business-4xx)
#   1  aspoň jedna operácia potvrdená nebola: chýba (404 „No endpoint"),
#      nepodarilo sa zostaviť cestu, request neprešiel, alebo bol aj po
#      opakovaných pokusoch stlmený limitom (429) — z 429 prítomnosť nevyvodíme
#   2  nepoužiteľný vstup: chýba --base, zlý formát base, produkčná adresa,
#      chýbajúci alebo odmietnutý token, nečitateľný snapshot
#   Prázdny beh NIKDY nie je úspech: ak skript neoveril ani jednu operáciu,
#   končí 2 (rovnaká logika ako D-70 pri `needs: optional: true` a brána,
#   ktorá zelenú dosiahne tým, že nič nenamierala).
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BASE=""
TOKEN_ENV="WIKI4AI_TOKEN"
SNAPSHOT="$ROOT/docs/openapi/coordination-api.json"
TIMEOUT=20
# Projekt so cudzími smoke dátami (smoke-devverify-m1, karty 104/106 s labelom
# `smoke`). Neoverujeme sa na cudzích testovacích dátach — discovery ich preto
# preskočí. Nie je to hardcodovaný zoznam operácií, len voľba dát.
EXCLUDE_PROJECT=129
MAX_COMMENT_PROBES=8
# Medzer medzi requestami. Dev limituje **30 requestov za sekundu na token**
# (TokenRateLimiter, WIKI4AI-139) a limit beží vo filtri PRED routovaním —
# teda 429 môže dostať aj cesta, ktorá neexistuje. Keby smoke naraz odpálil
# 50 requestov, posledné by boli 429 a tie by sa tvárili ako «operácia
# existuje». 50 ms medzera držíbeh pod limitom a retry na 429 kryje to, že o
# token sa delí viac agentov.
REQUEST_GAP=0.05
RETRY_429=3
RETRY_GAP=1.2

usage() {
  cat <<'TXT'
použitie: coord_smoke.sh --base URL [--token-env NAME] [--snapshot PATH]
                         [--timeout SEK] [--exclude-project ID] [--gap SEK]
  --base URL          povinný, základ nasadenej inštancie (napr. http://192.0.2.219:8086)
  --token-env NAME    názov premennej prostredia s tokenom agenta (predvolené WIKI4AI_TOKEN).
                      Token nikdy nie ako argument — skončil by v `ps` a v logoch.
  --snapshot PATH     snapshot kontraktu (predvolene docs/openapi/coordination-api.json)
  --timeout SEK       timeout jedného requestu (predvolené 20)
  --exclude-project ID  projekt, z ktorého sa neberú testovacie dáta (predvolené 129)
TXT
}

while [ $# -gt 0 ]; do
  case "$1" in
    --base)          BASE="${2:-}"; shift 2 ;;
    --base=*)        BASE="${1#--base=}"; shift ;;
    --token-env)     TOKEN_ENV="${2:-}"; shift 2 ;;
    --token|--token=*)
      echo "CHYBA: token sa nepredáva z argumentu príkazového riadka — skončil by v \`ps\` a v logoch CI." >&2
      echo "         Použi --token-env NAME a nastav premennú NAME v prostredí." >&2
      exit 2 ;;
    --snapshot)      SNAPSHOT="${2:-}"; shift 2 ;;
    --timeout)       TIMEOUT="${2:-}"; shift 2 ;;
    --exclude-project) EXCLUDE_PROJECT="${2:-}"; shift 2 ;;
    --gap)             REQUEST_GAP="${2:-}"; shift 2 ;;
    -h|--help)       usage; exit 0 ;;
    *)               echo "CHYBA: neznaný argument: $1" >&2; usage >&2; exit 2 ;;
  esac
done

die() { echo "CHYBA: $*" >&2; exit 2; }

# ── 1) vstup ──────────────────────────────────────────────────────────────────
[ -n "$BASE" ] || { echo "CHYBA: --base je povinný parameter." >&2; usage >&2; exit 2; }
case "$BASE" in
  http://*|https://*) ;;
  *) die "--base musí byť http://… alebo https://… (dostalo sa: $BASE)" ;;
esac
BASE="${BASE%/}"
case "$BASE" in
  *192.0.2.4*)
    die "base $BASE ukazuje na produkčnú koordináciu (.4). Smoke beží po nasadení na dev (.219:8086); produkcia je vecou explicitného rozhodnutia riaditeľa (D-86, D-93)." ;;
esac
case "$TIMEOUT" in
  ''|*[!0-9]*) die "--timeout musí byť celé číslo sekúnd" ;;
esac
case "$REQUEST_GAP" in
  ''|*[!0-9.]*) die "--gap musí byť počet sekúnd (napr. 0.05)" ;;
esac
# Busybox `sleep` (alpine image v CI) môže odmietať desatinné sekundy. Bez
# medzery by sme naraz narazili na limit 30 r/s a smoke by hlásil 429. Ak
# desatinné spanie nefunguje, medzera sa zaokrúhli na celú sekundu — pomalšie,
# ale správne. Tichá nulová medzera by bola ďalšia brána, ktorá nič netvrdí.
if ! sleep 0.05 2>/dev/null; then
  REQUEST_GAP=1
fi

TOK="${!TOKEN_ENV:-}"
[ -n "$TOK" ] || die "premenná prostredia $TOKEN_ENV nie je nastavená. Token agenta sa posiela prostredím, nikdy nie argumentom."

[ -f "$SNAPSHOT" ] || die "snapshot kontraktu neexistuje: $SNAPSHOT"
[ -r "$SNAPSHOT" ] || die "snapshot kontraktu nie je čitateľný: $SNAPSHOT"

TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
BODY="$TMP/body"
PY="$TMP/helper.py"

cat > "$PY" <<'PYEOF'
"""Pomocnik coord_smoke.sh: číta JSON, nič neposielá.

Prázdny alebo neplatný vstup je tu rozlíšiteľný od «hodnota neexistuje»:
výstupom je prázdny riadok a návratový kód 0, aby volajúci rozlíšil
«inštancia neodpovedala» (kód 000) od «inštancia odpovedala, ale pole tam nie je».
"""
import json
import sys


def rows(d):
    """Zoznam záznamov: pole priamo, alebo stránkovaný objekt s kľúčom content."""
    if isinstance(d, list):
        return d
    if isinstance(d, dict):
        for key in ("content", "items"):
            if isinstance(d.get(key), list):
                return d[key]
        return [d]
    return []


def main():
    cmd = sys.argv[1]
    raw = sys.stdin.read()

    if cmd == "ops":
        # Zoznam operácií BERIEME ZE SNAPSHOTU. Prázdny snapshot nie je úspech.
        try:
            doc = json.loads(raw)
        except Exception as err:
            sys.stderr.write("snapshot nejde parse-nuť: %s\n" % err)
            return 3
        paths = doc.get("paths") if isinstance(doc, dict) else None
        if not isinstance(paths, dict) or not paths:
            sys.stderr.write("snapshot neobsahuje kľúč 'paths' so záznamami operácií\n")
            return 3
        n = 0
        for tpl in sorted(paths):
            ops = paths[tpl] or {}
            if not isinstance(ops, dict):
                continue
            for method in sorted(ops):
                if method.lower() in ("get", "post", "put", "patch", "delete", "head", "options"):
                    print("%s\t%s" % (method.upper(), tpl))
                    n += 1
        if n == 0:
            sys.stderr.write("snapshot neobsahuje žiadnu operáciu\n")
            return 3
        return 0

    try:
        data = json.loads(raw)
    except Exception:
        return 0

    field = sys.argv[2]
    if field == "scalar":
        key = sys.argv[3]
        if isinstance(data, dict) and data.get(key) is not None:
            print(data[key])
    elif field == "wi_ids":
        exclude = sys.argv[3] if len(sys.argv) > 3 else ""
        keep, fallback = [], []
        for r in rows(data):
            if not isinstance(r, dict) or r.get("id") is None:
                continue
            if str(r.get("projectId")) == exclude:
                fallback.append(r["id"])
            else:
                keep.append(r["id"])
        for i in (keep or fallback):
            print(i)
    elif field == "first_id":
        for r in rows(data):
            if isinstance(r, dict) and r.get("id") is not None:
                print(r["id"])
                break
    elif field == "first_key":
        for r in rows(data):
            if isinstance(r, dict) and r.get("key"):
                print(r["key"])
                break
    elif field == "slug_of":
        want = sys.argv[3]
        for r in rows(data):
            if isinstance(r, dict) and str(r.get("id")) == want and r.get("slug"):
                print(r["slug"])
                break
    elif field == "message":
        msg = ""
        if isinstance(data, dict):
            msg = data.get("message") or data.get("error") or ""
            if not msg and isinstance(data.get("fieldErrors"), list) and data["fieldErrors"]:
                msg = data["fieldErrors"][0].get("message", "")
        print(str(msg).replace("\n", " ")[:160])
    return 0


sys.exit(main())
PYEOF

# ── 2) request: token nikdy nie v argv ────────────────────────────────────────
# `curl -K -` číta config zo stdin, takže Authorization sa nikdy nedostane do
# zoznamu argumentov procesu (`ps`, audit log, záznam jobu v CI).
probe() {  # $1=METHOD $2=path → vypíše HTTP kód, telo píše do $BODY
  local method="$1" path="$2" code try=0
  while :; do
    code="$(curl -s -o "${OUT:-$BODY}" -w '%{http_code}' --max-time "$TIMEOUT" \
              -K - "$BASE$path" <<EOF
request = "$method"
header = "Authorization: Bearer $TOK"
EOF
    )"
    code="${code:-000}"
    # 429 nie je dôkaz o operácii — je to dôkaz o našom tempe. Limit sa
    # uplatňuje v JwtAuthenticationFilter, teda PRED DispatcherServlet
    # (komentár k RateLimitExceededException, JwtAuthenticationFilter.java:434),
    # takže by aj neexistujúca cesta vrátila 429 a smoke by ju zapísal ako
    # «prítomnú». Preto sa 429 vzďaľuje a skúša znova; pretrvávajúce 429 sa
    # počítava ako nepotvrdená operácia (exit 1), nie ako úspech.
    if [ "$code" = "429" ] && [ "$try" -lt "$RETRY_429" ]; then
      try=$((try+1))
      sleep "$RETRY_GAP"
      continue
    fi
    break
  done
  sleep "$REQUEST_GAP" 2>/dev/null || true
  printf '%s' "$code"
}

note() { printf '%s\n' "$*"; }

note "=== coord_smoke (D-87/2) — nasadený povrch oproti snapshotu ==="
note "base      = $BASE"
note "snapshot  = $SNAPSHOT"
note "token     = z premenne prostredia $TOKEN_ENV (nikdy nie z argv)"

# ── 3) predlet: je tam vôbec tá inštancia? ────────────────────────────────────
# `GET /api/health` nie je operácia snapshotu — je to kontrola, že adresa je
# živá, aby nedosiahnuteľný hostiteľ nevygladal ako 21 chýbajúcich operácií.
# (Na dev je health na /api/health; /api/v1/health neexistuje — overené
# 2026-11-22, odpovedá 404 «No endpoint GET api/v1/health».)
HC="$(probe GET /api/health)"
if [ "$HC" = "000" ]; then
  # Jeden pokoj navyše: dev občas na pár sekúnd nedostupný pri restarte
  # kontajnera. Druhý pokus rozlíši prechodný výpadok od skutočne zlej adresy,
  # aby CI nezhadzoval main kvôli sekonde bez spojzenia.
  sleep 2
  HC="$(probe GET /api/health)"
fi
if [ "$HC" = "000" ]; then
  die "inštancia na $BASE neodpovedá ani v druhom pokuse (spojenie zlyhalo). Skontroluj --base; smoke nebeží proti nedosiahnuteľnej adrese."
fi
note "health    = GET /api/health -> HTTP $HC $(python3 "$PY" get scalar status < "$BODY")"

WHO="$(probe GET /api/v1/actors/whoami)"
if [ "$WHO" = "000" ]; then
  die "volanie /api/v1/actors/whoami zlyhalo na $BASE — adresa alebo sieť je zlý vstup."
fi
case "$WHO" in
  401|403) die "token z $TOKEN_ENV bol odmietnutý (HTTP $WHO). Bez platného tokenu smoke nič neoverí — končí ako zlý vstup, nie ako úspech." ;;
esac
if [ ! "$WHO" = 200 ]; then
  note "whoami    = HTTP $WHO — discovery bude použitý na sentinel hodnoty, prítomnosť operácií sa dá dokázať aj tak"
fi
WHO_BODY="$(cat "$BODY")"

# ── 4) discovery: hodnoty parametrov ZISTIME VOLANÍM, netušíme ────────────────
ACTOR_ID="$(printf '%s' "$WHO_BODY" | python3 "$PY" get scalar actorId)"
HANDLE="$(printf '%s' "$WHO_BODY" | python3 "$PY" get scalar handle)"
note "identity  = actor ${ACTOR_ID:-?} handle ${HANDLE:-?} (HTTP $WHO)"

# work item: najdeme taký, ktorý má komentár — inak by GET …/comments/{commentId}
# nemal reálnu hodnotu a dôkaz o operácii z !84 by bol slabý.
OUT="$TMP/wi" probe GET /api/v1/work-items >/dev/null
mapfile -t WI_CANDS < <(python3 "$PY" get wi_ids "$EXCLUDE_PROJECT" < "$TMP/wi")
WI_ID=""; COMMENT_ID=""
for cand in "${WI_CANDS[@]:0:$MAX_COMMENT_PROBES}"; do
  [ -z "$WI_ID" ] && WI_ID="$cand"
  cc="$(probe GET "/api/v1/work-items/$cand/comments?size=1")"
  cid="$(python3 "$PY" get first_id < "$BODY")"
  if [ "$cc" = 200 ] && [ -n "$cid" ]; then
    WI_ID="$cand"; COMMENT_ID="$cid"
    break
  fi
done

if [ -n "$WI_ID" ]; then
  probe GET "/api/v1/work-items/$WI_ID" >/dev/null
  PROJECT_ID="$(python3 "$PY" get scalar projectId < "$BODY")"
fi
if [ -n "${PROJECT_ID:-}" ]; then
  OUT="$TMP/proj" probe GET /api/v1/projects >/dev/null
  PROJECT_SLUG="$(python3 "$PY" get slug_of "$PROJECT_ID" < "$TMP/proj")"
fi
probe GET /api/v1/resources >/dev/null
RESOURCE_KEY="$(python3 "$PY" get first_key < "$BODY")"

# Sentinely: ak discovery niečo nenašlo, operácia sa stále dá overiť — inštancia
# na neexistujúcu hodnotu odpovie business 404 («… not found with …»), čo je
# dôkaz, že routovanie existuje. Nie je to dôkaz 2xx, a tak to aj vypíšeme.
ACTOR_ID="${ACTOR_ID:-1}"
HANDLE="${HANDLE:-coord-smoke-absent}"
WI_ID="${WI_ID:-1}"
COMMENT_ID="${COMMENT_ID:-1}"
PROJECT_ID="${PROJECT_ID:-1}"
PROJECT_SLUG="${PROJECT_SLUG:-coord-smoke-absent}"
RESOURCE_KEY="${RESOURCE_KEY:-coord-smoke-absent}"
note "data      = work item $WI_ID, comment ${COMMENT_ID:-?}, project $PROJECT_ID/$PROJECT_SLUG, resource '$RESOURCE_KEY'"
note

# ── 5) zostav cestu: parameter podľa rodiny cesty, nie podľa mena ─────────────
# `{id}` znamená v rodine actors id actora a v rodine work-items id karty.
# Nová operácia v nejakej rodine sa vyhodnotí automaticky; nová rodina potrebuje
# tu pravidlo — a kým ho nemá, operácia sa počítava ako nepotvrdená, nie ticho preskočená.
param_value() {  # $1=názov parametra $2=šablóna
  case "$2" in
    /api/v1/actors*)
      case "$1" in id) printf '%s' "$ACTOR_ID" ;; handle) printf '%s' "$HANDLE" ;; *) return 1 ;; esac ;;
    /api/v1/work-items*)
      case "$1" in id) printf '%s' "$WI_ID" ;; commentId) printf '%s' "$COMMENT_ID" ;; *) return 1 ;; esac ;;
    /api/v1/projects*)
      case "$1" in
        projectId) printf '%s' "$PROJECT_ID" ;;
        slug) printf '%s' "$PROJECT_SLUG" ;;
        actorId) printf '%s' "$ACTOR_ID" ;;
        *) return 1 ;;
      esac ;;
    /api/v1/resources*)
      case "$1" in key) printf '%s' "$RESOURCE_KEY" ;; *) return 1 ;; esac ;;
    *) return 1 ;;
  esac
}

OK=0; AUTH=0; OTHER=0; MISSING=0; UNRESOLVED=0; ERR=0; LIMITED=0; SKIP=0; TOTAL=0
PROOF_CODE=""
python3 "$PY" ops < "$SNAPSHOT" > "$TMP/ops" || die "snapshot sa nepodarilo načítať: $SNAPSHOT"

while IFS=$'\t' read -r method tpl; do
  TOTAL=$((TOTAL+1))
  if [ "$method" != "GET" ]; then
    printf 'skipped (write)   %-6s %s\n' "$method" "$tpl"
    SKIP=$((SKIP+1))
    continue
  fi
  concrete="$tpl"
  unresolved=""
  for ph in $(printf '%s\n' "$tpl" | grep -o '{[^}]*}'); do
    name="${ph#\{}"; name="${name%\}}"
    val="$(param_value "$name" "$tpl")" || { unresolved="$name"; break; }
    [ -n "$val" ] || unresolved="$name"
    [ -n "$unresolved" ] && break
    concrete="${concrete//$ph/$val}"
  done
  if [ -n "$unresolved" ]; then
    printf 'NEPRESKUMATELNE   %-6s %s  (parameter %s neviem vyplniť — rozšír param_value)\n' "$method" "$tpl" "$unresolved"
    UNRESOLVED=$((UNRESOLVED+1))
    continue
  fi
  code="$(probe GET "$concrete")"
  [ "$tpl" = "/api/v1/work-items/{id}/comments/{commentId}" ] && PROOF_CODE="$code"
  shown="$tpl"
  [ "$concrete" != "$tpl" ] && shown="$tpl  -> $concrete"
  case "$code" in
    2??)
      printf 'ok                %-6s %s\n' "$method" "$shown"
      OK=$((OK+1)) ;;
    401|403)
      printf 'auth-only         %-6s %s  (HTTP %s — operácia existuje, chýba oprávnenie)\n' "$method" "$shown" "$code"
      AUTH=$((AUTH+1)) ;;
    404)
      if grep -q 'No endpoint' "$BODY"; then
        printf 'CHYBAJUCA         %-6s %s  (404 %s)\n' "$method" "$shown" "$(python3 "$PY" get message < "$BODY")"
        MISSING=$((MISSING+1))
      else
        printf 'present-non2xx    %-6s %s  (404 %s — operácia existuje, hodnota nenájdená)\n' "$method" "$shown" "$(python3 "$PY" get message < "$BODY")"
        OTHER=$((OTHER+1))
      fi ;;
    000)
      printf 'NEDOSIAHNUTELNE   %-6s %s  (request neprešiel)\n' "$method" "$shown"
      ERR=$((ERR+1)) ;;
    429)
      printf 'NEPOTVRDENA       %-6s %s  (429 aj po %s opakovaných pokusoch — limit 30 r/s na token; smoke z tohto nedokazuje prítomnosť)\n' "$method" "$shown" "$RETRY_429"
      LIMITED=$((LIMITED+1)) ;;
    *)
      printf 'present-non2xx    %-6s %s  (HTTP %s %s)\n' "$method" "$shown" "$code" "$(python3 "$PY" get message < "$BODY")"
      OTHER=$((OTHER+1)) ;;
  esac
done < "$TMP/ops"

VERIFIED=$((OK + AUTH + OTHER))

note
note "dôkaz !84: GET /api/v1/work-items/{id}/comments/{commentId} -> GET /api/v1/work-items/$WI_ID/comments/$COMMENT_ID = HTTP ${PROOF_CODE:-neskúšené}  (operácia je v snapshoti; hodnota je z riadka vyššie, nevolá sa znova)"
note
note "zhrnutie: ok=$OK auth-only=$AUTH present-non2xx=$OTHER chýbajúce=$MISSING nepotvrdené(429)=$LIMITED nepreskúmateľné=$UNRESOLVED nedosiahnuteľné=$ERR skipped(write)=$SKIP  (snapshot má $TOTAL operácií, z toho $((TOTAL-SKIP)) GET)"

if [ "$MISSING" -gt 0 ] || [ "$UNRESOLVED" -gt 0 ] || [ "$ERR" -gt 0 ] || [ "$LIMITED" -gt 0 ]; then
  note "VERDICT: FAIL — aspoň jedna snapshotová operácia nie je na nasadenej inštancii potvrdená."
  exit 1
fi
if [ "$VERIFIED" -eq 0 ]; then
  note "VERDICT: FAIL — smoke neoveril ani jednu operáciu. Prázdny beh nie je úspech."
  exit 2
fi
note "VERDICT: OK — všetkých $((TOTAL-SKIP)) GET operácií snapshotu je na nasadenej inštancii prítomných."
note "         (mutácie: $SKIP preskočených, funkčné správanie a MCP týmto skriptom overené nie sú)"
exit 0
