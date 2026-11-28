#!/usr/bin/env python3
"""adapter.py — referenčný adaptér harnessu (WIKI4AI-223).

Jedna veta o tom, čo toto je: wiki nevie, v akom harnessu agent beží; adaptér je to,
co ten rozdiel prekladá. Tento súbor je dôkaz tvrdenia karty — **výmena harnessu =
výmena adaptéra, nie prerábka procesov**. Nič z toho, čo tu volá, nie je šité na
DeepSeek Harness: volá sa výhradne koordinačné API, ktoré je v snapshote
`docs/openapi/coordination-api.json` a ktoré má v backendu svoje vlastné kontrakty.

═══════════════════════════════════════════════════════════════════════════════════
 HARNESS-KONCEPT → KONTRAKT WIKI4AI
═══════════════════════════════════════════════════════════════════════════════════
  žijem / som obsluhovateľný  POST /api/v1/actors/{id}/heartbeat
                              {status: idle|working|busy, note ≤ 256}; 'running' je
                              alias 'working'; server škrtí druhé volanie do 30 s a
                              vráti 204 bez zápisu — to NIE je chyba, adaptér to
                              preto ani nehlási.
  relácia (sessionRef)        PUT /api/v1/actors/{id} {sessionRef} — heartbeat slovo
                              akceptuje a validuje, ale **neukladá** (stĺpec patrí
                              runtime profilu). Kto chce, aby sessionRef niekde bola,
                              musí ju poslať sem. Adaptér to robí za vás.
  čo vidím vo vlastnej        POST /api/v1/actors/{id}/events
  relácii                     {eventType: turn_error|context_usage|compaction_failed|
                               subagent_failed|stuck, pct 0..100 (povinné pri
                               context_usage), detail ≤ 512, sessionRef ≤ 128}.
                               Neškrtí sa — zlyhaná kompakcia je presne tá, ktorú by
                               throttle prehltil.
  potrebujem rozhodnutie      POST /api/v1/work-items/{id}/comments
  (pending decision)          kind=approval_request, payload {host, command, reason,
                               risk, rollback, verification} — všetkých šesť povinných.
  otázka s termínom a         kind=question, payload {blocking: bool, deadline: ISO
  fallbackom                  8601, default_if_no_answer} — tri povinné. Otázka bez
                              deadline a defaultu je iný kind (blocker), nie otázka.
  odpoveď prišla              decision komentár s payload.approval_request_comment_id
                              == id mojej žiadosti (pri otázke answers_question_id).
                              Auto-resolve má navyše auto_resolved/policy_rule —
                              berieme ho rovnako, je to tá istá odpoveď.
  rozhodnem (len človek)      POST /api/v1/work-items/{id}/approvals/{requestId}/decision
                              {decision: approve|deny, reason}. Kľúče
                              approval_request_comment_id / approval_outcome NIE sú
                              pisateľné rukou — píše ich len tento door (422 inak), a
                              rozhodnúť môže len human actor, nie autor žiadosti.
  predávam reláciu            kind=handoff, payload {to_handle, context} (+ voliteľný
                              checkpoint blok, WIKI4AI-226).

═══════════════════════════════════════════════════════════════════════════════════
 ČO ADAPTÉR ROBÍ A ČO NIE
═══════════════════════════════════════════════════════════════════════════════════
  Robí: prekladá slová harnessu na kontrakty API, overí tvar tela SKÔR, než niečo
  pošle (chýbajúce `pct` pri context_usage je exit 2 bez jedinej bájty na sieti —
  server by to síce vrátil ako 400, ale adaptér, ktorý volá až potom, čo už vie, že
  to nemôže prejsť, je len hlúpy klient), a nahlási výsledok návratovým kódom.

  Nerobí: žiadne deduplikácie, žiadne retry, žiadne čakanie na človeka inde než v
  `wait-answer`, žiadne schvaľovanie sám sebe. `ask-approval` dvakrát = dve žiadosti
  (komentáre sú append-only, WIKI4AI-148) — harness volá raz na rozhodovací bod a
  identita žiadosti je id komentára, ktoré adaptér vypíše. `wait-answer` a `decide`
  idempotentné sú: prvé je read, druhé je idempotentné na serveri (druhý pokus
  napíše druhý auditný záznam).

═══════════════════════════════════════════════════════════════════════════════════
 KONFIGURÁCIA A EXIT KÓDY
═══════════════════════════════════════════════════════════════════════════════════
  Prostredie: WIKI4AI_BASE_URL, WIKI4AI_TOKEN (agent token `w4a_…` viazaný na actor;
              nikdy nie na príkazovom riadku — `--token` je len pre prípad, že
              prostredie nastaviť nejde).
  Exit 0 — operácia prebehla (heartbeat preskočený throttle oknom je tiež 0).
  Exit 1 — API odpovedalo chybou, alebo nie je dostupné (4xx/5xx, nedoručiteľný
           hostiteľ, chýbajúci token).
  Exit 2 — vstup je zlý SKÔR, než sa volalo (neznámy status/event_type, chýbajúce
           povinné polia, neplatné ISO), alebo `wait-answer` vypršal čas.

  IBA štandardná knižnica. Klient je ten istý tenký klient ako pre MCP a CLI
  (`mcp-server/wiki4ai_client.py`), importovaný cez sys.path — jedna mapa volaní pre
  REST, MCP, CLI aj adaptér. Pridáš operáciu → pridaj ju do snapshotu aj do klienta,
  nie sem.
"""

