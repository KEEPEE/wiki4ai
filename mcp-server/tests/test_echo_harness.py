"""WIKI4AI-235 vrstva 3: echo harness — klient/CLI volá presne to, čo deklaruje snapshot.

Nie voľný mock: každé zachytené volanie sa porovnáva ako dvojica (METÓDA, CESTA)
s operáciami v `docs/openapi/coordination-api.json` (vrstva 1). Sady sa porovnávajú
ako množiny — nie xfail, nie preskočenie:

1. KLIENT: `CoordinationClient` musí zavolať presne množinu snapshotových operácií
   — žiadne volanie mimo snapshotu, žiadna snapshotová operácia bez metódy.
2. CLI (forward): in-scope volania príkazov existujú v snapshotove, alebo sú
   uzamknuté v CLI_KNOWN_BROKEN_CALLS (ratchet — poloha sa pri oprave vymaže).
3. CLI (parita): množina operácií pokrytých MCP nástrojmi (AST, vrstva 2) musí
   byť podmnožinou operácií pokrytých CLI príkazmi. Množinový zoznam.
4. NEGATÍVNY test: tamperovaná cesta (vynechaný `/v1`) musí porovnanie spadnúť —
   harness sa sám nedá prepisovať.
5. QUERY: porovnanie NIE JE len (METÓDA, CESTA). Od roku 2026 harness query
   odstrihol (`re.sub(r"\\?.*$")`) a volania posielal len s povinnými argumentmi,
   takže mená voliteľných query parametrov boli neviditeľné — klient mohol poslať
   `?cursor=&limit=` na operácii deklarujúcej `page`/`size` a zámok bol zelený.
   To bola diera, nie detail: backend neznáme parametre ticho ignoruje, caller
   dostal vždy prvú stránku. Teraz sa (METÓDA, CESTA, MENÁ QUERY) porovnávajú s
   `parameters[in=query]` snapshotu; odoslané mená musia byť podmnožinou
   deklarovaných (tým je viazaný aj ich počet). Známe nesúlady uzamyká
   QUERY_KNOWN_BROKEN_CALLS — ratchet, ktorý sa smie len zmenšovať.
6. MCP (WIKI4AI-235 follow-up 2): rovnaká query kontrola na MCP vrstve. Nástroje
   volajú REST cez `_api_request` a sú to práve MCP nástroje, čo agenti používajú
   najčastejšie — rovnaká trieda chyby tu bola neviditeľná, lebo vrstva 2 strážila
   len (METÓDA, CESTA). Harness zavolá registrované nástroje s falošnou sieťou,
   zachytí (METÓDA, CESTA, MENÁ QUERY) a mená viaže na snapshot rovnakou
   podmnožinovou kontrolou; nesúlady uzamyká MCP_QUERY_KNOWN_BROKEN_CALLS.
   Cesta mimo snapshotu sa aj tu hlási samostatne (vrstva 2), nie v query zámku.

Testy sú bez siete a bez skutočného tokenu (len `smoke-` hodnoty).
"""

import ast
import inspect
import json
import os
import re
import sys
import urllib.request
from pathlib import Path
from urllib.parse import parse_qsl, urlsplit

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..'))
sys.path.insert(0, os.path.dirname(__file__))  # kvoli AST helperom z vrstvy 2

import wiki4ai_cli as cli_mod          # noqa: E402
import wiki4ai_client as client_mod    # noqa: E402
from test_mcp_rest_parity import (     # noqa: E402
    _extract_calls, _load_server_ast, _normalize, _registered_tools)

SNAPSHOT = Path(__file__).resolve().parents[2] / "docs" / "openapi" / "coordination-api.json"
HTTP_METHODS = ("GET", "POST", "PUT", "DELETE")

# Ratchet (WIKI4AI-235 vrstva 3): uzamknuté CLI volania mimo snapshotu. Položka
# sa sem pridáva len vedome a ratchet sa smie ZMENŠOVAŤ, nie rásť — opravená
# cesta sa tu vymaže a príkaz zapadne do bežnej forward kontroly, ktorá ju
# nenechá vrátiť späť. Obe pôvodné položky sú opravené (agent-brief: chýbajúci
# `/v1`; wake: nedispečoval v main() a volal bez `/v1`), množina je prázdna a
# musí zostať prázdna: nové zlomené volanie sa OPRAVÍ, uzamknúť sa smie len
# výnimočne a s odôvodnením v MR.
CLI_KNOWN_BROKEN_CALLS: set = set()

