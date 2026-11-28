#!/usr/bin/env python3
"""adapter.py — referenčný adaptér akcií na hranici okna zdroja (WIKI4AI-251, časť E).

Jedna veta o tom, čo toto je: wiki deklaruje a publikuje, adaptér vykonáva a hlási.
Tento súbor je tá druhá polovica. Číta `GET /api/v1/resources/due-actions`, vyberie akcie
jedného zdroja, vykoná ich a výsledok potvrdí späť na wiki
(`POST /api/v1/resources/{key}/action-results`).

═══════════════════════════════════════════════════════════════════════════════════════
 BEZPEČNOSTNÝ MODEL — pravidlo, ktoré drží celý súbor
═══════════════════════════════════════════════════════════════════════════════════════
 1. Reťazec z databázy NIKDY nie je príkaz. `payload.cmd` z due-actions je MENO
    (napr. `night-off`), nie príkazový reťazec. Spustí sa iba vtedy, ak je to meno v
    `allowlist.json` vedľa tohto súboru, a to ako argv zoznam ([cesta]), bez shell=True.
    Adaptér preto nevie spustiť nič, čo jeho vlastný allowlist nemenuje — aj keby niekto
    zapísal do wiki čokoľvek. Hostiteľ rozhoduje, čo vykoná; wiki to nevie vynútiť.
 2. Adaptér má bežný token. Na deklaráciu nemá práva (PUT /actions je admin), na hlásenie
    áno — lebo je to jediný komponent, ktorý vie, čo sa na hostiteľovi stalo.
 3. `--dry-run` nemá žiadne vedľajšie účinky: žiadny socket, žiadny proces, žiadny POST,
    žiadny zápis do state.json.

═══════════════════════════════════════════════════════════════════════════════════════
 Idempotencia a to, čo minulo hranicu (WIKI4AI-257)
═══════════════════════════════════════════════════════════════════════════════════════
 Pásmo `due-actions` je ±2 minúty, teda štyri minúty široké. Pri časovači po 5 minútach
 z neho zostáva medzira: hranica o 21:30 padne medzi beh v 21:28 a beh v 21:33 a
 neponúkne sa nikomu — poweroff sa proste nekoná. Prvé nasadenie na Mac mini (2026-11-23)
 sa tomuto vyhlo timerom po 60 s. Obe opravy sú v tomto súbore:
  1. odporúčaný interval je 1 minúta (README, unit aj launchd ukážka),
  2. `since` — adaptér si do state.json pamätá okamih posledného sweepu a ďalší beh sa
     pýta „čo pribudlo odtedy“. Okamih berieme zo *serverom odpovedaného* `nowUtc`, nie z
     lokálnych hodín hostiteľa, takže nemôže vzniknúť `since` v budúcnosti (server by ho
     odmietol 400). Server sa pozerá dozadu najviac 15 minút a keď siahne na strop, povie
     to (`sinceCapped`) — adaptér to povie do logu, lebo vynechaná hranica inak vyzerá ako
     „nič nebolo na čas“.
 Tá istá hranica sa aj tak vidí viackrát. `state.json` vedľa adaptéra si pamätá posledné
 spracované `at` pre dvojicu (resource, action). Druhý pohľad na tú istú hranicu
 nevykoná akciu znova — nahlási `skipped_duplicate`. Ten druhý riadok v logu nie je šum:
 je to dôkaz, že dedup funguje, a je to práve on, kto drží akciu na „práve raz“ aj vtedy,
 keď `since` ju ukáže dvakrát.

 Stav zaznamenáva hranicu ako *videnú*, nie ako *úspešnú*. Zlyhaná akcia sa na ďalšom
 kole neopakuje, pretože WoL bez odpovede a WoL, ktorý fungoval, vyzerajú z pohľadu
 adaptéra rovnako — a opakovať akciu každých pár minút je presne ten druh vedľajšieho
 účinku, ktorý tento súbor nemá robiť. Zlyhanie sa nahlási a operátor koná.

═══════════════════════════════════════════════════════════════════════════════════════
 Konfigurácia a exit kódy
═══════════════════════════════════════════════════════════════════════════════════════
 Prostredie: WIKI4AI_BASE_URL, WIKI4AI_TOKEN (nikdy nie na príkazovom riadku),
             WIKI4AI_ADAPTER_ID (voliteľné ID adaptéra, ktoré sa posiela v hlásení).
 Exit 0 — nič nebolo `failed` (ok / skipped_duplicate / skipped_allowlist nie sú zlyhanie;
          skipped_allowlist je bezpečnostné rozhodnutie hostiteľa).
 Exit 1 — aspoň jedna akcia bola `failed`, alebo je konfigurácia pokazená
          (neplatný allowlist.json → všetky príkazy sa odmietnu a beh sa hlási ako chybný).
 Exit 2 — wiki API nie je dostupné (due-actions ani report neprešli cez sieť).

 IBA štandardná knižnica. Žiadne pip závislosti. Klient je ten istý tenký klient ako
 pre MCP a CLI (`mcp-server/wiki4ai_client.py`), importovaný cez sys.path — jedna
 mapa volaní pre REST, MCP, CLI aj adaptér.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import socket
import subprocess
import sys
import urllib.error
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

HERE = Path(__file__).resolve().parent

# `mcp-server/` je v repozitári o dve úrovne vyššie (adapters/resource-actions/).
_MCP_SERVER_DIR = HERE.parent.parent / "mcp-server"
if str(_MCP_SERVER_DIR) not in sys.path:
    sys.path.insert(0, str(_MCP_SERVER_DIR))

from wiki4ai_client import CoordinationClient  # noqa: E402

EXIT_OK = 0
EXIT_FAILED_SOMETHING = 1
EXIT_CONNECTION = 2

ALLOWLIST_PATH = HERE / "allowlist.json"
STATE_PATH = HERE / "state.json"

#: Backend stropuje detail na 500 znakov (VARCHAR(500), V47). Adaptér skráti pred
#: odoslaním, aby hlásenie neprišlo domov ako 400 — log, ktorý sa neuloží, nič nehovorí.
MAX_DETAIL = 500

#: UDP adresy a porty magic packetu. Broadcast na 255.255.255.255 je to, čo funguje bez
#: znalosti podsiete; porty 7 a 9 sú obe tradované (7 = echo, 9 = discard), preto oba.
WOL_ADDRESS = "255.255.255.255"
WOL_PORTS = (9, 7)

#: Reťazec z DB je meno, nie príkaz — preto aj meno allowlistu musí byť bezpečné použiť
#: ako kľúč. Povolené sú iba písmená, číslice, pomlčka, podčiarknik a bodka.
NAME_RE = re.compile(r"^[A-Za-z0-9_.-]+$")
MAC_RE = re.compile(r"^([0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}$")


# ── allowlist ────────────────────────────────────────────────────────────────

def load_allowlist(path: Path | None = None) -> dict:
    """Názvy príkazov, ktoré tento hostiteľ smie spustiť, na cesty, ktoré vykoná.

    Prázdny allowlist je platný a je to bezpečný default: hostiteľ, ktorý nič
    nemenuje, nespustí nič. Chýbajúci súbor je preto prázdny allowlist, nie chyba.
    Pokazený súbor je chyba — ticho ho prečítať ako prázdny by znamenalo, že
    hostiteľ odmieta všetko a pritom sa tváří, že je v poriadku.

    Cesta sa číta z modulu pri každom volaní (nie ako default argument), aby ju
    test aj prevádzka mohli presmerovať bez toho, aby sa na ňu pamätala hodnota
    z času importu.
    """
    path = path or ALLOWLIST_PATH
    if not path.exists():
        return {}
    try:
        raw = json.loads(path.read_text(encoding="utf-8"))
    except (json.JSONDecodeError, OSError) as exc:
        raise ValueError(f"allowlist {path} is not readable JSON: {exc}") from exc
    if not isinstance(raw, dict):
        raise ValueError(f"allowlist {path} must be a JSON object "
                         f'{{"name": "/absolute/path"}}, got {type(raw).__name__}')
    out = {}
    for name, target in raw.items():
        if not isinstance(name, str) or not NAME_RE.match(name):
            # Kľúč allowlistu sa porovnáva s payload.cmd; meno, ktoré sa nedá napísať,
            # sa nedá ani použiť. Ticho ho prijať by bol kľúč, ktorý nikto netrafí.
            continue
        if not isinstance(target, str) or not target.strip():
            continue
        out[name] = target.strip()
    return out


# ── state (dedup) ────────────────────────────────────────────────────────────

def load_state(path: Path | None = None) -> dict:
    """Posledné spracované `at` per (resource, action). Poškodený súbor → prázdny.

    Prázdny state znamená „nikdy som nič nespracoval“, teda akciu vykonám. To je
    bezpečnejšia zlyhanie než opak: zopakovaná akcia je vedľajší účinok, znovuvykonanie
    po strate stavu je najhorší prípad, aký tento súbor pripúšťa — a práve preto sa
    oplatí state nestrácať (na hostiteľovi je to jeden malý JSON).
    """
    path = path or STATE_PATH
    if not path.exists():
        return {}
    try:
        raw = json.loads(path.read_text(encoding="utf-8"))
    except (json.JSONDecodeError, OSError):
        return {}
    return raw if isinstance(raw, dict) else {}


def save_state(state: dict, path: Path | None = None) -> None:
    """Zápis atomicky cez dočasný súbor: polovica JSONu by sa čítala ako poškodený."""
    path = path or STATE_PATH
    tmp = path.with_suffix(path.suffix + ".tmp")
    tmp.write_text(json.dumps(state, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    os.replace(tmp, path)


def state_key(resource_key: str, action: str) -> str:
    return f"{resource_key}|{action}"


# WIKI4AI-257: pod týmto kľúčom si adaptér pamätá okamih posledného sweepu, aby sa ďalší
# beh opýtal „čo pribudlo odtedy“ a nie len „čo je okolo teraz“. Kľúč obsahuje '|', ale
# skutočné dvojice (resource, action) majú action vždy on_start alebo on_stop, takže sa
# s dedup záznamami zraziť nemôže — a stav zostáva jeden malý JSON, nie dva súbory.
LAST_RUN_KEY = "*|last-run-at"


# ── the three kinds ──────────────────────────────────────────────────────────

def magic_packet(mac: str) -> bytes:
    """Wake-On-LAN: FF×6 potom cieľová MAC×16.

    Bez synchronizačného prefixu — 102 bajtov, ktoré NIC na tej istej podsieti hľadá.
    """
    if not MAC_RE.match(mac or ""):
        raise ValueError(f"mac {mac!r} is not AA:BB:CC:DD:EE:FF")
    target = bytes.fromhex(mac.replace(":", ""))
    return b"\xff" * 6 + target * 16


def send_wol(mac: str, address: str = WOL_ADDRESS, ports=WOL_PORTS) -> int:
    """Pošle magic packet na UDP broadcast. Vráti počet odoslaných datagramov.

    WoL nemá odpoveď. `ok` tu znamená „paket bol odoslaný“, nie „počítač je hore“ —
    to adaptér nemôže vedieť bez toho, aby mal na stroj prístup, a práve preto to
    netvrdí.
    """
    packet = magic_packet(mac)
    sent = 0
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        for port in ports:
            sock.sendto(packet, (address, port))
            sent += 1
    return sent


def run_allowed_command(cmd_name: str, allowlist: dict) -> tuple[str, str]:
    """Spustí príkaz iba ak je `cmd_name` v allowliste. Vráti (status, vetu).

    `shell=False` a argv zoznam s jedným prvkom: žiadne metaznaky, žiadne rozdelenie
    reťazca, nič z DB sa nedostane do shellu. Hodnota z DB je len kľúč do tabuľky,
    ktorú napísal operátor tohto hostiteľa.

    Dva odmietavé statusy sa nelíšia zámerne: `skipped_allowlist` je rozhodnutie
    hostiteľa (v DB je meno, ktoré hostiteľ nepozná), `failed` je pokus, ktorý zlyhal
    (hostiteľ ho pozná a nepodarilo sa). Zlúčiť ich by znamenalo stratiť jedinú
    informáciu, ktorú operátor potrebuje: či má doplniť allowlist, alebo riešiť stroj.
    """
    if not cmd_name or not NAME_RE.match(cmd_name):
        return "skipped_allowlist", (f"payload.cmd {cmd_name!r} is not a bare command name "
                                     f"(letters, digits, '-', '_', '.'); the adapter does not "
                                     f"accept a command string, only a name it can look up")
    target = allowlist.get(cmd_name)
    if not target:
        return "skipped_allowlist", (f"'{cmd_name}' is not in {ALLOWLIST_PATH.name}; this "
                                     f"host refuses to run it")
    try:
        completed = subprocess.run([target], shell=False, capture_output=True, text=True,
                                   timeout=120)
    except subprocess.TimeoutExpired:
        return "failed", f"'{cmd_name}' timed out after 120s"
    except OSError as exc:
        return "failed", f"could not execute the allowlist entry for '{cmd_name}': {exc}"
    if completed.returncode != 0:
        tail = (completed.stderr or completed.stdout or "").strip().splitlines()
        return "failed", (f"'{cmd_name}' exited {completed.returncode}: "
                          f"{tail[-1] if tail else 'no output'}")
    return "ok", f"'{cmd_name}' exited 0"


def post_webhook(url: str, body: dict, timeout: int = 15) -> int:
    """POST s JSON telom. Vráti HTTP status (< 400 = úspech).

    URL prichádza z DB, ale webhook je to najslabšie puto v tejto rodine: adaptér
    neposkytuje žiadne tajomstvo, iba oznámi, čo sa stalo. Napriek tomu sa kontroluje
    schéma — `file:`/`gopher:` by nebol webhook.
    """
    if not url or not url.lower().startswith(("http://", "https://")):
        raise ValueError(f"webhook url {url!r} must be http(s)")
    data = json.dumps(body).encode("utf-8")
    request = urllib.request.Request(url, data=data, method="POST",
                                     headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=timeout) as response:
        return response.status


# ── reporting back ───────────────────────────────────────────────────────────

def report_result(client: CoordinationClient, resource_key: str, result: dict) -> None:
    """Pošle výsledok na POST /api/v1/resources/{key}/action-results.

    `at` sa posiela presne v tom tvare, v akom prišlo z due-actions (`atUtc`, explicitná
    zóna), pretože identita udalosti je hranica — prepisovať ju lokálnym časom by znamenalo
    dve rôzne identity tej istej hranice.
    """
    body = {
        "action": result["action"],
        "kind": result["kind"],
        "at": result["at"],
        "status": result["status"],
    }
    if result.get("detail"):
        body["detail"] = clip(result["detail"])
    if result.get("adapter"):
        body["adapter"] = str(result["adapter"])[:64]
    client.resource_action_result_post(resource_key, body)


def clip(text: str, limit: int | None = None) -> str:
    """Skráti vetu pre operátora na strop backendu. Skracuje adaptér, nie wiki.

    Strop sa číta z modulu pri volaní, nie z defaultu viazaného pri importe — inak by
    bol test, ktorý skúša skrátenie, testom ničoho.
    """
    limit = MAX_DETAIL if limit is None else limit
    if text is None:
        return ""
    text = str(text)
    if len(text) <= limit:
        return text
    return text[:limit - 1] + "…"


# ── one action, start to finish ──────────────────────────────────────────────

def handle_action(action: dict, allowlist: dict, state: dict, dry_run: bool) -> dict:
    """Vykoná (alebo iba popíše) jednu akciu a vráti jej výsledok.

    Nikdy nevynáša výnimku do volajúceho, ktorý by kvôli nej prišiel o report: chyba
    druhu, ktorý nevie byť platný (neplatná MAC, neplatná URL), je výsledok `failed`
    s vetou, ktorú operátor prečíta. Chybu siete rozlišuje volajúci — tá je exit 2,
    lebo bez wiki sa nedá ani zistiť, čo vykonať, ani nahlásiť, čo sa stalo.

    `state` sa aktualizuje pre každý *pokus*, nie len pre úspech. Je to rozhodnutie,
    nie pohodlie: adaptér, ktorý pri zlyhaní stav nezapíše, by akciu opakoval každých
    5 minút, a opakovaný magic packet alebo opakovaný shutdown je vedľajší účinok.
    """
    resource_key = action.get("resourceKey") or ""
    verb = action.get("action") or ""
    kind = (action.get("kind") or "").lower()
    payload = action.get("payload") or {}
    at = action.get("atUtc") or action.get("at") or ""
    key = state_key(resource_key, verb)

    def result(status: str, detail: str = "") -> dict:
        return {"resourceKey": resource_key, "action": verb, "kind": kind, "at": at,
                "status": status, "detail": detail}

    if state.get(key) == at:
        # Tá istá hranica už bola spracovaná. Nevykonáva sa, ale hlási — práve tento
        # riadok dokazuje, že dedup funguje.
        return result("skipped_duplicate",
                      f"boundary {at} already handled (state.json)")

    if dry_run:
        return result("dry_run", _would_do(kind, payload))

    # Každá cesta — úspešná aj neúspešná — končí rovnakým zápisom hranice do stavu.
    # Predčasné `return` tu preto nie je: hranica, ktorá sa neuloží do state.json, sa
    # na ďalšom kole vykoná znova, a to je presne ten vedľajší účinok, ktorý tento
    # súbor robiť nemá. (Viď modulový docstring: WoL bez odpovede a WoL, ktorý
    # fungoval, vyzerajú z pohľadu adaptéra rovnako.)
    try:
        if kind == "wol":
            mac = str(payload.get("mac") or "")
            try:
                sent = send_wol(mac)
                out = result("ok", f"magic packet for {mac.upper()} sent to "
                                   f"{WOL_ADDRESS}:{'/'.join(str(p) for p in WOL_PORTS)} "
                                   f"({sent} datagrams); WoL has no answer, so this says "
                                   f"'sent', not 'up'")
            except ValueError as exc:
                out = result("failed", str(exc))
        elif kind == "command":
            status, detail = run_allowed_command(str(payload.get("cmd") or ""), allowlist)
            out = result(status, detail)
        elif kind == "webhook":
            body = {"resourceKey": resource_key, "action": verb, "kind": kind, "at": at,
                    "status": "fired", "detail": "the adapter is about to report this",
                    "reportedAt": datetime.now(timezone.utc).isoformat()}
            try:
                status_code = post_webhook(str(payload.get("url") or ""), body)
            except ValueError as exc:
                out = result("failed", str(exc))
            except (urllib.error.URLError, OSError) as exc:
                # Webhook je cudzia služba; jej nedostupnosť je zlyhanie tejto akcie,
                # nie strata spojenia s wiki — report sa aj tak pošle.
                out = result("failed", f"webhook unreachable: {exc}")
            else:
                out = result("failed" if status_code >= 400 else "ok",
                             f"webhook answered HTTP {status_code}")
        else:
            # Kind bez pravidla tu nemôže existovať — CHECK v V45 ho nepustí do DB.
            # Ak sem predsa príde, adaptér to povie, nie že by to ticho preskočil.
            out = result("failed", f"kind '{kind}' has no rule in this adapter")
    except Exception as exc:  # noqa: BLE001 — jedna akcia nesmie zrušiť celý beh
        out = result("failed", f"{type(exc).__name__}: {exc}")

    state[key] = at
    return out


def _would_do(kind: str, payload: dict) -> str:
    """Veta pre --dry-run: čo by adaptér urobil, bez toho, aby to urobil."""
    if kind == "wol":
        return (f"would send magic packet for {payload.get('mac')} to "
                f"{WOL_ADDRESS}:{'/'.join(str(p) for p in WOL_PORTS)}")
    if kind == "command":
        return f"would run payload.cmd '{payload.get('cmd')}' as argv, only if allowlisted"
    if kind == "webhook":
        return f"would POST JSON to {payload.get('url')}"
    return f"would refuse: kind '{kind}' has no rule in this adapter"


# ── the command ──────────────────────────────────────────────────────────────

def cmd_run_once(args) -> int:
    client = CoordinationClient()
    # WIKI4AI-257: state sa číta *pred* volaním, lebo `since` je presne to, čo v ňom leží.
    # Uloží sa aj tak len po úspešnom behu — beh, ktorý zlyhal na sieti alebo na reporte,
    # necháva kurzor na mieste, aby hranica nevypadla aj preto, že sme sa nedovolali.
    state = {} if args.dry_run else load_state()
    since = None
    if not getattr(args, "no_since", False):
        # --since je operatorov zásah (vyšetrovanie „prečo sa to nevykonal“), inak je
        # kurzorom posledný sweep uložený v state.json.
        since = getattr(args, "since", None) or (state.get(LAST_RUN_KEY) or None)
    try:
        due = client.resource_due_actions(since=since)
    except (urllib.error.URLError, OSError) as exc:
        print(f"CHYBA: wiki API nedostupné (GET /resources/due-actions): {exc}",
              file=sys.stderr)
        return EXIT_CONNECTION
    except RuntimeError as exc:
        # chýbajúci token — konfigurácia, ale pre adaptér je to tá istá trieda
        # „nemám kam sa ozvať“
        print(f"CHYBA: {exc}", file=sys.stderr)
        return EXIT_CONNECTION

    payload = due or {}
    # Ďalší `since` je okamih, ktorý odpovedal SERVER (nowUtc), nie lokálne hodiny
    # hostiteľa. Rozdiel je podstatný: hostiteľ s ponáhľanými hodinami by minule dostal
    # 400 „since is after now“ a adaptér by tvrdohlavo zlyhával donekonečna.
    server_now = payload.get("nowUtc") or payload.get("now")
    # Pásmo čítame z `…Utc` polí (WIKI4AI-221), naivný tvar je len fallback pre starší
    # backend. Vety, ktoré hovoria „sahali sme od–do“, sú presne tie, kde sa oplatí mať 'Z':
    # bez neho sa pásmo dá prečítať ako miestny čas hostiteľa a to je tá istá chyba,
    # ktorej sa adaptér snaží vyhnúť.
    band_start = payload.get("windowStartUtc") or payload.get("windowStart")
    band_end = payload.get("windowEndUtc") or payload.get("windowEnd")
    if payload.get("sinceCapped"):
        # Nie šum, ale oznámenie, že časť minulosti sa už nikdy neponúkne: hranica pred
        # začiatkom pásma bola staršia ako strop lookupu. Bez tohto riadku by to vyzeralo
        # ako „nič nebolo na čas“.
        print(f"  POZOR: since={since} je staršie ako strop lookupu servera — sweep "
              f"začal až na {band_start}. Hranice pred týmto okamihom sa už nikdy "
              f"neponúknu; skráť interval časovača (odporúčanie: 1 minúta).",
              file=sys.stderr)

    actions = [row for row in (payload.get("actions") or [])
               if row.get("resourceKey") == args.resource]

    print(f"{'[dry-run] ' if args.dry_run else ''}resource '{args.resource}': "
          f"{len(actions)} due action(s) of {len(payload.get('actions') or [])} total"
          + (f" — band {band_start} → {band_end}" if band_start else ""))

    config_error = False
    try:
        allowlist = load_allowlist()
    except ValueError as exc:
        print(f"CHYBA: {exc}", file=sys.stderr)
        allowlist, config_error = {}, True
    if not allowlist and not config_error:
        print("  allowlist: empty — this host will run no 'command' action "
              "(skipped_allowlist), which is the safe default")

    adapter_id = os.environ.get("WIKI4AI_ADAPTER_ID") or socket.gethostname()

    results = []
    for action in actions:
        outcome = handle_action(action, allowlist, state, args.dry_run)
        outcome["adapter"] = adapter_id
        results.append(outcome)
        print(f"  {outcome['action']:<8} {outcome['kind']:<8} at {outcome['at']} → "
              f"{outcome['status']}"
              + (f" — {clip(outcome['detail'], 160)}" if outcome.get("detail") else ""))

    if args.dry_run:
        # Žiadny report, žiadny zápis state, žiadny socket, proces ani POST.
        print("  dry-run: nič sa nevykonalo, nič sa nenahlásilo, state.json nezmenený")
        return EXIT_FAILED_SOMETHING if config_error else EXIT_OK

    for outcome in results:
        if outcome["status"] == "dry_run":
            continue
        try:
            report_result(client, outcome["resourceKey"], outcome)
        except urllib.error.HTTPError as exc:
            # 4xx = wiki odpovedalo, lenže telo bolo zamietnuté — to je zlyhanie
            # behu, nie strata spojenia; report sa nepodarilo zapísať.
            print(f"CHYBA: report zamietnutý (HTTP {exc.code}): {exc.read()[:200]!r}",
                  file=sys.stderr)
            return EXIT_FAILED_SOMETHING
        except (urllib.error.URLError, OSError) as exc:
            print(f"CHYBA: report nedoručený (POST /resources/"
                  f"{outcome['resourceKey']}/action-results): {exc}", file=sys.stderr)
            return EXIT_CONNECTION

    # WIKI4AI-257: kurzor sa posúva až sem, teda až po odoslaní reportov. Ak beh zlyhal
    # skôr (nedovolali sme sa, report neprešiel), minulé `since` zostáva v súbore a
    # ďalší beh sa opýta znova na tú istú minulosť — hranica sa stratí najviac o jeden
    # interval, nie navždy.
    if server_now:
        state[LAST_RUN_KEY] = server_now

    save_state(state)

    if config_error:
        return EXIT_FAILED_SOMETHING
    if any(row["status"] == "failed" for row in results):
        return EXIT_FAILED_SOMETHING
    return EXIT_OK


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="adapter.py",
        description="Referenčný adaptér akcií na hranici okna zdroja (WIKI4AI-251). "
                    "Wiki publikuje, adaptér vykonáva a hlási. Príkaz z DB sa nespúšťa "
                    "ako shell — spúšťa sa iba meno z vlastného allowlistu.",
        epilog="Premenné prostredia: WIKI4AI_BASE_URL, WIKI4AI_TOKEN, "
               "WIKI4AI_ADAPTER_ID (voliteľné). Exit: 0 ok, 1 niečo zlyhalo, "
               "2 wiki API nedostupné.",
    )
    sub = parser.add_subparsers(dest="command", required=True)

    run = sub.add_parser("run-once",
                         help="jeden cyklus: prečítaj due-actions, vykonaj, nahlás")
    run.add_argument("--resource", required=True, metavar="SLUG",
                     help="kľúč zdroja, ktorého akcie sa vykonávajú "
                          "(napr. demo-pc-207)")
    run.add_argument("--dry-run", action="store_true",
                     help="iba vypíš, čo by sa urobilo; žiadny socket, proces, POST "
                          "ani zápis do state.json")
    # WIKI4AI-257: pásmo ±2 min je široké 4 minúty, takže pri dlhšom intervale hranica
    # vôbec neponúkne. --since je to, čo tohto operatora povie: pýta sa od posledného
    # behu, prípadne od okamihu, ktorý mu dá človek do príkazu.
    run.add_argument("--since", metavar="ISO",
                     help="pýtaj sa od tohto okamihu (ISO 8601) a preskoč kurzor v "
                          "state.json. Užitočné pri otázke „prečo sa poweroff nevykonal“: "
                          "ukáže, či hranicu sweep vôbec videl, alebo jej vypadla medzira")
    run.add_argument("--no-since", action="store_true",
                     help="pýtaj sa iba pásmo ±window okolo „teraz“ (správanie pred "
                          "WIKI4AI-257). Kurzor v state.json sa nepoužije")
    run.set_defaults(func=cmd_run_once)
    return parser


def main(argv=None) -> int:
    args = build_parser().parse_args(argv)
    return args.func(args)


if __name__ == "__main__":
    sys.exit(main())