from __future__ import annotations

import argparse
import json
import sys
import time
import urllib.error
from datetime import date, datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent

# `mcp-server/` je v repozitári o dve úrovne vyššie (adapters/harness/).
_MCP_SERVER_DIR = HERE.parent.parent / "mcp-server"
if str(_MCP_SERVER_DIR) not in sys.path:
    sys.path.insert(0, str(_MCP_SERVER_DIR))

from wiki4ai_client import CoordinationClient  # noqa: E402

EXIT_OK = 0
EXIT_API_ERROR = 1
EXIT_INVALID = 2

# Presence: slová, ktoré prežijú CHECK z V17. 'running' je alias, 'error' a 'offline'
# sa uložiť nedajú — a 'offline' server odvodzuje pri čítaní z veku last_seen_at,
# takže ho adaptér ani nepotrebuje.
PRESENCE_STATUSES = ("idle", "working", "busy")
PRESENCE_ALIASES = {"running": "working"}
PRESENCE_REJECTED = ("error", "offline")

# Hlásenie zdravia (WIKI4AI-232). Množina je uzamknutá SQL CHECKom migrácie V48.
HEALTH_EVENT_TYPES = ("turn_error", "context_usage", "compaction_failed",
                      "subagent_failed", "stuck")
CONTEXT_USAGE = "context_usage"

# approval_request (WIKI4AI-240): šesť polí, všetky text. Rollback, ktorý nikto
# nenapísal, nie je rollback.
APPROVAL_FIELDS = ("host", "command", "reason", "risk", "rollback", "verification")

# Stropy backendu (Bean Validation). Skracovať tu neznamená klamať — znamenať by to
# len 400, ktoré adaptér mohol predpovedať.
NOTE_MAX = 256
DETAIL_MAX = 512
SESSION_REF_MAX = 128

#: Stránka čítania komentárov. Read je stránkovaný ASC, takže odpoveď, ktorá prišla
#: neskôr, je na poslednej stránke — adaptér chádza stránky, nie len prvú.
COMMENTS_PAGE_SIZE = 100

DEFAULT_WAIT_TIMEOUT = 300.0
DEFAULT_WAIT_INTERVAL = 5.0


class UsageError(Exception):
    """Vstup je zlý a adaptér to vie skôr, než niečo pošle. Exit 2, nie 1."""


def _sleep(seconds: float) -> None:
    """Jediné miesto, kde adaptér spí — test ho nahradí, aby nečakal 5 sekúnd."""
    time.sleep(seconds)


# ── validácia, ktorá prebehne pred sieťou ────────────────────────────────────

def normalize_status(value: str) -> str:
    """Presence slovo harnessu → kanonické slovo backendu.

    'running' sa ukladá kanonicky ako 'working', aby sa dva harnessy s rôznym slovom
    zhodli. 'error' a 'offline' CHECK nepustí — a povedať to tu je lacnejšie než
    dostať 400 od servera, ktorý to vie lepšie.
    """
    word = (value or "").strip().lower()
    if word in PRESENCE_ALIASES:
        return PRESENCE_ALIASES[word]
    if word in PRESENCE_STATUSES:
        return word
    if word in PRESENCE_REJECTED:
        raise UsageError(
            f"status '{word}' cannot be stored: the CHECK from V17 refuses it and no "
            f"migration is reserved for it. 'offline' is derived by the server from the "
            f"age of last_seen_at — stop sending heartbeats and it appears by itself. "
            f"Allowed: {', '.join(PRESENCE_STATUSES)} (alias: running).")
    raise UsageError(f"unknown status '{value}'. Allowed: {', '.join(PRESENCE_STATUSES)} "
                     f"(alias: running).")