# Ratchet (WIKI4AI-235 follow-up): volania (METÓDA, CESTA), ktoré posielajú query
# parameter mimo snapshotu. Rovnaký štýl ako CLI_KNOWN_BROKEN_CALLS: ratchet sa
# smie ZMENŠOVAŤ, nie rásť — pri oprave sa položka vymaže a zámok nesmie pustiť
# jej návrat. Obsah: 0 položiek. Jediný nameraný nesúlad (workitem_events
# posielal `cursor`/`limit` na operácii deklarujúcej `page`/`size`) je opravený
# priamo v klientovi, takže ratchet je prázdny a musí zostať prázdny: nový
# zlomený query parameter sa OPRAVÍ, uzamknúť sa smie len výnimočne a s
# odôvodnením v MR.
QUERY_KNOWN_BROKEN_CALLS: set = set()

# Ratchet (WIKI4AI-235 follow-up 2): volania (METÓDA, CESTA) MCP nástrojov, ktoré
# posielajú query parameter mimo snapshotu. Rovnaký štýl ako QUERY_KNOWN_BROKEN_CALLS:
# ratchet sa smie ZMENŠOVAŤ, nie rásť — pri oprave sa položka vymaže a zámok
# nesmie pustiť jej návrat. Obsah: 0 položiek. Nameraný skutočný stav MCP vrstvy
# (fake transport, všetky registrované nástroje, obe páry argumentov) neukázal
# žiadny nesúlad: workitem_list posiela projectId/status/label, inbox_poll a
# project_events cursor/limit, actor_events/actor_alerts page/size, wake_log size,
# checkpoint_resume workItemId, workitem_decisions current/page/size,
# project_agent_brief actor/rules/plan/decisions — všetky mená sú deklarované.
# Ratchet je preto prázdny a musí zostať prázdny: nový zlomený query parameter
# na MCP vrstve sa OPRAVÍ, uzamknúť sa smie len výnimočne a s odôvodnením v MR.
MCP_QUERY_KNOWN_BROKEN_CALLS: set = set()