def check_length(value: str, limit: int, field: str) -> str:
    """Dĺžka je kontrakt, nie dekorácia: dlhšie telo je 400, nie odpoveď."""
    if len(value) > limit:
        raise UsageError(f"{field} is {len(value)} characters; the backend accepts at "
                         f"most {limit}. Shorten it — clipping here would silently "
                         f"change what the record says.")
    return value


def is_iso_date_time(value: str) -> bool:
    """Date alebo date-time v ISO 8601 — rovnaké tri tvary ako backend.

    Backend parsuje (nie pattern-matuje): `LocalDate`, `OffsetDateTime`, `Instant`.
    Termín, ktorý sa nedá porovnať s hodinami, je dekorácia, a adaptér, ktorý ho pošle,
    dostane 400. 'Z' Python < 3.11 v instant neprijme, preto sa nahradí.
    """
    text = (value or "").strip()
    if not text:
        return False
    try:
        date.fromisoformat(text)
        return True
    except ValueError:
        pass
    try:
        datetime.fromisoformat(text.replace("Z", "+00:00"))
        return True
    except ValueError:
        return False


def require_iso(value: str | None, field: str) -> str:
    if not value:
        raise UsageError(f"{field} is required — the contract of the kind demands it.")
    if not is_iso_date_time(value):
        raise UsageError(f"{field} {value!r} is not an ISO 8601 date or date-time "
                         f"(e.g. 2026-11-23 or 2026-11-23T10:00:00Z).")
    return value.strip()


def require_text(value: str | None, field: str) -> str:
    if value is None or not value.strip():
        raise UsageError(f"{field} is required and must not be blank.")
    return value.strip()


# ── klient ───────────────────────────────────────────────────────────────────

def make_client(args) -> CoordinationClient:
    return CoordinationClient(base_url=args.base_url, token=args.token)


def _dry(method: str, path: str, body=None) -> None:
    """Vypíše, čo by adaptér poslal. `--dry-run` nemá žiadny vedľajší účinok."""
    print(f"[dry-run] {method} {path}")
    if body is not None:
        print(json.dumps(body, ensure_ascii=False, indent=2, sort_keys=True))


def api_error(exc: Exception, what: str) -> int:
    """Jediné miesto, kde sa chyba siete/HTTP mení na exit 1 a vetu pre operátora."""
    if isinstance(exc, urllib.error.HTTPError):
        detail = ""
        try:
            detail = exc.read().decode("utf-8", "replace").strip()
        except Exception:  # noqa: BLE001 — telo je bonus, nie povinnosť
            detail = ""
        print(f"CHYBA: {what}: HTTP {exc.code}" + (f" — {detail[:400]}" if detail else ""),
              file=sys.stderr)
    elif isinstance(exc, RuntimeError):
        # chýbajúci token: konfigurácia, ale pre volajúceho je to tá istá trieda
        # „nikam som sa nedovolal“
        print(f"CHYBA: {what}: {exc}", file=sys.stderr)
    else:
        print(f"CHYBA: {what}: {exc}", file=sys.stderr)
    return EXIT_API_ERROR


# ── heartbeat a relácia ──────────────────────────────────────────────────────

def cmd_heartbeat(args) -> int:
    """Nahlási, že actor je živý. `--session-ref` ide osobitným PUT, nie telom.

    Heartbeat sessionRef akceptuje a validuje, ale neukladá — stĺpec `session_ref`
    patrí runtime profilu. Adaptér to vie, preto ju pošle `PUT /actors/{id}`; inak by
    adaptér hlásil, že relácia je zaznamenaná, a nezaznamenala by sa.
    """
    body: dict = {}
    if args.status is not None:
        body["status"] = normalize_status(args.status)
    if args.note is not None:
        body["note"] = check_length(args.note, NOTE_MAX, "note")

    session_ref = None
    if args.session_ref is not None:
        session_ref = check_length(args.session_ref, SESSION_REF_MAX, "session-ref")

    if args.dry_run:
        _dry("POST", f"/api/v1/actors/{args.actor}/heartbeat", body or None)
        if session_ref is not None:
            _dry("PUT", f"/api/v1/actors/{args.actor}", {"sessionRef": session_ref})
        print("  dry-run: nič neposlané")
        return EXIT_OK

    client = make_client(args)
    try:
        client.actor_heartbeat(args.actor, body or None)
        print(f"heartbeat: actor {args.actor}"
              + (f" status {body['status']}" if "status" in body else "")
              + " nahlásený (druhé volanie do 30 s server preskočí a vráti 204)")
        if session_ref is not None:
            client.actor_update(args.actor, {"sessionRef": session_ref})
            print(f"sessionRef nastavená na {session_ref!r} (PUT /actors/{args.actor})")
    except (urllib.error.HTTPError, urllib.error.URLError, OSError, RuntimeError) as exc:
        return api_error(exc, "heartbeat")
    return EXIT_OK


# ── hlásenie zdravia ─────────────────────────────────────────────────────────

def cmd_event(args) -> int:
    """Co vidím vo vlastnej relácii. `pct` pri context_usage sa kontroluje tu.

    Server by pri chýbajúcom `pct` vrátil 400 — adaptér, ktorý to vie vopred,
    nevyužije request na niečo, čo odmietnu. Neznámy `eventType` je tiež exit 2:
    množina je uzamknutá SQL CHECKom a žiadne slovo navyše sa nedá vymyslieť
    klientom.
    """
    event_type = (args.type or "").strip().lower()
    if event_type not in HEALTH_EVENT_TYPES:
        raise UsageError(f"unknown event type '{args.type}'. Allowed: "
                         f"{', '.join(HEALTH_EVENT_TYPES)}.")

    body: dict = {"eventType": event_type}
    if event_type == CONTEXT_USAGE:
        if args.pct is None:
            raise UsageError("context_usage requires --pct: the percent of the context "
                             "window in use, 0..100. The type is a number or nothing.")
        body["pct"] = args.pct
    elif args.pct is not None:
        body["pct"] = args.pct
    if args.pct is not None and not 0 <= args.pct <= 100:
        raise UsageError(f"--pct must be 0..100, got {args.pct}.")

    if args.detail is not None:
        body["detail"] = check_length(args.detail, DETAIL_MAX, "detail")
    if args.session_ref is not None:
        body["sessionRef"] = check_length(args.session_ref, SESSION_REF_MAX, "session-ref")

    if args.dry_run:
        _dry("POST", f"/api/v1/actors/{args.actor}/events", body)
        print("  dry-run: nič neposlané")
        return EXIT_OK

    client = make_client(args)
    try:
        saved = client.actor_event_report(args.actor, body)
    except (urllib.error.HTTPError, urllib.error.URLError, OSError, RuntimeError) as exc:
        return api_error(exc, "event")
    event_id = (saved or {}).get("id")
    print(f"event {event_type} nahlásený actorovi {args.actor}"
          + (f" (id {event_id})" if event_id else "")
          + (f" pct {args.pct}" if args.pct is not None else "")
          + " — na rozdiel od heartbeatu sa tu neškrtí")
    return EXIT_OK


# ── pending decisions ────────────────────────────────────────────────────────

def cmd_ask_approval(args) -> int:
    """Žiadosť o zmenu na hostiteľovi. Šesť polí, všetky povinné.

    Idempotencia tu zámerne nie je: komentáre sú append-only a identita žiadosti je
    id komentára. Harness volá raz na rozhodovací bod; opakované zavolanie vytvorí
    druhú žiadosť, a to je správne — nie je to tá istá veta.
    """
    payload = {}
    missing = []
    for field in APPROVAL_FIELDS:
        value = getattr(args, field, None)
        if value is None or not value.strip():
            missing.append(f"--{field.replace('_', '-')}")
            continue
        payload[field] = value.strip()
    if missing:
        raise UsageError(
            "approval_request needs all six fields; missing: "
            + ", ".join(missing)
            + ". A rollback nobody wrote down is a rollback nobody has — the audit of "
              "the decision only works when every field the decision needs is a field "
              "of the record. Never put a secret value in any of them: reference it "
              "out-of-band (e.g. a vault entry id).")

    if args.patch:
        payload["patch"] = args.patch.strip()
    if args.deadline:
        payload["deadline"] = require_iso(args.deadline, "--deadline")

    body = {"kind": "approval_request",
            "body": args.body.strip() if args.body and args.body.strip()
            else f"Approval request: {payload['command']} on host {payload['host']}",
            "payload": payload}

    if args.dry_run:
        _dry("POST", f"/api/v1/work-items/{args.item}/comments", body)
        print("  dry-run: nič neposlané")
        return EXIT_OK

    client = make_client(args)
    try:
        created = client.workitem_comment(args.item, body) or {}
    except (urllib.error.HTTPError, urllib.error.URLError, OSError, RuntimeError) as exc:
        return api_error(exc, "ask-approval")

    comment_id = created.get("id")
    print(f"approval_request vytvorený: komentár {comment_id} na iteme {args.item}")
    if created.get("approvalStatus"):
        # WIKI4AI-238: politika mohla rozhodnúť hneď — 201 už nesie odvodený stav.
        print(f"  rozhodnuté okamžite: approvalStatus={created['approvalStatus']}"
              + (f", decision komentár {created.get('decisionCommentId')}"
                 if created.get("decisionCommentId") else ""))
    else:
        print(f"  čaká na rozhodnutie: adapter.py wait-answer --item {args.item} "
              f"--request-comment {comment_id}")
    return EXIT_OK