# Množinový zoznam CLI príkazov, ktoré harness spustí (argv, nie voľný xfail).
CLI_COMMANDS = {
    "whoami": ["whoami"],
    "workitem-list": ["workitem-list", "--project-id", "1"],
    "workitem-get": ["workitem-get", "--item", "1"],
    "workitem-create": ["workitem-create", "--project-id", "1", "--title", "smoke-title"],
    "workitem-update": ["workitem-update", "--item", "1", "--status", "ready"],
    "workitem-claim": ["workitem-claim", "--item", "1"],
    # WIKI4AI-237: aditívny príkaz, aby CLI pokryl POST /work-items/{id}/cancel,
    # ktorý už pokrýva MCP nástroj queue_cancel.
    "workitem-cancel": ["workitem-cancel", "--item", "1", "--reason", "smoke",
                        "--dependents", "keep"],
    # WIKI4AI-237 gap A: aditívny príkaz, aby CLI pokryl
    # POST /work-items/{id}/external/create, ktoré už pokrýva workitem_external_create.
    "workitem-external-create": ["workitem-external-create", "--item", "1",
                                 "--source", "jira", "--project-ref", "SMOKE"],
    "workitem-release": ["workitem-release", "--item", "1"],
    "workitem-lease": ["workitem-lease", "--item", "1"],
    "comment-get": ["comment-get", "--item", "1", "--comment", "2"],
    # WIKI4AI-263: flat read GET /comments/{id} — aditívny príkaz bez --item.
    "comment-get-by-id": ["comment-get-by-id", "--comment", "2"],
    "next": ["next", "--project", "1"],
    "queue-get": ["queue-get", "--project", "1", "--actor", "2"],
    "queue-set": ["queue-set", "--project", "1", "--actor", "2",
                  "--body-json", '{"items": [1]}'],
    "inbox": ["inbox", "--actor", "1"],
    "inbox-seen": ["inbox-seen", "--actor", "1"],
    "events": ["events", "--project", "1"],
    "decisions": ["decisions", "--item", "1"],
    "changes": ["changes", "--item", "1"],
    "change-register": ["change-register", "--item", "1", "--body-json", "{}"],
    "change-mirror": ["change-mirror", "--item", "1", "--change", "2"],
    # WIKI4AI-236: natívne dependsOn — aditívne príkazy, aby CLI pokryl to,
    # čo už pokrývajú MCP nástroje workitem_dependencies_add/_get.
    "dependencies": ["dependencies", "--item", "1"],
    "dependencies-add": ["dependencies-add", "--item", "1",
                         "--body-json", '{"dependsOn": [2]}'],
    # WIKI4AI-268: dvere von z hrany — CLI parita nového MCP nástroj
    # workitem_dependencies_remove (DELETE /work-items/{id}/dependencies/{dependsOnId}).
    "dependencies-remove": ["dependencies-remove", "--item", "1", "--depends-on", "2"],
    "resources": ["resources"],
    "resource-get": ["resource-get", "--key", "smoke-key"],
    "reservations": ["reservations", "--key", "smoke-key"],
    "reserve": ["reserve", "--key", "smoke-key", "--slots", "1"],
    "reservation-release": ["reservation-release", "--reservation", "1"],
    # WIKI4AI-251 MR1: parita CLI ↔ MCP nástroj (availability-get/set, override-add,
    # resource-schedule). CLI nesmie zaostať za nástrojmi — test_cli_covers_every_mcp_
    # covered_operation je ratchet, nie poznámka.
    "availability-get": ["availability-get", "--key", "smoke-key"],
    "availability-set": ["availability-set", "--key", "smoke-key", "--days", "Mon-Fri",
                         "--from", "07:00", "--to", "21:30"],
    # `--mode` je povinný: smer výnimky ('on'/'off') nemá default ani v REST, ani v
    # MCP nástroji — CLI ho musí vyžadovať tiež, inak by bol tým jediným miestom v
    # stacku, kde vznikne výnimka bez smeru.
    "override-add": ["override-add", "--key", "smoke-key", "--mode", "on",
                     "--to", "2099-01-05T14:00:00Z", "--note", "dnes do 23:00"],
    "resource-schedule": ["resource-schedule", "--key", "smoke-key", "--transitions", "3"],
    # WIKI4AI-251 MR2: parita CLI ↔ MCP nástroj pre deklarované akcie a okno aktéra.
    # `actions-set` posielený telom bez hrany by zmazal obe — preto príkaz posielal
    # aspoň jednu hranu; prázdne telo zamietame lokalne (exit 2) a harness by zlyhal.
    "actions-get": ["actions-get", "--key", "smoke-key"],
    "actions-set": ["actions-set", "--key", "smoke-key", "--start-kind", "wol",
                    "--start-payload", '{"mac": "AA:BB:CC:DD:EE:FF"}',
                    "--stop-kind", "webhook",
                    "--stop-payload", '{"url": "https://keeper.local/off"}'],
    "due-actions": ["due-actions", "--now", "2026-11-23T09:00:00Z"],
    # WIKI4AI-251 časť E: adaptér hlási výsledok. Harness volá rovnaké argumenty,
    # aké posiela cron — a `skipped_allowlist` je tu ako ukážka, že odmietnutie
    # príkazu je platný, očakávaný výsledok (nie chyba), ktorý sa hlási.
    "action-result": ["action-result", "--key", "smoke-key", "--action", "on_stop",
                      "--kind", "command", "--at", "2026-11-23T20:30:00Z",
                      "--status", "skipped_allowlist",
                      "--detail", "'night-off' is not in allowlist.json",
                      "--adapter", "herne-207"],
    "action-results": ["action-results", "--key", "smoke-key", "--limit", "5"],
    # WIKI4AI-148: admin nahľad do auditu čítania trezora. CLI volá snapshotovú
    # operáciu GET /v1/vault-read-audit (flat rodina mimo /vault/** — vault matcher
    # by pustil token s vault-grantom). Parita MCP nástroj ↔ CLI príkaz je ratchet.
    "vault-read-audit": ["vault-read-audit", "--actor", "1", "--entry", "2",
                         "--granted", "true", "--operation", "detail",
                         "--page", "1", "--size", "5"],
    "actor-availability-get": ["actor-availability-get", "--actor", "1"],
    "actor-availability-set": ["actor-availability-set", "--actor", "1", "--days", "Mon-Fri",
                               "--from", "07:00", "--to", "21:30"],
    "actor-override-add": ["actor-override-add", "--actor", "1", "--mode", "off",
                           "--to", "2099-01-05T14:00:00Z", "--note", "porucha"],
    "actor-schedule": ["actor-schedule", "--actor", "1", "--transitions", "3"],
    "actor-alias": ["actor-alias", "--project", "1", "--actor", "2", "--alias", "reviewer"],
    "wake-get": ["wake-get", "--handle", "smoke-actor"],
    "wake-set": ["wake-set", "--handle", "smoke-actor", "--body-json", "{}"],
    "wake-log": ["wake-log", "--handle", "smoke-actor"],
    # WIKI4AI-235 follow-up: `wake` sa dispečuje z main() a musí volať
    # snapshotové cesty — --get je operácia wake-get, adapter forma je
    # operácia wake-set. Pokrytie oboch režimov cez main(), nie len cez cmd_wake.
    "wake": ["wake", "--handle", "smoke-actor", "--get"],
    "wake-put": ["wake", "--handle", "smoke-actor", "--adapter", "webhook",
                 "--url", "http://smoke.invalid/{sessionId}"],
    # WIKI4AI-232: aditívne príkazy, aby CLI pokryl to, čo pokrývajú MCP nástroje
    # actor_event_report (POST /actors/{id}/events) — parita nástroj ↔ príkaz.
    "event-report": ["event-report", "--actor", "1", "--type", "stuck"],
    "actor-events": ["actor-events", "--actor", "1"],
    "actor-alerts": ["actor-alerts", "--actor", "1"],
    "brief": ["brief", "--project", "smoke-slug"],
    # existujúce príkazy, ktoré už MCP operácie pokrývajú — harness ich meria tiež
    "comment": ["comment", "--item", "1", "--kind", "note", "--body", "smoke-body"],
    "retract": ["retract", "--item", "1", "--comment", "2", "--reason", "smoke"],
    "agent-brief": ["agent-brief", "--project", "smoke-slug"],
    # WIKI4AI-226: aditívne príkazy — checkpoint-save pokrýva POST .../comments (už
    # snapshotová operácia, rovnako ako 'comment'), checkpoint-resume pokrýva novú
    # GET /actors/{}/checkpoint-resume, ktorú pokrýva MCP nástroj checkpoint_resume.
    "checkpoint-save": ["checkpoint-save", "--item", "1", "--goal", "smoke-goal",
                        "--done", "[]", "--remaining", "[]", "--next", "smoke-next"],
    "checkpoint-resume": ["checkpoint-resume", "--actor", "1"],
}