def cmd_ask_question(args) -> int:
    """Otázka s termínom a fallbackom. Bez nich to nie je otázka.

    Kontrakt kindu `question` vyžaduje tri polia: `blocking` (boolean), `deadline`
    (ISO 8601) a `default_if_no_answer` (text). Otázka bez termínu a bez odpovede,
    ktorú použiť, keď nikto neodpovie, je blocker s `needs_human` — iný kind s inými
    dôsledkami. Adaptér to odmietne tu, nie server.
    """
    payload = {
        "blocking": bool(args.blocking),
        "deadline": require_iso(args.deadline, "--deadline"),
        "default_if_no_answer": require_text(args.default, "--default"),
    }
    body = {"kind": "question",
            "body": require_text(args.text, "--text"),
            "payload": payload}

    if args.dry_run:
        _dry("POST", f"/api/v1/work-items/{args.item}/comments", body)
        print("  dry-run: nič neposlané")
        return EXIT_OK

    client = make_client(args)
    try:
        created = client.workitem_comment(args.item, body) or {}
    except (urllib.error.HTTPError, urllib.error.URLError, OSError, RuntimeError) as exc:
        return api_error(exc, "ask-question")

    print(f"question vytvorený: komentár {created.get('id')} na iteme {args.item}; "
          f"deadline {payload['deadline']}; fallback: {payload['default_if_no_answer']}")
    if payload["blocking"]:
        print("  blocking=true — item stojí, kým nie je odpovedané")
    return EXIT_OK


def _comments_page(client: CoordinationClient, item_id: int, page: int) -> dict:
    """Jedna stránka komentárov.

    Tenký klient mapuje operácie 1:1 so snapshotom a `workitem_comments_list` neexponuje
    `page`/`size` — read je ale stránkovaný (default 50, radenie createdAt ASC).
    Adaptér preto ide cez `_call` toho istého klienta: tá istá autentizácia, tá istá
    base URL, žiadne vlastné HTTP. Prvá stránka by bola najstarších 50 komentárov,
    teda presne tá, kde odpoveď ešte nie je.
    """
    return client._call("GET",
                        f"/v1/work-items/{item_id}/comments"
                        f"?page={page}&size={COMMENTS_PAGE_SIZE}") or {}


def find_answer(comments: list, request_id: int) -> dict | None:
    """Rozhodnutie, ktoré menuje MOJU žiadosť — a len ono.

    Dva kľúče, dva druhy čakania: `approval_request_comment_id` (WIKI4AI-240) pre
    žiadosť o zmenu hostiteľa, `answers_question_id` (WIKI4AI-246) pre otázku.
    Auto-resolved rozhodnutie má navyše `auto_resolved`/`policy_rule` — je to tá istá
    odpoveď, len ju napísala politika namiesto človeka, a berieme ju rovnako.
    """
    for comment in comments:
        if comment.get("kind") != "decision":
            continue
        payload = comment.get("payload") or {}
        if (payload.get("approval_request_comment_id") == request_id
                or payload.get("answers_question_id") == request_id):
            return comment
    return None


def scan_for_answer(client: CoordinationClient, item_id: int, request_id: int) -> dict | None:
    """Prechádza stránky komentárov, kým nenájde odpoveď alebo neminie poslednú."""
    page = 0
    while True:
        data = _comments_page(client, item_id, page)
        rows = data.get("content") or []
        found = find_answer(rows, request_id)
        if found is not None:
            return found
        if not rows or data.get("last", True):
            return None
        page += 1


def cmd_wait_answer(args) -> int:
    """Počká, kým sa žiadosť nedostane z wiki do relácie. JSON na stdout.

    Toto je jediné miesto, kde adaptér čaká. Vypíše NÁJDENÉ ROZHODNUTIE ako JSON
    (nie len status), aby si z neho harness prečítal `approval_outcome`, `reason`
    aj to, či rozhodol človek alebo politika. Vypršaný čas je exit 2 — harness má
    fallback otázky (`default_if_no_answer`) alebo blocker, nie done.
    """
    if args.timeout < 0 or args.interval < 0:
        raise UsageError("--timeout and --interval must not be negative.")

    if args.dry_run:
        _dry("GET", f"/api/v1/work-items/{args.item}/comments"
                    f"?page=0&size={COMMENTS_PAGE_SIZE}")
        print(f"  dry-run: čakal by by {args.timeout}s na rozhodnutie menujúce "
              f"komentár {args.request_comment}; nič neposlané")
        return EXIT_OK

    client = make_client(args)
    deadline = time.monotonic() + args.timeout
    polls = 0
    while True:
        polls += 1
        try:
            found = scan_for_answer(client, args.item, args.request_comment)
        except (urllib.error.HTTPError, urllib.error.URLError, OSError, RuntimeError) as exc:
            return api_error(exc, "wait-answer")

        if found is not None:
            json.dump(found, sys.stdout, ensure_ascii=False, indent=2, sort_keys=True)
            sys.stdout.write("\n")
            payload = found.get("payload") or {}
            print(f"odpoveď nájdená po {polls} dotaze(s): komentár {found.get('id')}, "
                  f"outcome={payload.get('approval_outcome') or payload.get('what')}",
                  file=sys.stderr)
            return EXIT_OK

        if time.monotonic() >= deadline:
            print(f"CHYBA: wait-answer: do {args.timeout}s neprišlo rozhodnutie "
                  f"menujúce komentár {args.request_comment} na iteme {args.item}. "
                  f"Žiadosť stále čaká — fallback je default otázky, alebo blocker, "
                  f"nie done.", file=sys.stderr)
            return EXIT_INVALID

        _sleep(min(args.interval, max(0.0, deadline - time.monotonic())))


def cmd_decide(args) -> int:
    """Rozhodnúť o žiadosti — dverami, ktoré to vynucujú, nie rukou napísaným payloadom.

    Kľúče `approval_request_comment_id` a `approval_outcome` nie sú pisateľné v
    `POST .../comments`: server ich odmietne (422), pretože by to znamenalo, že si
    agent schváli vlastnú zmenu hostiteľa. Dvere `POST .../approvals/{requestId}/decision`
    navyše vyžadujú human actora, ktorý nie je autorom žiadosti. Adaptér to vie a preto
    tu neponúka cestu okolo — ponúka tú správnu.
    """
    decision = (args.decision or "").strip().lower()
    if decision in ("approve", "approved"):
        decision = "approve"
    elif decision in ("deny", "denied"):
        decision = "deny"
    else:
        raise UsageError(f"--decision must be approve or deny, got {args.decision!r}.")
    reason = require_text(args.reason, "--reason")

    body = {"decision": decision, "reason": reason}
    if args.dry_run:
        _dry("POST", f"/api/v1/work-items/{args.item}/approvals/{args.request}/decision",
             body)
        print("  dry-run: nič neposlané")
        return EXIT_OK

    client = make_client(args)
    try:
        view = client.workitem_approval_decision(args.item, args.request, body) or {}
    except (urllib.error.HTTPError, urllib.error.URLError, OSError, RuntimeError) as exc:
        return api_error(exc, "decide")
    print(f"rozhodnutie {decision} zaznamenané o žiadosti {args.request} "
          f"(approvalStatus={view.get('approvalStatus')}, "
          f"decision komentár {view.get('decisionCommentId')})")
    return EXIT_OK


# ── handoff ──────────────────────────────────────────────────────────────────

CHECKPOINT_REQUIRED = ("goal", "done", "remaining", "next")