# Dummy hodnoty, ktoré harness podáva za parametre ciest — segment s dummy
# hodnotou je v snapshotove {param}. Len tieto segmenty sa nahradzujú, aby
# literálne úseky (whoami, me/next, mark-seen...) nemohli splynúť s parametrom.
DUMMY_SEGMENTS = {"smoke-1", "1", "2", "smoke-key", "smoke-actor", "smoke-slug"}


def _norm_concrete(path: str) -> str:
    path = re.sub(r"\?.*$", "", path)
    return "/".join("{}" if seg in DUMMY_SEGMENTS else seg for seg in path.split("/"))


def _query_names(path: str) -> tuple:
    """Utriedené MENÁ query parametrov, ktoré sa v skutočnosti odoslali.

    Pred WIKI4AI-235 follow-up sa táto časť zahodila už v `_norm_concrete`
    (`re.sub(r"\\?.*$")`) — presne to bola diera v zámku.
    """
    return tuple(sorted({key for key, _ in
                         parse_qsl(urlsplit(path).query, keep_blank_values=True)}))


def _call_triples(raw: str, method: str) -> tuple:
    """Trojica (METÓDA, CESTA, MENÁ QUERY) z jednej odoslanej cesty."""
    split = urlsplit(raw)
    path = split.path[len("/api"):] if split.path.startswith("/api") else split.path
    return (method.upper(), _norm_concrete(path), _query_names(raw))


def _snapshot_ops() -> set:
    doc = json.loads(SNAPSHOT.read_text(encoding="utf-8"))
    ops = set()
    for path, item in doc["paths"].items():
        for method in item:
            if method.upper() in HTTP_METHODS:
                ops.add((method.upper(), _normalize(path[len("/api"):])))
    assert ops, "snapshot koordinacneho API je prazdny"
    return ops


def _ops_of(calls: set) -> set:
    """(METÓDA, CESTA) z trojíc — cesta sa porovnáva samostatne, query samostatne."""
    return {(method, path) for method, path, _ in calls}


def _snapshot_query_params() -> dict:
    """(METÓDA, CESTA) -> utriedené tuple mien query parametrov deklarovaných snapshotom.

    Snapshot je vstup, nie výstup: čítame `parameters[].in == "query"` presne tak,
    ako ležia v `docs/openapi/coordination-api.json`.
    """
    doc = json.loads(SNAPSHOT.read_text(encoding="utf-8"))
    out = {}
    for path, item in doc["paths"].items():
        for method, op in item.items():
            if method.upper() in HTTP_METHODS:
                out[(method.upper(), _normalize(path[len("/api"):]))] = tuple(
                    sorted(p["name"] for p in op.get("parameters", [])
                           if p.get("in") == "query"))
    assert out, "snapshot koordinacneho API neobsahuje ziadne operacie"
    return out