def cmd_handoff(args) -> int:
    """Predanie relácie inému actorovi. `to_handle` musí byť aktívny actor tohto projektu.

    Voliteľný `checkpoint` blok (WIKI4AI-226) je to, čo robí z handoffu objekt, z
    ktorého hociktorý harness nadviaže: goal, done[], remaining[], next. Bez neho je
    handoff veta; s ním je stav. `remaining` je povinné preto, lebo incident, ktorý
    táto karta končí, bol handoff, v ktorom sa „čo ešte zostalo“ stratilo v proze.
    """
    payload = {"to_handle": require_text(args.to, "--to"),
               "context": require_text(args.context, "--context")}

    if args.checkpoint:
        try:
            checkpoint = json.loads(Path(args.checkpoint).read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError) as exc:
            raise UsageError(f"--checkpoint file {args.checkpoint!r} is not readable "
                             f"JSON: {exc}") from exc
        if not isinstance(checkpoint, dict):
            raise UsageError("--checkpoint must be a JSON object with goal, done, "
                             "remaining, next.")
        missing = [key for key in CHECKPOINT_REQUIRED if key not in checkpoint]
        if missing:
            raise UsageError(f"checkpoint is missing: {', '.join(missing)}. A "
                             f"checkpoint that cannot state what is left is not a "
                             f"checkpoint.")
        for key in ("done", "remaining"):
            if not isinstance(checkpoint.get(key), list):
                raise UsageError(f"checkpoint.{key} must be an array.")
        payload["checkpoint"] = checkpoint

    body = {"kind": "handoff", "body": payload["context"], "payload": payload}

    if args.dry_run:
        _dry("POST", f"/api/v1/work-items/{args.item}/comments", body)
        print("  dry-run: nič neposlané")
        return EXIT_OK

    client = make_client(args)
    try:
        created = client.workitem_comment(args.item, body) or {}
    except (urllib.error.HTTPError, urllib.error.URLError, OSError, RuntimeError) as exc:
        return api_error(exc, "handoff")
    print(f"handoff → {payload['to_handle']}: komentár {created.get('id')} na iteme "
          f"{args.item}"
          + (" (s checkpoint blokom)" if "checkpoint" in payload else ""))
    return EXIT_OK


# ── príkazový riadok ─────────────────────────────────────────────────────────