def _client_calls() -> set:
    """Zachytí (METÓDA, CESTA, MENÁ QUERY) každej verejnej metódy klienta — bez siete.

    WIKI4AI-235 follow-up: voláme s VŠETKÝMI parametrami, nie len s povinnými.
    Dovtedajšie volanie len s povinnými argumentmi nikdy neposlalo voliteľný
    query parameter, takže aj keby harness query neodstrihoval, mená parametrov
    by boli neviditeľné. `body` dostáva {}, ostatné dummy reťazec.
    """
    calls = []

    def transport(method, path, body, accept):
        calls.append(_call_triples(path, method))
        return {}

    client = client_mod.CoordinationClient(token="smoke-token-not-real", transport=transport)
    for name in dir(client):
        if name.startswith("_"):
            continue
        method = getattr(client, name)
        if not callable(method):
            continue
        sig = inspect.signature(method)
        args = [{} if p.name == "body" else "smoke-1" for p in sig.parameters.values()]
        method(*args)
    return set(calls)


class _FakeResponse:
    def read(self):
        return b"{}"

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        return False


def _fake_urlopen_for(calls):
    """Falošná sieť: zachytí (METÓDA, CESTA, MENÁ QUERY) každého volania a odpovie {}."""
    def fake_urlopen(request, timeout=None):
        calls.append(_call_triples(request.full_url, request.get_method()))
        return _FakeResponse()
    return fake_urlopen


def _cli_calls(monkeypatch) -> set:
    """Spustí každý CLI príkaz s falošnou sietou; vráti zachytené trojice."""
    calls = []
    monkeypatch.setattr(urllib.request, "urlopen", _fake_urlopen_for(calls))
    monkeypatch.setenv("WIKI4AI_TOKEN", "smoke-token-not-real")
    monkeypatch.setenv("WIKI4AI_BASE_URL", "http://smoke.invalid/api")
    for name, argv in CLI_COMMANDS.items():
        rc = cli_mod.main(argv)
        assert rc == 0, f"CLI príkaz {name} neskončil 0 ({rc}): {argv}"
    return set(calls)


def _mcp_covered_ops(snapshot_ops: set) -> set:
    """Operácie snapshotu, ktoré pokrývajú MCP nástroje (AST mapa z vrstvy 2)."""
    tree = _load_server_ast()
    funcs = {n.name: n for n in tree.body if isinstance(n, ast.FunctionDef)}
    covered = set()
    for name in _registered_tools(tree):
        func = funcs.get(name)
        if func is None:
            continue
        for call in _extract_calls(func)[0]:
            if call in snapshot_ops:
                covered.add(call)
    assert covered, "MCP nástroje nepokrývajú žiadnu snapshotovú operáciu"
    return covered


def _typed_value(param) -> object:
    """Dummy hodnota podľa anotácie parametra — aby f-string cesty aj validácie
    bežali s reálnymi typmi (int id-čka, bool flagy, dict telá)."""
    annotation = str(param.annotation or "")
    if "bool" in annotation:
        return True
    if "int" in annotation:
        return 1
    if "dict" in annotation or "Dict" in annotation:
        return {}
    if "list" in annotation or "List" in annotation:
        return []
    return "smoke-1"


def _mcp_calls(monkeypatch) -> set:
    """Zachytí (METÓDA, CESTA, MENÁ QUERY) volaní MCP nástrojov — fake transport, bez siete.

    Nástroje sú modulové funkcie `mcp_server.py`; voláme ich priamo v dvoch
    passoch: len s povinnými argumentmi, potom so VŠETKÝMI — aby voliteľný query
    parameter bol viditeľný rovnako ako v `_client_calls`. Nástroj, ktorého
    validácia zamietne dummy hodnotu skôr, než niečo pošle, prispie nula
    volaniami: query kontrola hodnotí výhradne to, čo MCP reálne odoslal.
    Offline frontu izolujeme na neexistujúcu cestu, aby replay nesiahol po
    skutočnom súbore testovaného stroja. Cesta mimo snapshotu sa tu NEhlási —
    o nej rozhoduje vrstva 2 (`test_mcp_calls_map_to_snapshot_operations`),
    aby jedna chyba nemaskovala druhú (rovnaká disciplína ako pri klientovi).
    """
    import mcp_server as mcp_mod

    calls = []

    def fake_urlopen(request, timeout=None):
        calls.append(_call_triples(request.full_url, request.get_method()))
        return _FakeResponse()

    monkeypatch.setattr(mcp_mod, "urlopen", fake_urlopen)
    # `set_base_url` na production ceste garantuje koncové '/' — rovnaký tvar
    # aj tu, inak sa `path.lstrip('/')` prilepí na ".../api" a cesta stratí lomeno
    monkeypatch.setattr(mcp_mod, "BASE_URL", "http://smoke.invalid/api/")
    monkeypatch.setenv(mcp_mod.OFFLINE_QUEUE_ENV,
                       "/smoke/offline-queue-does-not-exist.jsonl")

    tree = _load_server_ast()
    for name in _registered_tools(tree):
        tool = getattr(mcp_mod, name, None)
        if tool is None or not callable(tool):
            continue
        params = inspect.signature(tool).parameters.values()
        for builder in ([_typed_value(p) for p in params if p.default is inspect._empty],
                        [_typed_value(p) for p in params]):
            try:
                tool(*builder)
            except Exception:
                pass  # zamietnuté validáciou skôr, než niečo vyjde na drôt
    return set(calls)


# ---- 1. klient = snapshot, presne a iba to, čo snapshot deklaruje -------------

def test_client_calls_are_exactly_the_snapshot():
    calls = _ops_of(_client_calls())
    ops = _snapshot_ops()
    outside = sorted(calls - ops)
    missing = sorted(ops - calls)
    assert not outside, (
        "CoordinationClient volá (METÓDA, CESTA), ktorú snapshot nedeklaruje: "
        f"{outside}. Oprav cestu, alebo regeneruj snapshot vedome (-Dcontract.update=true)."
    )
    assert not missing, (
        f"Snapshotové operácie bez metódy klienta: {missing}. "
        "Pridaj metódu v tom istom MR, kde pribudla operácia."
    )


# ---- 2. CLI forward: in-scope volania existujú v snapshotove ------------------

def test_cli_in_scope_calls_are_snapshot_operations(monkeypatch):
    ops = _snapshot_ops()
    calls = _ops_of(_cli_calls(monkeypatch))
    broken = sorted(m + " " + p for m, p in calls
                    if (m, p) not in ops and (m, p) not in CLI_KNOWN_BROKEN_CALLS)
    assert not broken, (
        "CLI volania mimo snapshotu (zadanie: klient/CLI vola presne to, co "
        f"snapshot deklaruje — bez scope vyjimiek): {broken}")
    # ratchet: uzamknuté položky musia stale sedieť presne — pri oprave sa vymažú
    actual_broken = {(m, p) for m, p in calls if (m, p) not in ops}
    assert actual_broken == CLI_KNOWN_BROKEN_CALLS, (
        "CLI_KNOWN_BROKEN_CALLS sa rozshel s realitou: "
        f"uzamknuté={sorted(CLI_KNOWN_BROKEN_CALLS)}, namerané={sorted(actual_broken)}. "
        "Opravená cesta sa z uzamknutého zoznamu vymaže."
    )


# ---- 2b. dispatch: `wake` musí main() skutočne dispečovať (nie vrátiť 2) -----

def test_wake_dispatches_from_main(monkeypatch):
    """Trvalý zámok (WIKI4AI-235 follow-up): `wake` bol v parseri, ale main()
    ho nikdy nedispečoval — každé volanie spadlo na usage exit 2 bez requestu.
    Testy vo vrstve 2 volali cmd_wake priamo cez args.func, preto to nikto
    nevidel. main() musí dispečovať a volanie musí byť snapshotová operácia."""
    calls = []
    monkeypatch.setattr(urllib.request, "urlopen", _fake_urlopen_for(calls))
    monkeypatch.setenv("WIKI4AI_TOKEN", "smoke-token-not-real")
    monkeypatch.setenv("WIKI4AI_BASE_URL", "http://smoke.invalid/api")
    rc = cli_mod.main(["wake", "--handle", "smoke-actor", "--get"])
    assert rc == 0, "wake musí dispečovať z main(), nie spadnúť na usage exit 2"
    captured = set(calls)
    # trojica (METÓDA, CESTA, MENÁ QUERY): wake-get neposiela žiadny query parameter
    assert captured == {("GET", "/v1/actors/{}/wake", ())}, f"neočakávané volania: {captured}"
    assert _ops_of(captured) <= _snapshot_ops(), "wake musí volať operáciu zo snapshotu"


# ---- 3. CLI parita s MCP: množinový zoznam, nie voľný xfail -------------------

def test_cli_covers_every_mcp_covered_operation(monkeypatch):
    ops = _snapshot_ops()
    mcp_covered = _mcp_covered_ops(ops)
    cli_covered = _ops_of(_cli_calls(monkeypatch)) & ops
    missing = sorted(m + " " + p for m, p in mcp_covered - cli_covered)
    assert not missing, (
        "MCP nástroj pokrýva túto REST operáciu, ale CLI príkaz ju nepokrýva: "
        f"{missing}. Pridaj aditívne CLI príkaz (wiki4ai_cli.py, CALLS + _add_parity_commands)."
    )