def _add_common(parser: argparse.ArgumentParser) -> None:
    parser.add_argument("--base-url", default=None,
                        help="prepíše WIKI4AI_BASE_URL")
    parser.add_argument("--token", default=None,
                       help="prepíše WIKI4AI_TOKEN (uprednostni prostredie)")
    parser.add_argument("--dry-run", action="store_true",
                       help="vypíš, čo by sa poslalo; nič neposiel, exit 0")


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="adapter.py",
        description="Referenčný adaptér harnessu (WIKI4AI-223). Wiki nevie, v akom "
                    "harnessu agent beží — tento súbor ten rozdiel prekladá. Výmena "
                    "harnessu = výmena adaptéra, nie prerábka procesov.",
        epilog="Premenné prostredia: WIKI4AI_BASE_URL, WIKI4AI_TOKEN (agent token "
               "w4a_… viazaný na actor). Exit: 0 ok, 1 chyba API, 2 zlý vstup alebo "
               "vypršaný čas čakania.",
    )
    # Dest sa volá `_subcommand`, nie `command`. Nie je to kozmetika: `ask-approval`
    # má flag `--command` a argparse kladie hodnoty subpríkazu do toho istého
    # menovného priestoru — keby sa oboje volalo `command`, hodnota flagu by
    # prepísala meno subpríkazu (alebo naopak) a dispatch by bol tichá náhoda.
    sub = parser.add_subparsers(dest="_subcommand", required=True)

    hb = sub.add_parser("heartbeat",
                        help="nahlás, že actor je živý (--session-ref ide PUTom)")
    hb.add_argument("--actor", required=True, type=int, metavar="ID",
                    help="id actora, ktorému patrí relácia")
    hb.add_argument("--status", default=None, metavar="WORD",
                    help="idle | working | busy (running je alias working)")
    hb.add_argument("--note", default=None, metavar="TEXT",
                    help=f"poznámka pre operátora, max {NOTE_MAX} znakov")
    hb.add_argument("--session-ref", default=None, metavar="REF",
                    help="nastaví sessionRef cez PUT /actors/{id} — heartbeat ju "
                         "neukladá")
    _add_common(hb)
    hb.set_defaults(func=cmd_heartbeat)

    ev = sub.add_parser("event",
                        help="nahlás, čo vidíš vo vlastnej relácii (zdravie, WIKI4AI-232)")
    ev.add_argument("--actor", required=True, type=int, metavar="ID")
    ev.add_argument("--type", required=True, metavar="TYPE",
                    help=" | ".join(HEALTH_EVENT_TYPES))
    ev.add_argument("--pct", type=int, default=None, metavar="0..100",
                    help="povinné pri context_usage")
    ev.add_argument("--detail", default=None, metavar="TEXT",
                    help=f"čo sa stalo, max {DETAIL_MAX} znakov")
    ev.add_argument("--session-ref", default=None, metavar="REF")
    _add_common(ev)
    ev.set_defaults(func=cmd_event)

    ask = sub.add_parser("ask-approval",
                         help="žiadosť o zmenu na hostiteľovi (pending decision)")
    ask.add_argument("--item", required=True, type=int, metavar="ID")
    for field in APPROVAL_FIELDS:
        ask.add_argument(f"--{field.replace('_', '-')}", dest=field, default=None,
                         metavar="TEXT", required=False,
                         help=f"{field} — povinné, text")
    ask.add_argument("--patch", default=None, metavar="TEXT",
                     help="voliteľné: patch alebo odkaz na neho")
    ask.add_argument("--deadline", default=None, metavar="ISO",
                     help="voliteľné: odkedy je nerozhodnutá žiadosť aj problém "
                          "ownera (nikdy o ničom nerozhoduje sama)")
    ask.add_argument("--body", default=None, metavar="TEXT",
                     help="veta karty; default je zostavený z command a host")
    _add_common(ask)
    ask.set_defaults(func=cmd_ask_approval)

    q = sub.add_parser("ask-question",
                       help="otázka s termínom a fallbackom (pending decision)")
    q.add_argument("--item", required=True, type=int, metavar="ID")
    q.add_argument("--text", required=True, metavar="TEXT",
                   help="otázka ako body komentára")
    q.add_argument("--deadline", required=True, metavar="ISO",
                   help="povinné: ISO 8601 date alebo date-time")
    q.add_argument("--default", required=True, metavar="TEXT",
                   help="povinné: čo použiť, keď nikto neodpovie")
    q.add_argument("--blocking", action="store_true",
                   help="item stojí, kým nie je odpovedané (default false)")
    _add_common(q)
    q.set_defaults(func=cmd_ask_question)

    wait = sub.add_parser("wait-answer",
                          help="počkaj na rozhodnutie menujúce moju žiadosť; JSON na stdout")
    wait.add_argument("--item", required=True, type=int, metavar="ID")
    wait.add_argument("--request-comment", required=True, type=int, metavar="ID",
                      help="id MOJHO approval_request alebo question komentára")
    wait.add_argument("--timeout", type=float, default=DEFAULT_WAIT_TIMEOUT,
                      metavar="S", help=f"default {DEFAULT_WAIT_TIMEOUT}s")
    wait.add_argument("--interval", type=float, default=DEFAULT_WAIT_INTERVAL,
                      metavar="S", help=f"medzera medzi dotazmi, default {DEFAULT_WAIT_INTERVAL}s")
    _add_common(wait)
    wait.set_defaults(func=cmd_wait_answer)

    dec = sub.add_parser("decide",
                         help="rozhodni o žiadosti dverami pre human actora (approve|deny)")
    dec.add_argument("--item", required=True, type=int, metavar="ID")
    dec.add_argument("--request", required=True, type=int, metavar="ID",
                     help="id approval_request komentára, o ktorom sa rozhoduje")
    dec.add_argument("--decision", required=True, metavar="approve|deny")
    dec.add_argument("--reason", required=True, metavar="TEXT",
                     help="povinné: audit bez dôvodu hovorí len, že niekto stlačil tlačidlo")
    _add_common(dec)
    dec.set_defaults(func=cmd_decide)

    ho = sub.add_parser("handoff", help="predaj reláciu inému actorovi")
    ho.add_argument("--item", required=True, type=int, metavar="ID")
    ho.add_argument("--to", required=True, metavar="HANDLE",
                    help="handle aktívneho actora, ktorý je členom projektu itemu")
    ho.add_argument("--context", required=True, metavar="TEXT")
    ho.add_argument("--checkpoint", default=None, metavar="FILE",
                    help="voliteľné: JSON s goal, done[], remaining[], next (WIKI4AI-226)")
    _add_common(ho)
    ho.set_defaults(func=cmd_handoff)

    return parser


def main(argv=None) -> int:
    args = build_parser().parse_args(argv)
    try:
        return args.func(args)
    except UsageError as exc:
        print(f"CHYBA: {exc}", file=sys.stderr)
        return EXIT_INVALID


if __name__ == "__main__":
    sys.exit(main())