# ---- 4. negatívny test: harness rozlíši volanie mimo snapshotu ----------------

def test_harness_flags_tampered_call():
    """Trvalá poistka: porovnanie nesmie byť totické.

    Vystamperujeme jednu zachytenú cestu ako vrstva 2 našla `workitem_change_*`
    (bez `/v1`) a porovnanie musí ohlásiť oboje: volanie navyše aj chýbajúce
    pokrytie. (Ručný dôkaz v MR: dočasná zmena cesty v klientovi → pytest červený.)
    """
    calls = _ops_of(_client_calls())
    ops = _snapshot_ops()
    victim = ("POST", "/v1/work-items/{}/changes")
    assert victim in calls and victim in ops
    tampered = (calls - {victim}) | {("POST", "/work-items/{}/changes")}
    assert ("POST", "/work-items/{}/changes") not in ops, "tamper musí byť mimo snapshotu"
    assert tampered - ops, "harness neohlásil volanie mimo snapshotu"
    assert ops - tampered, "harness neohlásil zmiznuté pokrytie operácie"


# ---- 5. query parametre: mená aj počet oproti snapshotu ------------------------
#
# Diera, ktorú tento zámok uzatvára: porovnanie zahŕňalo len METHOD+PATH a query
# string sa odstrihol. Klient `workitem_events` preto posielal `?cursor=&limit=`
# na operácii `GET /v1/work-items/{id}/events`, ktorá deklaruje `page`/`size`.
# Spring MVC neznáme parametre ticho ignoruje (@RequestParam s defaultom), takže
# caller dostal vždy stránku 0/50 — tichá chyba, nie 4xx.

def _query_violations(calls: set) -> list:
    """Trojice, ktoré posielajú query parameter mimo snapshotu.

    Kontrola je množinová: odoslané mená musia byť podmnožinou deklarovaných,
    čím je viazaný aj ich počet (viazaná podmnožina nemôže mať viac mien).
    Cesta mimo snapshotu sa tu nehlási — o tej rozhoduje zámok 1/2, inak by
    jedna chyba maskovala druhú.
    """
    declared_map = _snapshot_query_params()
    bad = []
    for method, path, names in sorted(calls):
        declared = declared_map.get((method, path))
        if declared is None or not names:
            continue
        extra = sorted(set(names) - set(declared))
        if extra:
            bad.append((method, path, tuple(extra), declared))
    return bad


def test_client_query_parameters_match_snapshot():
    bad = [v for v in _query_violations(_client_calls())
           if (v[0], v[1]) not in QUERY_KNOWN_BROKEN_CALLS]
    assert not bad, (
        "CoordinationClient posiela query parameter, ktorý snapshot na danej "
        f"operácii nedeklaruje: {bad}. Backend neznáme mená ticho ignoruje — "
        "práve preto je to chyba klienta, nie snapshotu. Snapshot sa "
        "neregeneruje a nemení."
    )


def test_cli_query_parameters_match_snapshot(monkeypatch):
    bad = [v for v in _query_violations(_cli_calls(monkeypatch))
           if (v[0], v[1]) not in QUERY_KNOWN_BROKEN_CALLS]
    assert not bad, (
        "CLI príkaz posiela query parameter mimo snapshotu "
        f"(tichá chyba, nie 4xx): {bad}."
    )


def test_query_ratchet_matches_reality():
    """Ratchet musí sedieť s realitou presne — pri oprave sa položka VYMAŽE."""
    measured = {(m, p) for m, p, _, _ in
                _query_violations(_client_calls())}
    assert measured == QUERY_KNOWN_BROKEN_CALLS, (
        "QUERY_KNOWN_BROKEN_CALLS sa rozshel s realitou: "
        f"uzamknuté={sorted(QUERY_KNOWN_BROKEN_CALLS)}, namerané={sorted(measured)}. "
        "Opravená operácia sa z uzamknutého zoznamu vymaže."
    )
    # ratchet je prázdny a musí zostať prázdny — počet položiek je súčasť zámku
    assert len(QUERY_KNOWN_BROKEN_CALLS) == 0, (
        f"QUERY_KNOWN_BROKEN_CALLS obsahuje {len(QUERY_KNOWN_BROKEN_CALLS)} "
        "položiek; ratchet sa smie len zmenšovať.")


def test_harness_flags_tampered_query_param():
    """Trvalý tamper test: vráť v klientovi `cursor` namiesto `page` → červená.

    Tamperujeme zachytené volanie, nie zdroj — rovnaký štýl ako
    `test_harness_flags_tampered_call`. Dôkaz, že zámok 5 nie je totický:
    keby klient opäť poslal `cursor`/`limit`, tento test to ohlási.
    """
    calls = _client_calls()
    clean = _query_violations(calls)
    assert not clean, f"základ musí byť čistý, namerané: {clean}"
    victim = ("GET", "/v1/work-items/{}/events", ("page", "size"))
    assert victim in calls, (
        "klient musí na timeline poslať page/size — inak tamper nič nedokazuje")
    tampered = {(m, p, ("cursor", "limit")) if (m, p) == victim[:2] else (m, p, q)
                for m, p, q in calls}
    violations = _query_violations(tampered)
    assert violations, "harness neohlásil query parameter mimo snapshotu"
    assert violations[0][:2] == victim[:2], f"neočakávaný nález: {violations}"
    assert violations[0][2] == ("cursor", "limit"), f"neočakávané mená: {violations}"


# ---- 6. MCP vrstva: mená query, ktoré MCP skutočne posiela, viazané na snapshot --
#
# Rovnaká trieda chyby ako v zámku 5, ale na vrstve, ktorú agenti používajú
# najčastejšie: MCP nástroj pošle `?limit=` na operácii deklarujúcej `size` a
# Spring MVC neznáme menu ticho ignoruje — agent dostane vždy prvú stránku a
# žiadna 4xx to nenapovie. Vrstva 2 strážila (METÓDA, CESTA); query mená MCP
# volaní boli doteraz neviazané.

def test_mcp_query_parameters_match_snapshot(monkeypatch):
    bad = [v for v in _query_violations(_mcp_calls(monkeypatch))
           if (v[0], v[1]) not in MCP_QUERY_KNOWN_BROKEN_CALLS]
    assert not bad, (
        "MCP nástroj posiela query parameter, ktorý snapshot na danej operácii "
        f"nedeklaruje: {bad}. Backend neznáme mená ticho ignoruje — práve preto "
        "je to chyba nástroja, nie snapshotu. Snapshot sa neregeneruje a nemení; "
        "menné parametre MCP nástroja (pohľad agenta) sa nemenia — opravuje sa "
        "len to, čo odletí na REST."
    )


def test_mcp_query_ratchet_matches_reality(monkeypatch):
    """Ratchet musí sedieť s realitou MCP presne — pri oprave sa položka VYMAŽE."""
    measured = {(m, p) for m, p, _, _ in
                _query_violations(_mcp_calls(monkeypatch))}
    assert measured == MCP_QUERY_KNOWN_BROKEN_CALLS, (
        "MCP_QUERY_KNOWN_BROKEN_CALLS sa rozshel s realitou: "
        f"uzamknuté={sorted(MCP_QUERY_KNOWN_BROKEN_CALLS)}, namerané={sorted(measured)}. "
        "Opravená operácia sa z uzamknutého zoznamu vymaže."
    )
    # ratchet je prázdny a musí zostať prázdny — počet položiek je súčasť zámku
    assert len(MCP_QUERY_KNOWN_BROKEN_CALLS) == 0, (
        f"MCP_QUERY_KNOWN_BROKEN_CALLS obsahuje {len(MCP_QUERY_KNOWN_BROKEN_CALLS)} "
        "položiek; ratchet sa smie len zmenšovať.")


def test_harness_flags_tampered_mcp_query_param(monkeypatch):
    """Trvalý tamper test: pomyl menu query v MCP volaní → červená.

    Tamperujeme zachytené volanie, nie zdroj — rovnaký štýl ako
    `test_harness_flags_tampered_query_param`. Dôkaz, že zámok 6 nie je totický:
    keby `inbox_poll` opäť poslal `page`/`size` namiesto snapshotových
    `cursor`/`limit`, tento test to ohlási.
    """
    calls = _mcp_calls(monkeypatch)
    clean = _query_violations(calls)
    assert not clean, f"základ musí byť čistý, namerané: {clean}"
    victim = ("GET", "/v1/actors/{}/inbox")
    assert (victim[0], victim[1], ("cursor", "limit")) in calls, (
        "inbox_poll musí posielať cursor/limit — inak tamper nič nedokazuje")
    tampered = {(m, p, ("page", "size")) if (m, p) == victim else (m, p, q)
                for m, p, q in calls}
    violations = _query_violations(tampered)
    assert violations, "harness neohlásil query parameter mimo snapshotu na MCP vrstve"
    assert violations[0][:2] == victim, f"neočakávaný nález: {violations}"
    assert violations[0][2] == ("page", "size"), f"neočakávané mená: {violations}"
