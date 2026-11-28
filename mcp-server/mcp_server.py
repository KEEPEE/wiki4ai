"""
Wiki4AI MCP Server
==================
MCP (Model Context Protocol) server that exposes Wiki4AI REST API as tools.

Usage:
  python mcp_server.py --base-url http://localhost:8080/api --token eyJhbGci...

Connect your AI agent to this server via stdio or SSE transport.

Authentication (WIKI4AI-252, D-116 — fail-closed):
  - Endpoint access control (SSE mode): every request to the SSE endpoint and
    to /messages/ must carry "Authorization: Bearer <token>". The token is
    accepted when it equals MCP_JWT_TOKEN (when set) OR when the backend
    accepts it as an identity (GET /v1/actors/whoami with it returns 200;
    verdict cached ~60 s). Missing or rejected tokens get HTTP 401.
    An empty/unset MCP_JWT_TOKEN does NOT open the endpoint anymore; the only
    way to run open (local development) is MCP_ALLOW_UNAUTHENTICATED=1.
  - Backend identity JWT for Wiki4AI API calls:
      * Via client request header (SSE mode): Authorization: Bearer <token>
      * Via CLI argument: --token <jwt_token>

Priority order for backend identity JWT token:
  1. Client-provided token (via SSE request headers) — highest priority
  2. CLI argument --token
  3. No authentication (unauthenticated access)

This allows clients to dynamically provide their own JWT tokens without
requiring server-side configuration.

Note: MCP_JWT_TOKEN is an access credential for the MCP SSE endpoint, not a
backend identity token. It is deliberately NOT forwarded to the Wiki4AI
backend: the backend rejects any Bearer value that is not a valid
app-signed JWT with HTTP 401 — even on public endpoints.
"""

import argparse
import base64
import contextvars
import hmac
import os
import sys
from typing import Dict, List, Optional

try:
    from fastmcp import FastMCP
except ImportError:
    print("ERROR: fastmcp is required. Install with: pip install fastmcp")
    sys.exit(1)

# ─── MCP Instance (created at module level so @mcp.resource decorators work) ──

mcp = FastMCP("wiki4ai")


# ─── Configuration ────────────────────────────────────────────────────────────

DEFAULT_BASE_URL = "http://localhost:8080/api"

# Global base URL (set via CLI argument or environment variable)
BASE_URL: str = DEFAULT_BASE_URL

# Global JWT token (set via CLI argument, env var, or default to None for unauthenticated access)
JWT_TOKEN: Optional[str] = None

# Context variable for per-request JWT tokens from SSE clients
# This allows dynamic authentication without server-side configuration
jwt_token_context: contextvars.ContextVar[Optional[str]] = contextvars.ContextVar("jwt_token", default=None)


def set_base_url(url: str):
    """Set the backend API base URL."""
    global BASE_URL
    if not url.endswith("/"):
        url += "/"
    BASE_URL = url


def set_jwt_token(token: Optional[str]):
    """Set the JWT authentication token.

    Args:
        token: JWT Bearer token string, or None for unauthenticated access (e.g., health checks)
    """
    global JWT_TOKEN
    JWT_TOKEN = token


def get_current_jwt_token() -> Optional[str]:
    """Get the current JWT token for this request context.

    Priority order:
      1. Client-provided token from SSE request headers
      2. Server-side configured token (CLI arg or env var)

    Returns:
        The effective JWT token to use, or None if no authentication is available.
    """
    # Check client-provided token first (highest priority)
    client_token = jwt_token_context.get()
    if client_token:
        return client_token
    
    # Fall back to server-side configured token
    global JWT_TOKEN
    return JWT_TOKEN


# ─── HTTP Client (no external deps beyond stdlib) ──────────────────────────────

import json as _json
from urllib.request import Request, urlopen
from urllib.error import HTTPError, URLError


# ─── WIKI4AI-221: časové pečiatky s zónou ─────────────────────────────────────
#
# Backend posiela vedľa každého naivného časového poľa aj dvojníka `<name>Utc`
# (ISO 8601 s `Z`). Naivné pole ostáva nedotknuté — na tomto API beží celá
# koordinácia agentov (MCP nástroje, REST helpery, director_watch.py, DSH
# watchdog) a D-85 zakazuje meniť existujúce pole: pribúda, nenahradzuje sa.
#
# MCP navyše dopĺňa `<name>Local`, ten istý okamih v Europe/Bratislava. Dôvod
# nie je okrasný: agent, ktorý vidí „15:23“ a sedí na Slovensku, si UTC mýli s
# miestnym časom presne vtedy, keď obnovuje lease alebo číta „lease do 15:47“.
# Local je pomôcka na čítanie — rozhodovať sa má v UTC, a preto je `<name>Utc`
# zdroj pravdy a Local sa k nemu iba viaže.
#
# Pridáva sa to v miestach, ktorými prechádza každá odpoveď backendu
# (_api_request a _api_request_multipart), takže žiadny nástroj na to nemôže
# zabudnúť a žiadny čas nešiel na drôt bez zóny.
from datetime import datetime, timezone
from zoneinfo import ZoneInfo

try:  # pragma: no cover - závisí od obrazu, nie od kódu
    _LOCAL_TZ = ZoneInfo("Europe/Bratislava")
except Exception:
    # python:3.12-slim nemá IANA databázu zón; requirements.txt ťahá `tzdata`,
    # lebo zoneinfo ju hľadá práve v ňom. Ak by sa stratila v obraze, pevný
    # offset by bol horší ako nič — v marci a v októbri by ukazoval inú hodinu
    # a agent by to nepoznal. Radšej Local nepridáme a `<name>Utc` ostane
    # jediná pravda.
    _LOCAL_TZ = None


def _parse_zoned(value):
    """ISO reťazec so zónou -> aware datetime; inak None.

    `Z` sa v Pythonu < 3.11 nedá parse-núť priamo, preto sa mení na +00:00.
    Naivný reťazec (bez zóny) vracia None: naivné pole nie je zdroj, z ktorého
    sa dá odvodiť miestny čas, a pridať k nemu Local by znamenalo hádať zónu —
    presne tú chybu, ktorú táto karta rieši.
    """
    if not isinstance(value, str) or not value:
        return None
    text = value[:-1] + "+00:00" if value.endswith("Z") else value
    try:
        parsed = datetime.fromisoformat(text)
    except ValueError:
        return None
    return parsed if parsed.tzinfo is not None else None


def _annotate_times(payload):
    """Rekurzívne doplní `<name>Local` pre každé `<name>Utc` s ISO časom so zónou.

    Nič iné nemení — kľúče, poradie ani hodnoty ostávajú. Kľúč, ktorý síce
    končí na `Utc`, ale hodnotu má inak než čas (textové pole, číslo, null),
    dvojníka nedostane: pravidlo je viazané na formát hodnoty, nie na meno.
    """
    if isinstance(payload, dict):
        out = {}
        for key, value in payload.items():
            out[key] = _annotate_times(value)
            if key.endswith("Utc") and _LOCAL_TZ is not None:
                parsed = _parse_zoned(value)
                if parsed is not None:
                    out[key[:-3] + "Local"] = parsed.astimezone(_LOCAL_TZ).isoformat()
        return out
    if isinstance(payload, list):
        return [_annotate_times(item) for item in payload]
    return payload


def _api_request(method: str, path: str, body: Optional[dict] = None,
                 extra_headers: Optional[dict] = None) -> dict:
    """Make an HTTP request to the Wiki4AI backend API.

    Args:
        method: HTTP method (GET, POST, PUT, DELETE, etc.)
        path: API path (e.g., '/v1/projects')
        body: Optional JSON body for POST/PUT requests
        extra_headers: Optional additional headers. WIKI4AI-241 vrstva 2:
            replay pripája ``Idempotency-Key``. ``None`` — čo volá dnes —
            sa správa presne ako predtým (D-85).

    Returns:
        Parsed JSON response as a dict or list

    Raises:
        MCPToolError: On HTTP errors or connection failures
    """
    url = BASE_URL + path.lstrip("/")
    data = _json.dumps(body).encode("utf-8") if body else None
    headers = {"Content-Type": "application/json"}
    if extra_headers:
        headers.update(extra_headers)

    # Add JWT Bearer token for authentication (if configured)
    # Uses client-provided token from SSE request headers with highest priority
    current_token = get_current_jwt_token()
    if current_token:
        headers["Authorization"] = f"Bearer {current_token}"

    req = Request(url, data=data, headers=headers, method=method)

    try:
        with urlopen(req, timeout=30) as resp:
            content = resp.read().decode("utf-8")
            # WIKI4AI-221: jediné miesto, kadiaľ sa odpoveď backendu
            # dostáva k nástrojom — preto sa tu dopĺňajú `<name>Local`.
            return _annotate_times(_json.loads(content)) if content else {}
    except HTTPError as e:
        error_body = e.read().decode("utf-8", errors="replace")
        raise MCPToolError(
            f"API Error {e.code}: {error_body}",
            status_code=e.code,
            details=_json.loads(error_body) if error_body else None,
        )
    except (URLError, TimeoutError, ConnectionError) as e:
        # WIKI4AI-241: connection-level failure (server down), NOT an HTTP
        # answer. A write that never reached the backend is parked in the
        # local offline queue so the outage cannot swallow it; the agent is
        # told it is saved instead of merely failed. Reads are never queued —
        # the server stays the authority and a stale read served as current
        # would be a lie. An HTTPError (server answered 4xx/5xx) never lands
        # here: the request reached the backend and its outcome is unknown,
        # so queueing it could duplicate a write the backend already applied.
        reason = getattr(e, "reason", None) or e
        queued = _offline_enqueue_if_write(method, path, body, reason)
        if queued is not None:
            raise MCPToolError(
                f"Backend unreachable ({reason}). The write {method.upper()} {path} "
                f"was saved to the local offline queue (id={queued['id']}) and will be "
                "replayed in order when the backend returns — do NOT resend it. "
                "Inspect the queue with offline_queue_list.",
            )
        raise MCPToolError(f"Connection failed to {url}: {reason}")


def _api_request_text(method: str, path: str) -> str:
    """Make an HTTP GET whose response is a document, not JSON (WIKI4AI-227).

    The agent brief is Markdown on purpose: it is meant to be pasted into an agent,
    not parsed by one. Parsing it as JSON would either fail or force every consumer
    to unwrap a string, so this path keeps the bytes as they arrived. Error handling
    is the same as in :func:`_api_request` — a 400 or 404 still becomes an
    ``MCPToolError`` with the backend's message, because a brief that silently
    returns nothing is an agent running without its rules.
    """
    url = BASE_URL + path.lstrip("/")
    headers = {"Accept": "text/markdown"}

    current_token = get_current_jwt_token()
    if current_token:
        headers["Authorization"] = f"Bearer {current_token}"

    req = Request(url, headers=headers, method=method)

    try:
        with urlopen(req, timeout=30) as resp:
            return resp.read().decode("utf-8")
    except HTTPError as e:
        error_body = e.read().decode("utf-8", errors="replace")
        raise MCPToolError(
            f"API Error {e.code}: {error_body}",
            status_code=e.code,
            details=_json.loads(error_body) if error_body else None,
        )
    except URLError as e:
        raise MCPToolError(f"Connection failed to {url}: {e.reason}")


def _api_request_multipart(
    path: str,
    field_name: str,
    filename: str,
    content_type: str,
    data: bytes,
) -> dict:
    """Make a multipart/form-data HTTP request to the Wiki4AI backend API.

    Used by upload_image (WIKI4AI-64) to send binary image payloads — the JSON
    _api_request helper cannot carry raw bytes. Authentication works exactly
    like _api_request: the effective JWT (X-Wiki4AI-JWT identity channel on
    gated instances, Authorization header on open instances, or a server-side
    --token) is attached as a Bearer token.

    Args:
        path: API path (e.g., '/v1/images/my-project')
        field_name: multipart form field name (the backend expects "file")
        filename: original filename for the Content-Disposition header
        content_type: MIME type of the file part (backend re-detects from magic bytes)
        data: raw file bytes

    Returns:
        Parsed JSON response as a dict

    Raises:
        MCPToolError: On HTTP errors or connection failures
    """
    import uuid as _uuid

    boundary = "----Wiki4AIMultipart" + _uuid.uuid4().hex
    safe_filename = filename.replace("\r", "").replace("\n", "") or "upload.bin"

    body = bytearray()
    body += f"--{boundary}\r\n".encode("ascii")
    body += (
        f'Content-Disposition: form-data; name="{field_name}"; filename="{safe_filename}"\r\n'
    ).encode("utf-8")
    body += f"Content-Type: {content_type}\r\n".encode("utf-8")
    body += b"\r\n"
    body += data
    body += f"\r\n--{boundary}--\r\n".encode("ascii")

    url = BASE_URL + path.lstrip("/")
    headers = {"Content-Type": f"multipart/form-data; boundary={boundary}"}

    current_token = get_current_jwt_token()
    if current_token:
        headers["Authorization"] = f"Bearer {current_token}"

    req = Request(url, data=bytes(body), headers=headers, method="POST")

    try:
        with urlopen(req, timeout=60) as resp:
            content = resp.read().decode("utf-8")
            # WIKI4AI-221: multipart (upload_image) prechádza tou istou
            # úpravou, aby ani jedna cesta nevrátila čas bez zóny.
            return _annotate_times(_json.loads(content)) if content else {}
    except HTTPError as e:
        error_body = e.read().decode("utf-8", errors="replace")
        raise MCPToolError(
            f"API Error {e.code}: {error_body}",
            status_code=e.code,
            details=_json.loads(error_body) if error_body else None,
        )
    except URLError as e:
        raise MCPToolError(f"Connection failed to {url}: {e.reason}")


class MCPToolError(Exception):
    """Custom exception for MCP tool errors."""

    def __init__(self, message: str, status_code: int = 0, details=None):
        self.message = message
        self.status_code = status_code
        self.details = details
        super().__init__(message)


# ─── WIKI4AI-241: offline fronta zápisov ─────────────────────────────────────
#
# Dva výpadky .4 (2026-11-20) ukázali cestu, ktorou sa zápis nedostal k
# backendu a agent si ho musel ručne odkladať do súboru a neskôr prepisovať.
# Táto vrstva úschovu automatizuje: JSON zápis (POST/PUT/PATCH/DELETE),
# ktorý sa pre ZLYHANIE SPOJENIA (nie HTTP chybu) nedostal na backend, sa
# uloží ako jeden riadok JSONL fronty a agent dostane chybu, ktorá hovorí,
# že je uložený — nie že stratene zlyhal.
#
# Pravidlá, ktorá vrstva striktne drží:
# - Server je autorita. Fronta je úschova, nie zdroj pravdy: pri dostupnom
#   backendi sa správanie `_api_request` vôbec nemení (D-85).
# - GET sa nefrontuje nikdy. Čítanie bez servera by vrátilo zastaraný stav
#   ako súčasný a GET nikdy neposúva kurzor ani seen-marker.
# - HTTPError (4xx/5xx) sa nefrontuje: request dospel k backendu a jeho
#   výsledok je z pohľadu klienta neznámy — opätovné zaradenie by mohlo
#   zdvojnásobiť zápis, ktorý backend už aplikoval.
# - Idempotency key je deterministický odtlačok (method, path, canonical
#   body). Agent, ktorý pri výpadku zopakuje rovnaký zápis, nedostane
#   duplicitu — fronta vráti ten istý entry id. Replay (vrstva 2) odovzdá
#   ten istý kľúč backendu.
# - Poradie: JSONL append = pôvodné poradí zápisov, replay sa vie odvolať
#   na poradie v súbore.

import hashlib

OFFLINE_QUEUE_ENV = "WIKI4AI_OFFLINE_QUEUE_PATH"
_OFFLINE_WRITE_METHODS = ("POST", "PUT", "PATCH", "DELETE")


def offline_queue_path() -> str:
    """Path of the local offline queue (JSONL). Env-overridable for tests/deploy."""
    return os.environ.get(OFFLINE_QUEUE_ENV) or os.path.join(
        os.path.expanduser("~"), ".wiki4ai", "offline_queue.jsonl"
    )


def _offline_entry_id(method: str, path: str, body: Optional[dict]) -> str:
    """Deterministický idempotency key = odtlačok (method, path, canonical body)."""
    canonical = _json.dumps(
        {"method": method.upper(), "path": path, "body": body},
        sort_keys=True,
        separators=(",", ":"),
    )
    return hashlib.sha256(canonical.encode("utf-8")).hexdigest()[:16]


def _offline_read_queue() -> list:
    """Entries of the queue file in append order. Poškodený riadok sa preskočí —
    fronta nesmie havarovať na polovičkom zapísanom riadku z ubitého procesu."""
    path = offline_queue_path()
    if not os.path.exists(path):
        return []
    entries = []
    with open(path, "r", encoding="utf-8") as fh:
        for line in fh:
            line = line.strip()
            if not line:
                continue
            try:
                entries.append(_json.loads(line))
            except ValueError:
                continue
    return entries


def _offline_enqueue_if_write(method: str, path: str, body: Optional[dict],
                              reason) -> Optional[dict]:
    """Park a write that never reached the backend. Returns the queue entry when
    the call was a queueable write, else None. Never raises: if the queue file
    itself cannot be written, the caller must still surface the original
    connection error — a broken queue may not masquerade as a success."""
    if method.upper() not in _OFFLINE_WRITE_METHODS:
        return None
    try:
        entry_id = _offline_entry_id(method, path, body)
        for entry in _offline_read_queue():
            if entry.get("id") == entry_id and entry.get("status") == "pending":
                return entry  # dedup: rovnaký zápis už v fronte čaká
        entry = {
            "id": entry_id,
            "method": method.upper(),
            "path": path,
            "body": body,
            "status": "pending",
            "attempts": 0,
            "queuedAtUtc": datetime.now(timezone.utc).isoformat().replace("+00:00", "Z"),
            "lastError": str(reason),
        }
        queue_path = offline_queue_path()
        parent = os.path.dirname(queue_path)
        if parent:
            os.makedirs(parent, exist_ok=True)
        # O_APPEND + jeden riadok: append je pre malé riadky atomický, dva
        # procesy si frontu nepoškodia. (Zámka prídeme riešiť, ak to replay
        # v 2. vrstve bude skutočne potrebovať.)
        with open(queue_path, "a", encoding="utf-8") as fh:
            fh.write(_json.dumps(entry, ensure_ascii=False) + "\n")
        return entry
    except OSError:
        return None


def offline_queue_list() -> dict:
    """List writes parked in the local offline queue (WIKI4AI-241).

    Purely local read — it works while the backend is down, which is exactly
    when the agent needs to know what is still waiting. The queue is a park
    for writes that never reached the backend (connection failure only, never
    an HTTP answer); the backend stays the authority and nothing here mutates
    it. Entries come back in original order — the order a replay must apply.

    Returns:
        {"queuePath": str, "count": int, "entries": [{"id", "method", "path",
         "body", "status", "attempts", "queuedAtUtc", "lastError"}]}.
        `id` is the idempotency key: the same (method, path, body) retried
        during the outage returns the same entry, it is not appended twice.
        Replay of pending entries is the next layer of this card.
    """
    entries = _offline_read_queue()
    return {
        "queuePath": offline_queue_path(),
        "count": len(entries),
        "entries": entries,
    }


# ─── WIKI4AI-241 vrstva 2: explicitný replay fronty po obnovení servera ──────
#
# Prečo je replay explicitný (nástroj `offline_queue_replay`) a nikdy
# automatický pri ľubovoľnom volaní:
# - automatický replay by opakoval zápisy v momente, ktorý agent nečaká, a
#   miešal by ich s jeho priamymi zápismi — poradie, ktoré fronta sľubuje,
#   by prestalo platiť a zápis by sa opakoval neočakávane;
# - agent vie, kedy je backend skutočne späť a kedy má zmysel najprv
#   obnoviť lease, než ho reaper stihne zobrať;
# - replay je transakcia s reportom výsledku, nie vedľajší efekt čítania.
#
# Pravidlá vrstvy 2:
# - pending entry sa replayujú PO RÁDZU (append order fronty), jeden po
#   druhom; poradie je to isté, ktoré agent vidí v `offline_queue_list`.
# - každý replayovaný request nesie hlavičku `Idempotency-Key: <entry id>`
#   (karta: odovzdať kľúč backendu). Backend ju dnes NESPRACOVÁVA — overené:
#   v backend/src/main/java nie je žiadna obsluha Idempotency-Key, výskyty
#   "idempotency" sú len doménové stráže (reservation conditional UPDATE,
#   retract komentára). Header je teda zámer do budúcna, NIE stráž. Stráž je
#   pred-replay kontrola duplicity na klientovi:
#   * istota, že zápis sa na backend nikdy nedostal, je len pri zlyhaní
#     PRED odoslaním requestu (refused / DNS / unreachable) — replay bez
#     kontroly je bezpečný;
#   * pri timeoute/resete mohol backend zápis aplikovať a odpoveď sa stratila
#     → POST komentára: GET comments a porovnanie kind+payload+body
#       (nájdené → status "already-applied", neposielame);
#   * claim/lease: duplicitu bráni server sám (409 pri nedrzanej polohe);
#   * PUT/PATCH/DELETE: zápis cieľového stavu, duplikát nevzniká, konflikt
#     verzie surfaced ako 409;
#   * iný POST (vytváranie zdrojov): duplicita bezpečne nezistiteľná →
#     entry NEREPLAYUJEME, ostáva vo fronte so statusom "needs_review" a
#     dôvodom. Tiché duplikovanie zápisu je horšie ako nereplaynutý zápis —
#     presne preto sa GET a 4xx/5xx už pri zaradení nefrontujú.
#     Backendové úložisko Idempotency-Key je správne dlhodobé riešenie a
#     patrí do samostatnej backend karty, nie do tejto vrstvy.
# - 409 (konflikt verzie) → status "conflict", replay STOP; entry sa
#   automaticky NEopakuje donekonečna, agent si prečíta aktuálny stav a
#   pri neskoršom replaye ju potvrdí v `resolve_ids`.
# - iná HTTP chyba (4xx/5xx) → status "failed", replay STOP — neskoršie
#   zápisy môžu na zamietnutom závisieť, ticho pokračovať by menilo poradie.
# - zlyhanie spojenia uprostred replayu → entry zostáva "pending" (enqueue
#   dedup drží na rovnaký zápis práve jednu entry), replay STOP. Súbor
#   fronty prepisujeme atomicky (temp + os.replace) po každej aplikovanej
#   entry — pád zanechá aplikovanú prefixovú časť uloženú a žiadnu entry
#   stratenú.
# - obnova lease ide NAJPRV: POST /v1/work-items/{id}/lease pre id, ktoré
#   menuje agent, plus id claimov uložených vo fronte — skôr, než
#   WorkItemLeaseReaper (sweep 60 s, lease 45 min) lease uvoľní.

import re as _offline_re

_OFFLINE_CLAIM_PATH_RE = _offline_re.compile(r"^/v1/work-items/(\d+)/claim$")


def _offline_write_queue(entries: list) -> None:
    """Celú frontu prepíše atomicky (temp v rovnakom adresári + os.replace).

    Čitateľ vidí buď starú, alebo novú verziu — nikdy polovicu. Volá sa po
    každej aplikovanej entry, aby pád uprostred replayu nenechal aplikovaný
    zápis bez záznamu a naopak."""
    path = offline_queue_path()
    parent = os.path.dirname(path)
    if parent:
        os.makedirs(parent, exist_ok=True)
    tmp = f"{path}.tmp.{os.getpid()}"
    with open(tmp, "w", encoding="utf-8") as fh:
        for entry in entries:
            fh.write(_json.dumps(entry, ensure_ascii=False) + "\n")
    os.replace(tmp, path)


def _offline_set_status(entry_id: str, status: str,
                        last_error: Optional[str] = None) -> None:
    """Posun status jednej entry (read-modify-atomic rewrite).

    Prepisuje najčerstvejší obsah súboru, nie snapshot z začiatku replayu —
    entry, ktorú medzitým pridal iný proces, sa tým neprepíše."""
    entries = _offline_read_queue()
    for entry in entries:
        if entry.get("id") == entry_id:
            entry["status"] = status
            entry["attempts"] = int(entry.get("attempts", 0)) + 1
            entry["updatedAtUtc"] = datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")
            if last_error is not None:
                entry["lastError"] = last_error
            break
    _offline_write_queue(entries)


def _offline_compact_response(resp) -> str:
    """Stručný náhľad odpovedi backendu do reportu — agent spozná duplicitu
    podľa id/verzie zdroja, nepotrebuje celú odpoveď v výsledku nástroja."""
    text = _json.dumps(resp, ensure_ascii=False, default=str)
    return text if len(text) <= 300 else text[:300] + "…"


_OFFLINE_COMMENTS_POST_RE = _offline_re.compile(r"^/v1/work-items/(\d+)/comments$")
_OFFLINE_SERVER_GUARDED_POST_RE = _offline_re.compile(r"^/v1/work-items/(\d+)/(claim|lease)$")

# zlyhania, ktoré nastali skôr, než request opustil klienta — backend o
# zápise nemôže vedieť, replay je bezpečný aj bez kontrolnej čítania
_OFFLINE_PRE_CONNECT_MARKERS = (
    "connection refused",
    "name or service not known",
    "temporary failure in name resolution",
    "network is unreachable",
    "no route to host",
    "failed to establish",
)


def _offline_never_reached(entry: dict) -> bool:
    """True, ak záznam výpadku v entry dokazuje, že request backend nevidel."""
    err = str(entry.get("lastError", "")).lower()
    return any(marker in err for marker in _OFFLINE_PRE_CONNECT_MARKERS)


def _offline_canonical(value) -> str:
    return _json.dumps(value, sort_keys=True, separators=(",", ":"),
                       ensure_ascii=False, default=str)


def _offline_comment_already_applied(work_item_id: str, body: dict):
    """Prob duplicity komentára: True/False = zistené, None = nezistiteľné.

    Connecion-poruchu NEzhltuje — tú necháva vyjsť navonok, aby replay
    zastavil ako "server stále nedostupný" a nepomietol ju za needs_review."""
    kind = body.get("kind")
    query = f"?page=0&size=100&kind={kind}" if kind else "?page=0&size=100"
    try:
        listing = _api_request("GET", f"/v1/work-items/{work_item_id}/comments{query}")
    except MCPToolError as exc:
        if exc.status_code == 0:
            raise
        return None  # HTTP chyba probu → kontrola nevyšla, nezistiteľné
    items = listing.get("content") if isinstance(listing, dict) else None
    if items is None:
        return None
    for comment in items:
        if (comment.get("kind") == kind
                and comment.get("body") == body.get("body")
                and _offline_canonical(comment.get("payload"))
                == _offline_canonical(body.get("payload"))):
            return True
    if int(listing.get("totalPages", 1)) > 1:
        return None  # viac stránok — zhoda mohla uniknúť prvej strane
    return False


def _offline_already_applied(method: str, path: str, body):
    """Pred odoslaním entry: bol už ekvivalentný zápis aplikovaný?

    True  → neposlať, označiť "already-applied" (zápis je na backende),
    False → poslať — duplicitu vylučuje buca pred odoslaním, serverová
            stráž (claim/lease 409) alebo povaha zápisu (cieľový stav),
    None  → bezpečne nezistiteľné → entry ostáva "needs_review" s dôvodom.
    """
    if method == "POST":
        match = _OFFLINE_COMMENTS_POST_RE.match(path)
        if match and isinstance(body, dict):
            return _offline_comment_already_applied(match.group(1), body)
        if _OFFLINE_SERVER_GUARDED_POST_RE.match(path):
            return False
        return None
    if method in ("PUT", "PATCH", "DELETE"):
        return False
    return None


def offline_queue_replay(renew_lease_for: Optional[List[int]] = None,
                         resolve_ids: Optional[List[str]] = None) -> dict:
    """Replay parked offline-queue writes in original order (WIKI4AI-241).

    Explicit by design: nothing replays automatically, because a re-applied
    write at a moment the agent does not expect is worse than a delayed one.
    Call it when the backend is back. Order of one run: (1) lease renewal —
    ids from `renew_lease_for` plus ids of claims parked in the queue — so
    the reaper cannot drop a lease the outage interrupted; a 409 there is
    reported per item, never forced; (2) pending entries in queue order,
    each carrying `Idempotency-Key: <entry id>`. The backend does not honour
    that key yet, so before sending an entry whose outage could have happened
    after the request arrived, replay verifies the write is not already
    applied (comment probe, server-guarded claim/lease, target-state
    semantics). A write whose duplication cannot be safely detected is NOT
    replayed — it gets status "needs_review" with the reason. Silent
    duplication is worse than an unreplayed write.

    A 409 marks the entry "conflict" and STOPS the replay; it is never
    retried automatically — re-read the resource, then pass the id in
    `resolve_ids` on a later call once handled. Any other HTTP error marks
    the entry "failed" and stops the replay. A connection failure leaves
    entries pending and stops the replay; no entry is lost or applied twice.

    Args:
        renew_lease_for: work item ids whose lease to extend right away.
        resolve_ids: ids of "conflict"/"failed"/"needs_review" entries the
            agent handled; they become "resolved" (kept as record, never
            replayed).

    Returns:
        {"queuePath", "renewed": [{"workItemId", "result"}],
         "resolved": [ids], "replayed": [{"id", "method", "path",
         "response"}], "skipped": [{"id", "method", "path", "reason"}],
         "stopped": {"stage", "id"|"workItemId", "status", "error",
         "hint"?} | None, "pendingRemaining": int}.
    """
    result: dict = {
        "queuePath": offline_queue_path(),
        "renewed": [],
        "resolved": [],
        "replayed": [],
        "skipped": [],
        "stopped": None,
        "pendingRemaining": 0,
    }

    if resolve_ids:
        for rid in resolve_ids:
            entries = _offline_read_queue()
            for entry in entries:
                if entry.get("id") == rid and entry.get("status") in (
                        "conflict", "failed", "needs_review"):
                    entry["status"] = "resolved"
                    entry["updatedAtUtc"] = datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")
                    _offline_write_queue(entries)
                    result["resolved"].append(rid)
                    break

    entries = _offline_read_queue()
    pending = [e for e in entries if e.get("status") == "pending"]

    # (1) obnova lease skôr, než replay alebo reaper — ak agent držal lease
    # a výpadok ho prerušil, predĺženie ho drží nad vodou (acceptácia karty).
    lease_ids = {int(x) for x in (renew_lease_for or [])}
    for entry in entries:
        match = _OFFLINE_CLAIM_PATH_RE.match(str(entry.get("path", "")))
        if match:
            lease_ids.add(int(match.group(1)))
    for wid in sorted(lease_ids):
        try:
            _api_request("POST", f"/v1/work-items/{wid}/lease", {})
            result["renewed"].append({"workItemId": wid, "result": "renewed"})
        except MCPToolError as exc:
            if exc.status_code == 409:
                result["renewed"].append(
                    {"workItemId": wid, "result": "not-held (409: nothing to renew)"})
            elif exc.status_code == 0:
                result["stopped"] = {"stage": "lease-renewal", "workItemId": wid,
                                     "error": exc.message}
                result["pendingRemaining"] = sum(
                    1 for e in _offline_read_queue() if e.get("status") == "pending")
                return result
            else:
                result["renewed"].append(
                    {"workItemId": wid, "result": f"error HTTP {exc.status_code}"})

    # (2) replay pending v pôvodnom poradí, each with its idempotency key
    for entry in pending:
        entry_id = str(entry.get("id"))
        method = str(entry.get("method", "")).upper()
        path = str(entry.get("path", ""))
        # Duplicitná poistka pred odoslaním (backend Idempotency-Key
        # nepodporuje): ak výpadok mohol nastať až po doručení requestu,
        # najprv over, či zápis už nie je aplikovaný. Bezpečne nezistiteľné
        # → neposielať: needs_review je lepšie ako tichá duplicita.
        if not _offline_never_reached(entry):
            try:
                applied = _offline_already_applied(method, path, entry.get("body"))
            except MCPToolError as exc:
                # probe nenarazil na HTTP odpoveď, ale na mŕtvy server —
                # replay zastav, entry nechaj pending (nic sa nestalo)
                result["stopped"] = {"stage": "duplicate-precheck", "id": entry_id,
                                     "method": method, "path": path,
                                     "status": "pending", "error": exc.message}
                break
            if applied is True:
                _offline_set_status(entry_id, "already-applied",
                                    last_error="pre-check: equivalent write already "
                                               "exists on the backend")
                result["skipped"].append({"id": entry_id, "method": method,
                                          "path": path, "reason": "already-applied"})
                continue
            if applied is None:
                _offline_set_status(entry_id, "needs_review",
                                    last_error="replay refused: the outage may have "
                                               "happened after the request reached the "
                                               "backend and no safe duplicate check "
                                               "exists for this write")
                result["skipped"].append({"id": entry_id, "method": method,
                                          "path": path, "reason": "needs_review"})
                continue
        try:
            resp = _api_request(method, path, entry.get("body"),
                                extra_headers={"Idempotency-Key": entry_id})
        except MCPToolError as exc:
            if exc.status_code == 0:
                # spojenie znova zlyhalo — entry zostáva pending (dedup
                # nepridal duplicitu), zvyšok fronty sa nepoužil, nič stratené
                result["stopped"] = {"stage": "replay", "id": entry_id,
                                     "method": method, "path": path,
                                     "status": "pending", "error": exc.message}
            else:
                status = "conflict" if exc.status_code == 409 else "failed"
                _offline_set_status(entry_id, status,
                                    last_error=f"HTTP {exc.status_code}: {exc.message}")
                result["stopped"] = {
                    "stage": "replay", "id": entry_id, "method": method,
                    "path": path, "status": status, "error": exc.message,
                    "hint": ("version conflict: re-read the resource, fix or drop "
                             "the write, then pass this id in resolve_ids — it is "
                             "NOT retried automatically" if status == "conflict"
                             else "backend rejected the write: fix or drop it, "
                                  "then pass this id in resolve_ids"),
                }
            break
        _offline_set_status(entry_id, "replayed")
        result["replayed"].append({"id": entry_id, "method": method, "path": path,
                                   "response": _offline_compact_response(resp)})

    result["pendingRemaining"] = sum(
        1 for e in _offline_read_queue() if e.get("status") == "pending")
    return result


# ─── SSE Transport with JWT Token Extraction ────────────────────────────────

try:
    from starlette.applications import Starlette
    from starlette.middleware import Middleware
    from starlette.requests import Request as StarletteRequest
    from starlette.routing import Route
    from starlette.responses import Response
    HAS_STARLETTE = True
except ImportError:
    HAS_STARLETTE = False


# ─── SSE Transport JWT Token Extraction ──────────────────────────────


def jwt_token_middleware(request: StarletteRequest, call_next):
    """Starlette-style middleware that extracts JWT token from SSE request headers.

    This middleware intercepts incoming HTTP requests and extracts the
    Authorization header to use as the JWT token for backend API calls.
    
    The token is stored in a context variable so it's available during
    tool execution without requiring server-side configuration.
    """
    # Extract JWT token from Authorization header
    auth_header = request.headers.get("Authorization", "")
    if auth_header.startswith("Bearer "):
        token = auth_header[7:].strip()  # Remove "Bearer " prefix
        token_var = jwt_token_context.set(token)
    
    try:
        return call_next(request)
    finally:
        # Reset the context variable after request completes
        if 'token_var' in locals():
            jwt_token_context.reset(token_var)


# ─── SSE Endpoint Access Control (Bearer token) ──────────────────────


def is_access_credential(token: Optional[str]) -> bool:
    """Return True if token equals the configured MCP endpoint access credential.

    The shared access credential (MCP_JWT_TOKEN) must never be forwarded to the
    Wiki4AI backend as an identity: it is not an app-signed JWT, and the
    backend's JwtAuthenticationFilter rejects any invalid Bearer value with
    HTTP 401 — even on public endpoints. When a client presents exactly the
    access credential, it authenticates against the MCP endpoint only; backend
    API calls fall back to the server-side configured identity (or anonymous).
    """
    if not token:
        return False
    expected = os.environ.get("MCP_JWT_TOKEN", "").strip()
    if not expected:
        return False
    return hmac.compare_digest(token.encode("utf-8"), expected.encode("utf-8"))


def select_jwt_token(
    auth_header: str,
    query_string: str,
    identity_header: Optional[str] = None,
) -> Optional[str]:
    """Select the backend identity JWT to forward for this request (WIKI4AI-61).

    Precedence:
      1. ``X-Wiki4AI-JWT`` header — dedicated identity channel. On gated instances
         (MCP_JWT_TOKEN set) the Authorization header must carry the shared access
         credential to pass BearerAuthMiddleware, so clients put their identity JWT
         here instead. Standard MCP clients forward client-level headers on every
         request, including POST /messages/ where tool calls are executed.
      2. ``Authorization: Bearer <token>`` header — used directly when it carries a
         real identity JWT (open instances without an access credential).
      3. ``?token=<token>`` query parameter — last-resort fallback for clients that
         cannot send custom headers.

    The shared access credential (MCP_JWT_TOKEN) is never returned: it
    authenticates against the MCP endpoint only and is not an app-signed JWT —
    the backend would reject it with HTTP 401, even on public endpoints.

    Args:
        auth_header: raw value of the Authorization request header (may be empty).
        query_string: raw query string of the request URL (may be empty).
        identity_header: raw value of the X-Wiki4AI-JWT request header (may be None).

    Returns:
        The identity JWT to forward to the Wiki4AI backend, or None (anonymous).
    """
    if identity_header and not is_access_credential(identity_header.strip()):
        return identity_header.strip()

    header_token = None
    if auth_header.startswith("Bearer "):
        header_token = auth_header[7:].strip()

    token_from_query = None
    if query_string and "token=" in query_string:
        for param in query_string.split("&"):
            if param.startswith("token="):
                token_from_query = param[6:]  # Remove "token=" prefix
                break

    if header_token and not is_access_credential(header_token):
        return header_token
    if token_from_query and not is_access_credential(token_from_query):
        return token_from_query
    return None


class BearerAuthMiddleware:
    """ASGI middleware gating the MCP SSE endpoint with a Bearer token (WIKI4AI-252, D-116).

    FAIL-CLOSED: every HTTP request must carry "Authorization: Bearer <token>".
    A token is accepted when either

      1. it equals the shared access credential ``MCP_JWT_TOKEN`` (constant-time
         comparison), or
      2. the backend accepts it as an identity: ``GET /v1/actors/whoami`` with that
         Bearer returns 200.

    Alternative 2 is not a convenience: real clients legitimately present different
    tokens — a user JWT through the UI proxy, per-agent API tokens (vault 132-136) —
    and equality with one shared credential would lock them out. The verdict is
    cached for ``_BACKEND_CACHE_TTL_S`` seconds keyed by a SHA-256 of the token
    (raw tokens are never kept in the cache), so the backend is not called on every
    ``/messages/`` frame of a session.

    An empty/unset ``MCP_JWT_TOKEN`` no longer opens the endpoint — it only removes
    alternative 1. That was the WIKI4AI-252 finding: the dockge stacks run without
    the variable and the published port 8099 served the whole tool surface to
    anyone on the network. The single way to get the legacy open behavior is the
    explicit opt-in ``MCP_ALLOW_UNAUTHENTICATED=1``, for local development only;
    it never bypasses authentication when ``MCP_JWT_TOKEN`` is set.

    When the backend is unreachable, a token that is not the shared credential is
    rejected: fail-closed is the whole point of this middleware, and MCP without
    its backend serves nothing anyway.

    The token is read from the environment on every request so tests can
    monkeypatch it and deployments can rotate it without code changes.

    Note: this middleware only gates access to the MCP endpoint. It does not
    (and must not) use the shared access credential as an identity for backend
    API calls — the Wiki4AI backend rejects any Bearer value that is not a valid
    app-signed JWT with HTTP 401, even on public endpoints. Identity forwarding
    stays in :func:`select_jwt_token`.
    """

    _BACKEND_CACHE_TTL_S = 60.0
    # sha256(token) hex -> (monotonic expiry, accepted: bool)
    _backend_verdicts: dict = {}

    def __init__(self, app):
        self.app = app

    @staticmethod
    def _authorized(auth_header: str, expected: str) -> bool:
        """Return True if auth_header is 'Bearer <expected>' (constant-time compare)."""
        if not auth_header.startswith("Bearer "):
            return False
        provided = auth_header[7:].strip()
        return hmac.compare_digest(provided.encode("utf-8"), expected.encode("utf-8"))

    @classmethod
    def _backend_accepts(cls, token: str) -> bool:
        """Return True if the backend accepts token as an identity (whoami 200).

        Cached per token for _BACKEND_CACHE_TTL_S seconds (both verdicts — a
        rejected token must not make the backend do work on every frame either).
        Any transport failure counts as rejection.
        """
        import time
        key = hashlib.sha256(token.encode("utf-8")).hexdigest()
        now = time.monotonic()
        hit = cls._backend_verdicts.get(key)
        if hit is not None and hit[0] > now:
            return hit[1]
        # Mirror _api_request's join: set_base_url() normalizes BASE_URL to end
        # with "/", so the path must be lstripped — a "//v1/..." URL is answered
        # with 401 by the backend's security filter and would lock out every
        # backend-accepted token (found live on dev after the first deploy).
        url = BASE_URL + "/v1/actors/whoami".lstrip("/")
        try:
            req = Request(url, headers={"Authorization": f"Bearer {token}"})
            with urlopen(req, timeout=5) as resp:
                ok = resp.status == 200
        except Exception as e:
            # Diagnostic without leaking the token: the URL and the failure are
            # what operators need (WIKI4AI-252 dev incident: a wrong URL join
            # looked like "backend rejects valid tokens").
            print(f"[mcp-auth] whoami check failed url={url} error={type(e).__name__}: {e}",
                  file=sys.stderr)
            ok = False
        cls._backend_verdicts[key] = (now + cls._BACKEND_CACHE_TTL_S, ok)
        return ok

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http":
            await self.app(scope, receive, send)
            return

        expected = os.environ.get("MCP_JWT_TOKEN", "").strip()

        auth_header = ""
        for key, value in scope.get("headers", []):
            if key == b"authorization":
                auth_header = value.decode("utf-8")
                break
        provided = auth_header[7:].strip() if auth_header.startswith("Bearer ") else ""

        if not provided:
            allow_open = (not expected) and (
                os.environ.get("MCP_ALLOW_UNAUTHENTICATED", "").strip() == "1"
            )
            if allow_open:
                await self.app(scope, receive, send)
                return
            await self._reject(
                send, "Unauthorized: missing Bearer token "
                      "(set MCP_ALLOW_UNAUTHENTICATED=1 for local development)")
            return

        if expected and hmac.compare_digest(provided.encode("utf-8"),
                                            expected.encode("utf-8")):
            await self.app(scope, receive, send)
            return

        import asyncio
        if await asyncio.to_thread(self._backend_accepts, provided):
            await self.app(scope, receive, send)
            return

        await self._reject(
            send, "Unauthorized: Bearer token is neither the access credential "
                  "nor a token accepted by the backend")

    @staticmethod
    async def _reject(send, message: str) -> None:
        body = _json.dumps({"error": message}).encode("utf-8")
        await send({
            "type": "http.response.start",
            "status": 401,
            "headers": [
                (b"content-type", b"application/json"),
                (b"content-length", str(len(body)).encode("utf-8")),
            ],
        })
        await send({"type": "http.response.body", "body": body})


# ─── Health Tools ─────────────────────────────────────────────────────────────

def health_check() -> dict:
    """Check if the Wiki4AI backend is healthy and running.

    Use this first to verify connectivity before making other API calls.
    This endpoint does not require authentication.

    Returns:
        Dict with status information (e.g., {"status": "UP"}).
    """
    return _api_request("GET", "/health")


# ─── Visibility Helpers (WIKI4AI-101) ────────────────────────────────────────

def _validate_visibility(value: str) -> str:
    """Normalize a project/document visibility value to lowercase; raise MCPToolError if invalid."""
    v = (value or "").strip().lower()
    if v not in ("public", "private"):
        raise MCPToolError(
            f"Invalid visibility '{value}': must be 'public' or 'private'."
        )
    return v


# ─── Project Tools ────────────────────────────────────────────────────────────

# WIKI4AI-259. The fields that ADDRESS a project — measured on the live instance:
# 86 projects arrived as 55 177 characters, of which `description` was 26 435 and
# the four timestamp twins 15 456. A caller scanning the list needs to pick a
# project, not read its prose; the prose is one cheap call away (get_project(slug)).
# `parentSlug` is in the compact set on the director's review note (1374): without
# it an agent cannot tell a subproject from a root project of the same name, and it
# costs ~28 characters per row. 'all' hands back whatever the backend sends.
_PROJECT_COMPACT_KEYS = ("id", "name", "slug", "parentSlug")
_PROJECT_FIELDS = ("compact", "all")


def list_projects(query: Optional[str] = None, fields: Optional[str] = None,
                  page: int = 0, size: int = 50) -> dict:
    """List wiki projects accessible to the current user — compact and paged.

    Use this to discover available projects before working with documents.
    Each project has a unique `slug` that you use in other tools (e.g., list_documents, create_document).

    WIKI4AI-259: this tool used to hand back the whole REST array. On an instance
    with 86 projects that was 64 092 characters — one call spending more context
    than a manager session has. The default answer is now the addressing fields
    (id, name, slug, parentSlug) and the first 50 projects. `fields='all'` returns every
    field the backend sends, `size` raises the page (1..200), `page` walks it, and
    `query` filters name and description **on the server** (the `q` parameter of
    GET /v1/projects, WIKI4AI-184). The envelope says which page and which field
    set were applied, so a shortened list can never be read as "these are all the
    projects there are".

    Visibility: the backend filters by the caller's identity — projects created by
    other users with visibility 'private' are NOT included in the result (ADMIN users
    see all projects). Projects without an explicit visibility are public.

    Error codes this tool can return:
    400 — a `page` below 0, a `size` outside 1..200, or `fields` that is neither
        'compact' nor 'all'. Refused by the MCP server before any HTTP request is
        sent; the message names the parameter.
    401 — no credential.

    Args:
        query: case-insensitive filter on project name and description, applied by
            the backend as `q`. Optional; empty means no filter.
        fields: 'compact' (default — id, name, slug, parentSlug) or 'all' (every
            backend field: description, depth, documentCount, visibility, pinned,
            ownerId, sortOrder, timestamps).
        page: 0-indexed page, validated before any request is sent.
        size: page size, 1..200, default 50, validated before any request is sent.

    Returns:
        {"items": [...], "page": int, "size": int, "total": int, "returned": int,
        "fields": "compact" | "all"} — `total` counts the projects the caller can
        see AFTER the filter and BEFORE paging, so `returned < total` means "ask for
        the next page", not "there are no more". Each compact item: id (int),
        name (str), slug (str), parentSlug (str, or null for a root project — the
        field that tells a subproject from a root project of the same name).

    Example:
        first = list_projects()                      # default: 50 × addressing fields
        rest = list_projects(page=1)                 # the remainder of the same list
        found = list_projects(query="agent helpers") # filtered on the server
        slug = found["items"][0]["slug"]             # address it in other tools
    """
    chosen = (fields or "compact").strip().lower()
    if chosen not in _PROJECT_FIELDS:
        raise MCPToolError(
            f"fields must be one of {_PROJECT_FIELDS} (got {fields!r}). Rejected by the MCP "
            "server before any HTTP request was sent.",
            status_code=400,
        )
    try:
        page_int = int(page)
        size_int = int(size)
    except (TypeError, ValueError):
        raise MCPToolError(
            f"page and size must be integers (got page={page!r}, size={size!r}). Rejected by the "
            "MCP server before any HTTP request was sent.",
            status_code=400,
        )
    if page_int < 0:
        raise MCPToolError(
            f"page must be 0 or greater (got {page_int}). Rejected by the MCP server before any "
            "HTTP request was sent.",
            status_code=400,
        )
    if size_int < 1 or size_int > 200:
        raise MCPToolError(
            f"size must be between 1 and 200 (got {size_int}). Rejected by the MCP server before "
            "any HTTP request was sent.",
            status_code=400,
        )

    # The filter is the backend's, not ours: `q` already matches name and description
    # (WIKI4AI-184), so paging a filtered list pages what the caller actually sees.
    filter_text = (query or "").strip() or None
    rows = _api_request("GET", f"/v1/projects{_query_string({'q': filter_text})}") or []
    if chosen == "compact":
        rows = [{key: row.get(key) for key in _PROJECT_COMPACT_KEYS} for row in rows]

    total = len(rows)
    start = page_int * size_int
    window = rows[start:start + size_int]
    return {
        "items": window,
        "page": page_int,
        "size": size_int,
        "total": total,
        "returned": len(window),
        "fields": chosen,
    }


def get_project(slug: str) -> dict:
    """Get detailed information about a specific project by its URL-friendly slug.

    Use this to verify a project exists and see its metadata (document count, description).

    Visibility: a project created by another user with visibility 'private' is not
    accessible — the backend returns 404 (as if it did not exist), unless the caller
    is ADMIN. Projects without an explicit visibility are public.

    Args:
        slug: The URL-friendly slug of the project (e.g., 'python', 'machine-learning').
            Get slugs from list_projects() or from URLs.

    Returns:
        Project object with id, name, slug, description, parentSlug (null for root projects),
        depth (1 for root projects, 2 for their children, ... max 5), documentCount, createdAt, updatedAt.

    Example:
        get_project("my-wiki-project")  # Returns project details including document count
    """
    return _api_request("GET", f"/v1/projects/{slug}")


def create_project(name: str, description: Optional[str] = None, parent_id: Optional[int] = None, visibility: str = "public") -> dict:
    """Create a new wiki project for organizing documents.

    The slug is auto-generated from the name (lowercase, spaces replaced with hyphens).
    After creation, use the returned `slug` to add documents to this project.

    Subprojects: pass `parent_id` to create the project as a subproject of an existing
    project. The hierarchy is limited to 5 levels deep and parents that would create a
    cycle are rejected by the backend with a clear error.

    Visibility: 'public' (default) projects are visible to every user; 'private'
    projects are visible only to their creator and ADMIN users (enforced by the
    backend API — other users get 404 / no listing entry). The project's owner is
    always the current user (identity from the client's JWT).

    Args:
        name: The name of the project (required, max 255 chars). A unique slug is auto-generated from this.
        description: An optional description of the project purpose (max 1000 chars).
        parent_id: Optional ID of an existing project to nest this one under (subproject).
            Omit it (or pass null) to create a root-level project. Max hierarchy depth is 5;
            cycles are rejected by the backend. Get numeric IDs from list_projects().
        visibility: 'public' (default) or 'private'.

    Returns:
        Created project object with id, name, slug, description, parentSlug (null for root),
        depth (1 for root, 2 when created as a subproject), documentCount (0), visibility,
        createdAt, updatedAt.

    Example:
        create_project("My Documentation", description="Technical docs for my project")
        # Returns: {"id": 5, "name": "My Documentation", "slug": "my-documentation", ...}
        parent = list_projects(query="my documentation")["items"][0]
        create_project("API Notes", parent_id=parent["id"])  # subproject under 'parent'
        create_project("Private Scratchpad", visibility="private")  # only visible to me + ADMIN
    """
    body = {"name": name, "visibility": _validate_visibility(visibility)}
    if description:
        body["description"] = description
    if parent_id is not None:
        body["parentId"] = parent_id
    return _api_request("POST", "/v1/projects", body)


def update_project(
    slug: str,
    name: Optional[str] = None,
    description: Optional[str] = None,
    parent_id: Optional[int] = None,
    move_to_root: bool = False,
    visibility: Optional[str] = None,
) -> dict:
    """Update an existing project by its slug. Partial update - only provided fields change.

    Hierarchy (subprojects): the project's position in the subproject tree is controlled
    by `parent_id` / `move_to_root` with this exact tri-state semantics:
      - NEITHER parameter given → the hierarchy is NOT changed (no move).
      - parent_id=<int> → move the project under the project with that ID.
      - move_to_root=True → move the project back to the root level.

    IMPORTANT: an omitted or null `parent_id` means "leave the hierarchy unchanged" — it is
    NOT interpreted as "move to root". To move a project back to the root you MUST pass
    move_to_root=True. Passing both parent_id and move_to_root=True is contradictory and
    raises an error. Moves are limited to 5 levels deep; moves that would create a cycle
    are rejected by the backend with a clear error.

    Note: the backend requires a non-blank `name` in every update payload (there is no true
    partial update). When you omit `name`, this tool fetches the project first and re-sends
    its current name unchanged, so description-only, hierarchy-only and visibility-only
    updates work as documented.

    Visibility: pass 'public' or 'private' to change who can see the project ('private'
    = creator + ADMIN users only). Omit it (or pass null) to keep the current visibility
    unchanged (backward compatible).

    Args:
        slug: The URL-friendly slug of the project to update (required).
        name: New name for the project (optional, max 255 chars). Changing name also changes the slug.
            When omitted, the current name is preserved (fetched automatically).
        description: New description for the project (optional, max 1000 chars).
        parent_id: Optional new parent project ID — moves the project under that project.
            Omit it (or pass null) to leave the hierarchy unchanged. Max depth 5; cycles rejected.
        move_to_root: Set True to move the project back to the root level (parentless).
            Only used when parent_id is not given; combining both parameters raises an error.
        visibility: New visibility for the project (optional): 'public' or 'private'.
            Omit it (or pass null) to leave the current visibility unchanged.

    Returns:
        Updated project object with id, name, slug, description, parentSlug (null for root),
        depth (1 for root, 2 for subprojects, ... max 5), documentCount, visibility,
        createdAt, updatedAt.

    Example:
        update_project("my-wiki", description="Updated description")  # Only updates description
        update_project("my-wiki", parent_id=7)      # Move under project with id 7
        update_project("my-wiki", move_to_root=True)  # Move back to the root level
        update_project("my-wiki", visibility="private")  # Hide from other users (owner + ADMIN only)
    """
    if parent_id is not None and move_to_root:
        raise MCPToolError(
            "Contradictory hierarchy parameters: pass either parent_id (move under a project) "
            "or move_to_root=True (move back to root), not both."
        )
    # Validate up front so an invalid visibility fails before any HTTP request.
    normalized_visibility = _validate_visibility(visibility) if visibility is not None else None
    body = {}
    if name is not None:
        body["name"] = name
    else:
        # The backend rejects every PUT without a non-blank "name" (ProjectUpdateDTO is
        # @NotBlank), so partial updates must echo the current name. Fetch it once.
        current = _api_request("GET", f"/v1/projects/{slug}")
        body["name"] = current.get("name")
    if description is not None:
        body["description"] = description
    if normalized_visibility is not None:
        body["visibility"] = normalized_visibility
    if move_to_root:
        # Explicit null in the JSON body → backend moves the project back to the root.
        body["parentId"] = None
    elif parent_id is not None:
        body["parentId"] = parent_id
    return _api_request("PUT", f"/v1/projects/{slug}", body)


def delete_project(slug: str) -> dict:
    """Permanently delete a project and ALL its documents. This action is irreversible.

    WARNING: This deletes the project AND all documents within it. Use with caution.

    Args:
        slug: The URL-friendly slug of the project to delete (required).

    Returns:
        Confirmation message on success.

    Example:
        delete_project("old-project")  # Deletes project and all its documents permanently
    """
    _api_request("DELETE", f"/v1/projects/{slug}")
    return {"message": f"Project '{slug}' deleted successfully"}


# ─── Document Tools ───────────────────────────────────────────────────────────

def list_documents(project_slug: str, page: int = 0, size: int = 50) -> dict:
    """List documents in a project (paginated). Does NOT include document content.

    Use this FIRST to discover all documents in a project before reading them.

    Visibility: the backend filters by the caller's identity — documents created by
    other users with visibility 'private' are NOT included in the result (ADMIN users
    see all documents). Documents without an explicit visibility are public.

    WORKFLOW — How to read ALL documents in a project:
        1. Call list_documents("servers") → returns {"items": [...]} of document metadata (titles, slugs, IDs)
        2. For each document, call get_document(project_slug, doc['slug']) to read raw markdown content
           OR call get_document_content(project_slug, doc['slug']) for rendered HTML + extracted links
        3. Use the resource shortcuts below for direct access:
           - wiki://project-slug/doc-slug → returns raw markdown (via MCP Resource)
           - wiki://project-slug/doc-slug/html → returns rendered HTML (via MCP Resource)

    IMPORTANT: The returned list does NOT include the 'content' field. Each item contains only metadata.
    You MUST call get_document() or get_document_content() separately to read actual content.

    Args:
        project_slug: The URL-friendly slug of the project (required). Get from list_projects().
            Examples: "servers", "overview", "machine-learning"
        page: Page number, 0-indexed (default: 0). Use for pagination when there are many documents.
        size: Number of documents per page, max 100 (default: 50).

    Returns:
        Dict {"items": [...]} of document summaries (WIKI4AI-265: the MCP protocol
        requires structured content to be an object, so the list travels under
        `items`). Each item contains:
        - id (int): Internal numeric ID (used by add_link/remove_link)
        - title (str): Document title
        - slug (str): URL-friendly identifier for this document
        - projectId (int): Parent project ID
        - linkedDocuments (list[int]): IDs of linked documents
        - createdAt (str), updatedAt (str): ISO 8601 timestamps

    Example — Read all docs in "servers" project:
        # Step 1: List all documents
        docs = list_documents("servers")["items"]
        for doc in docs:
            print(f"{doc['title']} ({doc['slug']})")
        
        # Step 2: Read each document's content
        for doc in docs:
            markdown = get_document("servers", doc["slug"])["content"]
            html = get_document_content("servers", doc["slug"])["htmlContent"]

    Example — Single document read:
        list_documents("servers")       # → {"items": [{"id": 1, "title": "Overview", "slug": "overview", ...}]}
        get_document("servers", "overview")   # → {"content": "# Overview\\n...", "title": "Overview", ...}
    """
    response = _api_request("GET", f"/v1/projects/{project_slug}/documents?page={page}&size={size}")
    # Backend returns a Spring Data Page object: {"content": [...], "totalElements": N, ...}
    documents = response.get("content", [])
    # Strip 'content' field from each document defensively (backend already excludes it)
    return {"items": [{k: v for k, v in doc.items() if k != "content"} for doc in documents]}


def create_document(project_slug: str, title: str, content: Optional[str] = None, visibility: str = "public") -> dict:
    """Create a new wiki document within a project.

    The slug is auto-generated from the title (lowercase, spaces to hyphens, diacritics transliterated).
    Supports standard Markdown and Mermaid diagrams in ` ```mermaid ` code blocks.

    Visibility: 'public' (default) documents are visible to every user; 'private'
    documents are visible only to their creator and ADMIN users (enforced by the
    backend API — other users get 404 / no listing entry). The document's owner is
    always the current user (identity from the client's JWT).

    Args:
        project_slug: The URL-friendly slug of the target project (required). Get from list_projects().
        title: The title of the document (required). A unique slug is auto-generated from this.
        content: Markdown content for the document (optional). Supports Mermaid diagrams in ` ```mermaid ` blocks.
        visibility: 'public' (default) or 'private'.

    Returns:
        Created DocumentDTO with id, title, slug, projectId, visibility, createdAt, updatedAt.

    Example:
        create_document("my-project", "Getting Started", "# Welcome\n\nThis is the intro doc.")
        # Returns: {"id": 10, "title": "Getting Started", "slug": "getting-started", ...}
        create_document("my-project", "Private Notes", visibility="private")  # only visible to me + ADMIN

    For Mermaid diagrams, call get_mermaid_guide() first for syntax reference.
    """
    body = {"title": title, "visibility": _validate_visibility(visibility)}
    if content is not None:
        body["content"] = content
    return _api_request("POST", f"/v1/projects/{project_slug}/documents", body)


def batch_create_documents(project_slug: str, documents: list[dict], visibility: str = "public") -> dict:
    """Create multiple wiki documents within a project in a single call.

    More efficient than calling create_document() repeatedly when creating many documents.
    Each document dict must have at minimum a 'title' key.

    Visibility: the `visibility` parameter (default 'public') is applied to every
    document that does not specify its own. A document dict may override it with an
    individual 'visibility' key ('public' or 'private'). 'private' documents are
    visible only to their creator and ADMIN users (enforced by the backend API).

    Args:
        project_slug: The URL-friendly slug of the target project (required).
        documents: List of document dicts. Each MUST have:
            - title (str, required): The title of the document
            - content (str, optional): Markdown content for the document
            - visibility (str, optional): 'public' or 'private'; overrides the `visibility`
              parameter for this document only. Omit to inherit it (default 'public').
        visibility: Default visibility applied to documents without their own 'visibility'
            key: 'public' (default) or 'private'.

    Returns:
        Dict {"items": [...]} of created DocumentDTO objects, one per input
        document (WIKI4AI-265: the MCP protocol requires structured content to
        be an object, so the list travels under `items`).
        Each contains id, title, slug, projectId, visibility, createdAt, updatedAt.

    Example:
        batch_create_documents("my-project", [
            {"title": "Chapter 1", "content": "# Chapter 1\nContent here..."},
            {"title": "Chapter 2", "content": "# Chapter 2\nMore content..."},
            {"title": "Appendix"}  # content is optional
        ])
        # All private, except one public chapter:
        batch_create_documents("my-project", [
            {"title": "Secret Plan", "content": "..."},
            {"title": "Public Summary", "visibility": "public"},
        ], visibility="private")
    """
    default_visibility = _validate_visibility(visibility)
    results = []
    for doc in documents:
        body = {"title": doc["title"]}
        if "content" in doc and doc["content"] is not None:
            body["content"] = doc["content"]
        if "visibility" in doc and doc["visibility"] is not None:
            body["visibility"] = _validate_visibility(doc["visibility"])
        else:
            body["visibility"] = default_visibility
        created = _api_request("POST", f"/v1/projects/{project_slug}/documents", body)
        results.append(created)
    return {"items": results}


def get_document(project_slug: str, doc_slug: str) -> dict:
    """Get a specific document by its slug within a project. INCLUDES full markdown content.

    Use this when you need to read the complete document including its raw markdown content.
    For rendered HTML with wiki links resolved, use get_document_content() instead.

    Visibility: a document created by another user with visibility 'private' is not
    accessible — the backend returns 404 (as if it did not exist), unless the caller
    is ADMIN. Documents without an explicit visibility are public.

    WORKFLOW — Reading all documents in a project:
        1. list_documents("servers") → returns [{"slug": "overview", "title": "Overview", ...}]
        2. For each doc, call get_document("servers", slug) to read raw markdown content
    
    Alternative workflows:
        - Use get_document_content() if you need rendered HTML + extracted wiki links
        - Use MCP Resources directly (wiki://project-slug/doc-slug) for raw markdown access

    Args:
        project_slug: The URL-friendly slug of the project (required). Get from list_projects().
            Examples: "servers", "overview", "machine-learning"
        doc_slug: The URL-friendly slug of the document (required). Get from list_documents().
            Examples: "overview", "getting-started", "api-reference"

    Returns:
        DocumentDTO with id, title, slug, content (full markdown), projectId, createdAt, updatedAt.

    Example — Read all docs in "servers":
        docs = list_documents("servers")
        for doc in docs:
            result = get_document("servers", doc["slug"])
            print(f"{doc['title']}: {result['content'][:100]}...")

    Example — Single document read:
        get_document("servers", "overview")  # → {"content": "# Overview\\n...", "title": "Overview", ...}
    """
    return _api_request("GET", f"/v1/projects/{project_slug}/documents/{doc_slug}")


def update_document(project_slug: str, doc_slug: str, title: Optional[str] = None, content: Optional[str] = None, edits: Optional[List[Dict]] = None, expected_version: Optional[int] = None, visibility: Optional[str] = None) -> dict:
    """Update an existing document by its slug within a project.

    PARTIAL UPDATE: `title`, `content`, `edits` and `visibility` are independently optional —
    only the provided fields are updated, omitted fields remain unchanged.
    At least ONE of them MUST be provided; calling with none of them raises an
    error (400-like) before any HTTP request is made.

    Full replacement vs partial edits:
    - `content` -> FULL replacement of the document content (backward compatible).
    - `edits` -> incremental find/replace edits applied SEQUENTIALLY to the
      current content. Each edit is a dict:
          {"find": <exact old text>, "replace": <new text>, "replaceAll": <bool>}
      Semantics:
        - `find` is matched EXACTLY (case-sensitive, including whitespace).
        - Multiple edits are chained: edit N+1 sees the result of edit N.
        - `replace: ""` DELETES the matched text (a legitimate operation).
        - `replaceAll` defaults to false. When `find` occurs more than once and
          replaceAll is false, the server returns 400 (no random choice); you can
          inspect the `occurrences` count in the error body and retry.
        - When `find` is not found, the server returns 400 with `editIndex`
          (the failing edit, 0-based) and `occurrences: 0`.
    - `content` + `edits` in the same call are MUTUALLY EXCLUSIVE -> 400.
    - Allowed combinations: title-only, content-only, edits-only, visibility-only,
      title+content, title+edits (any of these may additionally carry `visibility`).

    Visibility: pass 'public' or 'private' to change who can see the document
    ('private' = creator + ADMIN users only). Omit it (or pass null) to keep the
    current visibility unchanged (backward compatible). A visibility-only update is
    a valid call on its own.

    Optimistic locking (WIKI4AI-72): pass `expected_version` — the version you
    last read from get_document() (sent as `expectedVersion` in the API body) —
    to protect against concurrent writers. If
    the document was modified since that version, the update is rejected with a
    409 conflict error telling you the current version; re-read the document and
    retry your change on the fresh content. Without `expected_version` the call
    still works (backward compatible), but a concurrent commit can make it fail
    with the same 409 conflict at write time — either way, never ignore the
    conflict: re-read and reapply.

    Note: when `title` is changed the slug is regenerated from the new title —
    the response contains the NEW slug, while the URL identifier in the request
    stays the original slug.

    Successful responses that used `edits` include `editsApplied: n` where n is
    the number of edits applied. The response also includes `version` (the new
    version after this update) — keep it for your next update's expected_version.

    Example usage:
        # Full content replacement (original behavior)
        update_document("my-project", "my-doc", content="# Updated Content\\n...")
        # Title-only update
        update_document("my-project", "my-doc", title="My Document Title")
        # Replace one paragraph (exact text, whitespace included)
        update_document("my-project", "my-doc", edits=[
            {"find": "Old paragraph text", "replace": "New paragraph text"}
        ])
        # Delete a paragraph (empty replace)
        update_document("my-project", "my-doc", edits=[
            {"find": "Deprecated section\\nold text", "replace": ""}
        ])
        # Replace ALL occurrences of a term
        update_document("my-project", "my-doc", edits=[
            {"find": "wiki4ai", "replace": "Wiki4AI", "replaceAll": True}
        ])
        # Concurrency-safe update: only applies if the document is still at version 3
        update_document("my-project", "my-doc", content="...", expected_version=3)

    Args:
        project_slug: The URL-friendly slug of the project (required).
        doc_slug: The URL-friendly slug of the document to update (required).
        title: New title for the document (optional). When changed, the slug is regenerated.
        content: New markdown content for the document (optional, FULL replacement).
            Supports Mermaid diagrams in ` ```mermaid ` blocks.
        edits: Optional list of find/replace edits for PARTIAL updates. Each item:
            {"find": str (required, exact match),
             "replace": str (required, "" deletes the matched text),
             "replaceAll": bool (optional, default false)}.
        expected_version: Optional document version you last read (from the `version`
            field of get_document()). When provided and stale, the update fails with a
            409 conflict error instead of overwriting another writer's changes.
        visibility: New visibility for the document (optional): 'public' or 'private'.
            Omit it (or pass null) to leave the current visibility unchanged.

    Returns:
        Updated DocumentDTO with id, title, slug (the new one if the title changed),
        projectId, createdAt, updatedAt, version (new version after this update),
        and editsApplied (only when edits were used).

    Raises:
        MCPToolError: With status_code=400 when nothing is provided, or when both
            `content` and `edits` are given. With status_code=409 when the document
            was modified since `expected_version` (or by a concurrent writer) — the
            message tells you the current version; re-read and retry.
    """
    has_edits = edits is not None and len(edits) > 0
    if title is None and content is None and not has_edits and visibility is None:
        raise MCPToolError(
            "At least one of title, content, edits or visibility must be provided", status_code=400)
    if content is not None and has_edits:
        raise MCPToolError(
            "Cannot combine content (full replace) with edits (partial edits) in the same request",
            status_code=400)
    body = {}
    if title is not None:
        body["title"] = title
    if content is not None:
        body["content"] = content
    if has_edits:
        body["contentEdits"] = edits
    if expected_version is not None:
        body["expectedVersion"] = int(expected_version)
    if visibility is not None:
        body["visibility"] = _validate_visibility(visibility)
    try:
        return _api_request("PUT", f"/v1/projects/{project_slug}/documents/{doc_slug}", body)
    except MCPToolError as e:
        # WIKI4AI-72: translate the backend's 409 into an actionable message so the
        # agent knows exactly what to do (re-read, then retry on fresh content).
        if e.status_code == 409:
            details = e.details if isinstance(e.details, dict) else {}
            current = details.get("currentVersion")
            stale = details.get("expectedVersion", expected_version)
            if stale is not None and current is not None:
                raise MCPToolError(
                    f"Conflict: document was modified since version {stale} "
                    f"(current version: {current}). Re-read the document and retry your change.",
                    status_code=409, details=details) from e
            if current is not None:
                raise MCPToolError(
                    f"Conflict: document was modified by another writer (current version: {current}). "
                    f"Re-read the document and retry your change.",
                    status_code=409, details=details) from e
            raise MCPToolError(
                "Conflict: document was modified by another writer. Re-read the document and retry your change.",
                status_code=409, details=details) from e
        raise


def delete_document(project_slug: str, doc_slug: str) -> dict:
    """Permanently delete a document from a project. This action is irreversible.

    WARNING: This deletes the document permanently. Any wiki links pointing to this document become broken.

    Args:
        project_slug: The URL-friendly slug of the project (required).
        doc_slug: The URL-friendly slug of the document to delete (required). Get from list_documents().

    Returns:
        Confirmation message on success.

    Example:
        delete_document("my-project", "outdated-document")  # Permanently removes the document
    """
    _api_request("DELETE", f"/v1/projects/{project_slug}/documents/{doc_slug}")
    return {"message": f"Document '{doc_slug}' deleted successfully"}


def get_document_content(project_slug: str, doc_slug: str) -> dict:
    """Get a document's content with rendered HTML and extracted wiki links.

    Use this when you need the rendered HTML version of a document (markdown converted to HTML).
    Also extracts [[WikiLink]] references and resolves linked documents.

    WORKFLOW — Reading all documents in a project:
        1. list_documents("servers") → get list of slugs
        2. For each doc, call get_document_content("servers", slug) for rendered HTML + links
    
    Alternative workflows:
        - Use get_document() instead if you need raw markdown content (not rendered HTML)
        - Use MCP Resources directly (wiki://slug/doc-slug or wiki://slug/doc-slug/html) 
          when your agent supports MCP Resources

    Difference from get_document(): This returns htmlContent (rendered HTML) instead of raw markdown.

    Args:
        project_slug: The URL-friendly slug of the project (required). Get from list_projects().
            Examples: "servers", "overview", "machine-learning"
        doc_slug: The URL-friendly slug of the document (required). Get from list_documents().
            Examples: "overview", "getting-started", "api-reference"

    Returns:
        Document content object with:
        - id (int): Document ID
        - title (str): Document title
        - htmlContent (str): Markdown rendered as HTML, with wiki links resolved as <a> tags
        - wikiLinks (list[str]): Extracted [[WikiLink]] titles found in the content
        - linkedDocuments (list[dict]): Full details of documents this document links to

    Example — Read all docs and extract their HTML + links:
        docs = list_documents("servers")
        for doc in docs:
            result = get_document_content("servers", doc["slug"])
            print(f"Title: {result['title']}")
            print(f"HTML length: {len(result['htmlContent'])}")
            print(f"Wiki links found: {result['wikiLinks']}")

    Example — Single document read:
        get_document_content("servers", "overview")  # → {"htmlContent": "<h1>Overview</h1>...", ...}
    """
    return _api_request("GET", f"/v1/projects/{project_slug}/documents/{doc_slug}/content")


# ─── Link Management Tools ────────────────────────────────────────────────────

def add_link(project_slug: str, doc_slug: str, target_document_id: int) -> dict:
    """Add a wiki link from one document to another within the same project.

    CRITICAL: target_document_id is an INTEGER ID (not the slug!). You MUST call list_documents() first
    to get the numeric id of the target document. Using the slug here will fail.

    Workflow:
        1. docs = list_documents(project_slug)  # Get all documents with their IDs
        2. target_id = next(d['id'] for d in docs if d['slug'] == 'target-doc-slug')
        3. add_link(project_slug, 'source-doc-slug', target_id)

    Args:
        project_slug: The URL-friendly slug of the project (required).
        doc_slug: The slug of the SOURCE document that will contain the link (required).
        target_document_id: The INTEGER ID of the TARGET document to link TO (required).
            NOT THE SLUG - use list_documents() first to find the correct numeric id.

    Returns:
        Updated source document with the new link included in linkedDocuments list.

    Example:
        # First, find the target document's integer ID
        docs = list_documents("my-project")
        target_id = [d['id'] for d in docs if d['slug'] == 'api-reference'][0]
        # Then add the link
        add_link("my-project", "getting-started", target_id)
    """
    body = {"targetDocumentId": target_document_id}
    return _api_request("POST", f"/v1/projects/{project_slug}/documents/{doc_slug}/links", body)


def remove_link(project_slug: str, doc_slug: str, target_document_id: int) -> dict:
    """Remove a wiki link between two documents within the same project.

    CRITICAL: target_document_id is an INTEGER ID (not the slug!). Same as add_link - use list_documents() to find IDs.

    Args:
        project_slug: The URL-friendly slug of the project (required).
        doc_slug: The slug of the SOURCE document that contains the link to remove (required).
        target_document_id: The INTEGER ID of the TARGET document to unlink from (required).
            NOT THE SLUG - use list_documents() first to find the correct numeric id.

    Returns:
        Confirmation message on success, or raises error if the link doesn't exist.

    Example:
        docs = list_documents("my-project")
        target_id = [d['id'] for d in docs if d['slug'] == 'old-reference'][0]
        remove_link("my-project", "getting-started", target_id)
    """
    _api_request("DELETE", f"/v1/projects/{project_slug}/documents/{doc_slug}/links/{target_document_id}")
    return {"message": f"Link removed: '{doc_slug}' → document {target_document_id}"}


def get_links(project_slug: str, doc_slug: str) -> dict:
    """Get all documents that a specific document links to (outgoing links).

    Use this to see what other documents are referenced from a given document.

    Args:
        project_slug: The URL-friendly slug of the project (required).
        doc_slug: The slug of the source document to check (required). Get from list_documents().

    Returns:
        Dict {"items": [...]} of linked document objects with id, title, slug,
        and other metadata; empty list if the document has no outgoing links.
        WIKI4AI-265: the MCP protocol requires structured content to be an
        object, so the list travels under `items`.

    Example:
        links = get_links("my-project", "overview")  # See what docs 'overview' links to
    """
    return {"items": _api_request("GET", f"/v1/projects/{project_slug}/documents/{doc_slug}/links")}


def get_backlinks(project_slug: str, doc_slug: str) -> dict:
    """Get all documents that link TO a specific document (incoming/backlinks).

    Use this to find which documents reference a given document. Helpful for understanding
    documentation dependencies before deleting or restructuring documents.

    Args:
        project_slug: The URL-friendly slug of the project (required).
        doc_slug: The slug of the TARGET document to check backlinks for (required). Get from list_documents().

    Returns:
        Dict {"items": [...]} of document objects that have wiki links pointing
        to this document; empty list if no documents link to this one.
        WIKI4AI-265: the MCP protocol requires structured content to be an
        object, so the list travels under `items`.

    Example:
        backlinks = get_backlinks("my-project", "api-reference")  # Who links TO 'api-reference'?
    """
    return {"items": _api_request("GET", f"/v1/projects/{project_slug}/documents/{doc_slug}/backlinks")}


# ─── Search Tools ─────────────────────────────────────────────────────────────

def search_documents(project_slug: str, keyword: str) -> dict:
    """Search for documents within ONE project using HYBRID matching (text + semantic).

    The backend fuses two rankings with Reciprocal Rank Fusion (RRF):
      1. text match — the keyword appears literally in the document content, and
      2. semantic match — pgvector cosine similarity of the query embedding against
         each document's embedding (top-20). When the embedding sidecar is down the
         search degrades gracefully to text-only matching (no error).

    Use this when you know the project slug but not the exact document slug.
    The keyword must be at least 2 characters long.

    Visibility: the backend filters by the caller's identity — documents created by
    other users with visibility 'private' never appear in the results (ADMIN users
    see all documents). Documents without an explicit visibility are public.

    Args:
        project_slug: The URL-friendly slug of the project (required). Get from list_projects().
        keyword: Search term matched against document content, literally and semantically (min 2 chars). Whitespace is trimmed.

    Returns:
        Dict {"items": [...]} of matching document objects with id, title, slug,
        FULL content (not an excerpt), projectId, score (RRF relevance — higher
        is more relevant), createdAt, updatedAt. Empty list if no documents match
        the search term. WIKI4AI-265: the MCP protocol requires structured
        content to be an object, so the list travels under `items`.

    Example:
        results = search_documents("my-project", "authentication")  # Find docs about authentication
        for doc in results["items"]:
            print(f"{doc['title']} (score {doc.get('score')}): {doc['content'][:120]}...")
    """
    from urllib.parse import quote_plus as _quote_plus
    encoded_keyword = _quote_plus(keyword.strip())
    return {"items": _api_request("GET", f"/v1/projects/{project_slug}/documents/search?keyword={encoded_keyword}")}


def search_documents_global(keyword: str, limit: int = 20) -> dict:
    """Search for documents across ALL projects using HYBRID matching (text + semantic).

    Global (cross-project) variant of search_documents: the backend fuses a literal
    text match with pgvector cosine similarity (RRF) over EVERY document in the wiki,
    not just one project. When the embedding sidecar is down the search degrades
    gracefully to text-only matching (no error).

    Authentication: this endpoint requires a valid Wiki4AI JWT (login-only policy).
    The MCP server forwards the client's identity JWT — from the X-Wiki4AI-JWT header
    on gated instances (where Authorization must carry the MCP access credential), or
    from the Authorization header on open instances; if no identity is available (and
    no server-side --token is configured), the backend returns 401 and this tool raises
    a clear "Not authenticated" error.

    Use search_documents_global when you don't know which project a document lives in;
    use search_documents when you already know the project slug. The keyword must be at
    least 2 characters long.

    Visibility: the backend filters by the caller's identity — documents created by
    other users with visibility 'private' never appear in the results (ADMIN users
    see all documents). Documents without an explicit visibility are public.

    Args:
        keyword: Search term matched against document content, literally and semantically (min 2 chars). Whitespace is trimmed.
        limit: Maximum number of results to return (default 20; the backend caps it at 50).

    Returns:
        Dict {"items": [...]} of matching hit objects with id, title, slug,
        projectSlug, projectName, score (RRF relevance — higher is more
        relevant), updatedAt and excerpt (~200 characters around the first
        keyword occurrence). Empty list if nothing matches. WIKI4AI-265: the MCP
        protocol requires structured content to be an object, so the list
        travels under `items`.

    Example:
        hits = search_documents_global("push notifications")
        for hit in hits["items"]:
            print(f"[{hit['projectSlug']}] {hit['title']} (score {hit['score']:.4f})")
    """
    from urllib.parse import quote_plus as _quote_plus
    encoded_keyword = _quote_plus(keyword.strip())
    try:
        limit_value = int(limit)
    except (TypeError, ValueError):
        raise MCPToolError(f"Invalid limit: {limit!r} — must be an integer")
    try:
        return {"items": _api_request("GET", f"/v1/search/documents?keyword={encoded_keyword}&limit={limit_value}")}
    except MCPToolError as e:
        if e.status_code == 401:
            raise MCPToolError(
                "Not authenticated — the global search endpoint requires a valid Wiki4AI JWT. "
                "Connect with your JWT in the X-Wiki4AI-JWT request header (gated instance, "
                "alongside the MCP access credential in Authorization) or in the Authorization "
                "header (open instance), or configure a server-side --token.",
                status_code=401,
            ) from e
        raise


# ─── Image Upload Tool (WIKI4AI-64) ─────────────────────────────────────────

MAX_IMAGE_UPLOAD_BYTES = 10 * 1024 * 1024  # must match the backend limit


def upload_image(project_slug: str, filename: str, image_base64: str) -> dict:
    """Upload an image to a Wiki4AI project and get a markdown snippet for it.

    Accepts a base64-encoded image (PNG/JPEG/WebP/GIF/SVG, max 10 MB), stores
    it in the wiki backend under an unguessable UUID name, and returns the URL
    plus a ready-to-paste markdown snippet `![alt](/images/{project}/{uuid}.ext)`.

    The returned markdown path is relative: the WebUI renders it by fetching the
    image through the authenticated API (login-only — uploaded images are NEVER
    anonymously accessible). External https image URLs in documents keep working
    as before; use this tool for screenshots and generated diagrams that should
    live inside the wiki.

    Authentication: requires a valid Wiki4AI JWT, forwarded from the client's
    X-Wiki4AI-JWT header (gated instance) or Authorization header (open
    instance); if none is available the backend returns 401 and this tool raises
    a clear "Not authenticated" error.

    Args:
        project_slug: The URL-friendly slug of the target project (required). Get from list_projects().
        filename: Original image filename, used for the markdown alt text (e.g., "screenshot.png").
        image_base64: Base64-encoded image bytes (standard base64; whitespace tolerated).

    Returns:
        Dict with url ("/images/{project}/{uuid}.ext"), markdown ("![alt](url)"),
        filename, storedName, size (bytes) and contentType. Paste `markdown`
        into a document via update_document / create_document.

    Example:
        import base64
        png = base64.b64encode(open("shot.png", "rb").read()).decode()
        result = upload_image("my-project", "shot.png", png)
        # -> {"url": "/images/my-project/9f1c...png", "markdown": "![shot](/images/my-project/9f1c...png)", ...}
    """
    import base64 as _base64

    if not project_slug or not project_slug.strip():
        raise MCPToolError("project_slug is required")
    if image_base64 is None or not str(image_base64).strip():
        raise MCPToolError("image_base64 is required (base64-encoded image bytes)")

    cleaned = "".join(str(image_base64).split())
    try:
        data = _base64.b64decode(cleaned, validate=True)
    except Exception as e:
        raise MCPToolError(f"Invalid base64 in image_base64: {e}") from e

    if not data:
        raise MCPToolError("image_base64 decodes to zero bytes")
    if len(data) > MAX_IMAGE_UPLOAD_BYTES:
        raise MCPToolError(
            f"Image is too large: {len(data)} bytes (limit {MAX_IMAGE_UPLOAD_BYTES} bytes / 10 MB)"
        )

    safe_filename = str(filename or "image").replace("\r", "").replace("\n", "")
    try:
        return _api_request_multipart(
            path=f"/v1/images/{project_slug.strip()}",
            field_name="file",
            filename=safe_filename,
            content_type="application/octet-stream",
            data=data,
        )
    except MCPToolError as e:
        if e.status_code == 401:
            raise MCPToolError(
                "Not authenticated — image upload requires a valid Wiki4AI JWT. "
                "Connect with your JWT in the X-Wiki4AI-JWT request header (gated instance, "
                "alongside the MCP access credential in Authorization) or in the Authorization "
                "header (open instance), or configure a server-side --token.",
                status_code=401,
            ) from e
        raise


# ─── Mermaid Guide Tool ──────────────────────────────────────────────────────

def get_mermaid_guide() -> str:
    """Get a complete Mermaid diagram guide for AI agents.

    Returns a comprehensive guide covering Mermaid syntax, 5 diagram types
    with working examples, tips for AI agents, and common error solutions.
    The guide is designed to be used directly by AI agents when creating
    documents that contain Mermaid diagrams.

    Returns:
        Complete Mermaid guide as a markdown-formatted string.
    """
    return """# Mermaid Diagram Guide for AI Agents

## Overview

Mermaid allows you to create diagrams and visualizations using text and code, similar to Markdown. In Wiki4AI documents, wrap your Mermaid code in ` ```mermaid ` code blocks:

```markdown
```mermaid
flowchart TD
    A --> B
```
```

## Supported Diagram Types

### 1. Flowchart (flowchart)

Create flowcharts and process diagrams with nodes and connections.

```mermaid
flowchart TD
    Start([Start]) --> Check{Condition?}
    Check -->|Yes| Action1[Do Something]
    Check -->|No| Action2[Do Other Thing]
    Action1 --> End([End])
    Action2 --> End
```

**Key syntax:**
- `TD` = top-down, `LR` = left-right, `BT` = bottom-top, `RL` = right-left
- `-->` for arrows, `-.->` for dashed, ooo----> for dotted
- Node shapes: `(round)`, `[rect]`, `({diamond})`, `([parallelogram])`, `((circle))`

### 2. Sequence Diagram (sequenceDiagram)

Show interactions between participants over time.

```mermaid
sequenceDiagram
    participant User
    participant API
    participant DB
    User->>API: Send Request
    API->>DB: Query Data
    DB-->>API: Return Results
    API-->>User: Response
```

**Key syntax:**
- `participant` or `actor` to define participants
- `->>` for solid arrows, `-->>` for dashed (responses)
- `Note right of X:` for annotations

### 3. Class Diagram (classDiagram)

Model class relationships and structures.

```mermaid
classDiagram
    class Animal {
        +String name
        +int age
        +makeSound() void
    }
    class Dog {
        +String breed
        +fetch() void
    }
    Animal <|-- Dog
    Dog --> Toy: playsWith
```

**Key syntax:**
- `<|--` inheritance, `*--` composition, `o--` aggregation, `-->` association
- `+` public, `-` private, `#` protected, `~` package-private
- `{abstract}` for abstract classes/methods

### 4. Gantt Chart (gantt)

Visualize project timelines and schedules.

```mermaid
gantt
    title Project Timeline
    dateFormat  YYYY-MM-DD
    section Planning
    Requirements      :a1, 2026-01-01, 14d
    Design            :after a1, 10d
    section Development
    Sprint 1          :a2, after a1, 14d
    Sprint 2          :after a2, 14d
```

**Key syntax:**
- `section` to group tasks
- `:name, start, duration` or `:after dependency, duration`
- Use `crit` for critical path items

### 5. State Diagram (stateDiagram-v2)

Model state transitions in systems.

```mermaid
stateDiagram-v2
    [*] --> Idle
    Idle --> Active: Start
    Active --> Paused: Pause
    Paused --> Active: Resume
    Active --> [*]: Stop
```

**Key syntax:**
- `[*]` represents the initial and final states
- `State1 --> State2: Event/Label` for transitions
- Use `note right of State:` for annotations

## Tips for AI Agents

1. **Use simple node IDs without diacritics or special characters.** Prefer `StartNode` over `ŠtartovýUzel`.
2. **Test your syntax** before embedding in documents. Mermaid is strict about formatting.
3. **Keep diagrams focused** — one diagram per concept, avoid overcrowding.
4. **Use consistent styling** — pick a direction (TD/LR) and stick with it within one diagram.
5. **Always wrap in ` ```mermaid ` blocks** — without the language tag, Mermaid won't render.
6. **Avoid circular references** in flowcharts unless intentional (use different arrow styles to distinguish).

## Common Errors and Solutions

| Error | Cause | Fix |
|-------|-------|-----|
| Diagram doesn't render | Missing ` ```mermaid ` wrapper | Add the language tag before your code block |
| Invalid character in ID | Diacritics or spaces in node names | Use alphanumeric IDs: `Node1` not `Môj Uzel` |
| Circular dependency error | Flowchart has a cycle without proper syntax | Break cycles with intermediate nodes or use subgraphs |
| Missing closing bracket | Unclosed node definition `(Round Node` | Ensure all brackets are paired: `(Round Node)` |
| Syntax error on arrow | Using `->` instead of `-->` | Mermaid requires double arrows: `A --> B` |

## Quick Reference

- **Flowchart:** `flowchart TD`, nodes with `-->` connections
- **Sequence:** `sequenceDiagram`, participants with `->>` messages
- **Class:** `classDiagram`, classes with `<|--` inheritance
- **Gantt:** `gantt`, sections with dated tasks
- **State:** `stateDiagram-v2`, states with `-->` transitions

For more examples and advanced features, visit: https://mermaid.js.org/
"""


# ─── PlantUML Guide Tool (WIKI4AI-63) ────────────────────────────────────────

def get_plantuml_guide() -> str:
    """Get a complete PlantUML diagram guide for AI agents.

    Returns a comprehensive guide covering PlantUML syntax with working examples
    for the UML diagram types that Mermaid does not cover (use case, component,
    deployment) plus class and sequence diagrams. In Wiki4AI documents, wrap the
    PlantUML code in ` ```plantuml ` code blocks — the WebUI renders it as SVG
    via the self-hosted kroki service (nginx proxies /plantuml/ to the kroki
    container).

    Returns:
        Complete PlantUML guide as a markdown-formatted string.
    """
    return """# PlantUML Diagram Guide for AI Agents

## Overview

PlantUML lets you write UML and other diagrams in plain text. In Wiki4AI documents, wrap your PlantUML code in ` ```plantuml ` code blocks:

```markdown
```plantuml
@startuml
Bob -> Alice : Do you see me?
@enduml
```
```

**Rendering:** the WebUI sends the block to the self-hosted **kroki** service
(`GET /plantuml/svg/<deflate+base64url>`) and renders the returned SVG. If kroki
is unavailable, the raw source is shown as a fallback — the document never breaks.

PlantUML complements Mermaid: use ` ```mermaid ` for flowcharts/gantt/state/sequence
and ` ```plantuml ` when you need **use case, component, deployment or object**
diagrams (or richer UML class diagrams). Every diagram MUST start with `@startuml`
and end with `@enduml`.

## Supported Diagram Types

### 1. Class Diagram

Model classes, interfaces and their relationships.

```plantuml
@startuml
class Payment {
    +string id
    +float amount
    +charge() void
}
interface Payable {
    <<interface>>
    +getAmount() float
}
class Order {
    +string id
    +items: List<Item>
    +total() float
}
Payable <|.. Payment
Order "1" --> "*" Payment : has
@enduml
```

**Key syntax:**
- `+` public, `-` private, `#` protected, `~` package-private
- `<<interface>>`, `<<abstract>>`, `<<enum>>` stereotypes
- `<|..` implements, `<|--` inheritance, `*--` composition, `o--` aggregation, `-->` association
- Multiplicity in quotes: `Order "1" --> "*" Payment : has`

### 2. Sequence Diagram

Show interactions between participants over time.

```plantuml
@startuml
actor User
participant "API Gateway" as API
participant OrderService as OS
database DB

User -> API: POST /orders
API -> OS: createOrder()
OS -> DB: INSERT order
DB --> OS: ok
OS --> API: 201 Created
API --> User: order id
@enduml
```

**Key syntax:**
- `actor`, `participant X as Alias`, `database X`, `queue X`, `storage X`
- `->` solid arrow, `-->` dashed (return), `->>` async
- `alt/else/end`, `loop X times`, `opt`, `group` for fragments
- `note over A, B: text` for annotations

### 3. Use Case Diagram

Model system functionality and actors — NOT available in Mermaid.

```plantuml
@startuml
left to right direction
actor Customer
actor Admin

rectangle "Online Shop" {
    usecase "Browse catalog" as UC1
    usecase "Place order" as UC2
    usecase "Pay" as UC3
    usecase "Manage inventory" as UC4
}

Customer --> UC1
Customer --> UC2
UC2 ..> UC3 : <<include>>
Admin --> UC4
@enduml
```

**Key syntax:**
- `actor Name`, `usecase "Name" as Alias` (one word — `use case` with a space is NOT valid)
- `rectangle "System name" { ... }` groups use cases
- `actor --> usecase` association, `usecase ..> other : <<include>>` / `<<extend>>`
- `left to right direction` flips the layout

### 4. Component Diagram

Show software components and their dependencies — NOT available in Mermaid.

```plantuml
@startuml
package "Frontend" {
    [WebUI] as FE
}
package "Backend" {
    [API Gateway] as GW
    [Order Service] as OS
    [Payment Service] as PS
}
database "PostgreSQL" as DB

FE --> GW : HTTPS / REST
GW --> OS
GW --> PS
OS --> DB
PS ..> "External PSP" : <<async>>
@enduml
```

**Key syntax:**
- `[Component Name]` square brackets, `package "Name" { ... }` grouping
- `database "Name"`, `cloud "Name"`, `node "Name"` for other shapes
- `-->` dependency/solid arrow, `..>` dashed dependency

### 5. Deployment Diagram

Show runtime infrastructure (nodes, artifacts) — NOT available in Mermaid.

```plantuml
@startuml
node "Load Balancer" as LB {
}
node "App Server 1" as S1 {
    artifact "app.jar" as A1
    database "local cache" as C1
}
node "App Server 2" as S2 {
    artifact "app.jar" as A2
}
database "PostgreSQL (primary)" as PG

LB --> S1
LB --> S2
S1 --> PG
S2 --> PG
@enduml
```

**Key syntax:**
- `node "Name" { ... }` hosts, `artifact "name.jar"` deployables inside nodes
- `cloud`, `frame`, `storage` for other infrastructure shapes
- Arrows show communication paths between nodes/artifacts

## Tips for AI Agents

- ALWAYS wrap diagrams in `@startuml` / `@enduml` — missing tags are the #1 rendering error.
- Use simple ASCII identifiers (no diacritics/spaces) or quote names: `participant "API Gateway" as API`.
- Keep diagrams focused: one diagram per concern; split large class diagrams with `package`.
- For labels with special characters, use quotes: `A --> B : "label: with colon"`.
- If a block renders as raw text in the WebUI, kroki is likely down — check the hint shown under the error box.

## Common Errors and Solutions

| Symptom | Cause | Fix |
|---------|-------|-----|
| Diagram doesn't render (raw text shown) | Missing `@startuml`/`@enduml` or kroki offline | Add the tags; if kroki is down, the raw source + hint is shown as fallback |
| "Syntax Error" from kroki | Invalid PlantUML syntax (unclosed quotes/brackets, bad arrow) | Validate against plantuml.com; check quoted labels and paired brackets |
| Use case diagram fails to render | `use case` written with a space | The declaration keyword is one word: `usecase "Name" as Alias` |
| Wrong diagram type assumed | First line after `@startuml` doesn't declare the type | Start with an explicit declaration (`class`, `actor`, `node`, ...) or a typed keyword |
| UML relation not drawn | Mermaid-style arrows used in PlantUML | Use PlantUML arrows: `<|--`, `*--`, `o--`, `-->`, `..>` (not `<|--`-only mermaid subset) |

## Quick Reference

- **Class:** `class X { +field }`, `A <|-- B` inheritance, `A *-- B` composition
- **Sequence:** `A -> B: msg`, `B --> A: reply`, `alt/else/end` fragments
- **Use case:** `actor A`, `usecase "X" as UC1`, `A --> UC1`, `UC1 ..> UC2 : <<include>>`
- **Component:** `[Comp]`, `package "P" { }`, `C1 --> C2`
- **Deployment:** `node "N" { artifact "a.jar" }`, `N1 --> N2`

For more examples and advanced features, visit: https://plantuml.com/
"""


# ─── Import Tools ─────────────────────────────────────────────────────────────

def import_document(project_slug: str, title: str, content: str, visibility: str = "public") -> dict:
    """Import a document from raw markdown content string directly into a project.

    Use this when you have complete markdown content in memory and want to create a document
    without going through file upload. Both title AND content are required (unlike create_document).

    Difference from create_document(): import_document requires content parameter, while
    create_document allows content to be optional (creates empty document if omitted).

    Visibility: 'public' (default) documents are visible to every user; 'private'
    documents are visible only to their creator and ADMIN users (enforced by the
    backend API — other users get 404 / no listing entry). The document's owner is
    always the current user (identity from the client's JWT).

    Args:
        project_slug: The URL-friendly slug of the target project (required). Get from list_projects().
        title: The title of the document to create (required). A unique slug is auto-generated.
        content: The raw markdown content for the document (REQUIRED). Supports Mermaid diagrams in ` ```mermaid ` blocks.
        visibility: 'public' (default) or 'private'.

    Returns:
        Created DocumentDTO with id, title, slug, projectId, visibility, createdAt, updatedAt.

    Example:
        import_document("my-project", "API Guide", "# API Reference\n\n## Endpoints\n...")
        import_document("my-project", "Internal Notes", "...", visibility="private")
    """
    body = {"title": title, "content": content, "visibility": _validate_visibility(visibility)}
    return _api_request("POST", f"/v1/projects/{project_slug}/documents", body)


def move_document(project_slug: str, doc_slug: str, target_project_slug: str) -> dict:
    """Move a document from one project to another. Document is REMOVED from source project.

    The document is removed from the source project and added to the target project.
    Wiki links within the source project are preserved where possible (links pointing TO this doc remain).

    Args:
        project_slug: The URL-friendly slug of the SOURCE project (required). Get from list_projects().
        doc_slug: The URL-friendly slug of the document to move (required). Get from list_documents().
        target_project_slug: The URL-friendly slug of the TARGET project (required). Must already exist.

    Returns:
        Updated DocumentDTO in the new project with id, title, slug, projectId (changed), createdAt, updatedAt.

    Example:
        move_document("draft-project", "my-doc", "published-project")  # Moves doc between projects
    """
    body = {"targetProjectSlug": target_project_slug}
    return _api_request("POST", f"/v1/projects/{project_slug}/documents/{doc_slug}/move", body)


def copy_document(project_slug: str, doc_slug: str, target_project_slug: Optional[str] = None) -> dict:
    """Copy a document to another project (or within the same project). Original is preserved.

    Creates a duplicate of the specified document. The original document remains unchanged.
    If target_project_slug is not provided, copies within the same source project (creates a sibling).

    Args:
        project_slug: The URL-friendly slug of the SOURCE project (required). Get from list_projects().
        doc_slug: The URL-friendly slug of the document to copy (required). Get from list_documents().
        target_project_slug: The URL-friendly slug of the TARGET project (optional).
            If not provided, copies within the same source project.

    Returns:
        New DocumentDTO with a new id and slug, title, projectId, createdAt, updatedAt.

    Example:
        # Copy to different project
        copy_document("source-project", "template-doc", "target-project")
        # Duplicate within same project
        copy_document("my-project", "chapter-1")  # Creates 'chapter-1-copy' or similar
    """
    body = {}
    if target_project_slug is not None:
        body["targetProjectSlug"] = target_project_slug
    return _api_request("POST", f"/v1/projects/{project_slug}/documents/{doc_slug}/copy", body)


# ─── Calendar Tools (WIKI4AI-98) ──────────────────────────────────────────────
# Calendar events and event types (backend API from WIKI4AI-96). Visibility
# rules — private events are visible only to their creator and ADMIN users,
# update/delete only for owner or ADMIN — are enforced by the backend API.
# These tools only forward the caller's identity JWT via _api_request().

import datetime as _datetime
from urllib.parse import urlencode as _urlencode


def _calendar_validate_date(value: str, param_name: str) -> str:
    """Validate a YYYY-MM-DD calendar date; raise MCPToolError otherwise."""
    try:
        _datetime.datetime.strptime(value, "%Y-%m-%d")
    except (ValueError, TypeError):
        raise MCPToolError(
            f"Invalid {param_name} '{value}': expected format is YYYY-MM-DD (e.g. '2026-09-26')."
        )
    return value


def _calendar_validate_time(value: str, param_name: str) -> str:
    """Validate an HH:MM (or HH:MM:SS) time of day; raise MCPToolError otherwise."""
    for fmt in ("%H:%M", "%H:%M:%S"):
        try:
            _datetime.datetime.strptime(value, fmt)
            return value
        except (ValueError, TypeError):
            continue
    raise MCPToolError(
        f"Invalid {param_name} '{value}': expected format is HH:MM (e.g. '10:00') or HH:MM:SS."
    )


def _calendar_validate_visibility(value: str) -> str:
    """Normalize a visibility value to lowercase; raise MCPToolError if invalid."""
    v = (value or "").strip().lower()
    if v not in ("public", "private"):
        raise MCPToolError(
            f"Invalid visibility '{value}': must be 'public' or 'private'."
        )
    return v


def calendar_create_event(
    title: str,
    date: str,
    start_time: Optional[str] = None,
    end_time: Optional[str] = None,
    description: Optional[str] = None,
    event_type: Optional[str] = None,
    visibility: str = "public",
) -> dict:
    """Create a new calendar event.

    The event is created for the current user (identity from the client's JWT).
    An event without start_time/end_time is an all-day event (date only);
    providing start_time makes it a precise-time event, optionally bounded by end_time.

    Visibility: 'public' events are visible to every user; 'private' events are
    visible only to their creator and ADMIN users (enforced by the backend API).

    Args:
        title: Event title (required, max 255 chars).
        date: Calendar day of the event in YYYY-MM-DD format (required), e.g. '2026-09-26'.
        start_time: Optional precise start time in HH:MM format (e.g. '10:00'). Omit for an all-day event.
        end_time: Optional precise end time in HH:MM format (e.g. '11:30'). Only meaningful with start_time.
        description: Optional free-text description of the event (max 10000 chars).
        event_type: Name of the event type (case-insensitive), e.g. 'Agent task'. Get available
            names from calendar_list_event_types(). If omitted, the first available type is used.
            An unknown name is rejected with a clear error listing all available types.
        visibility: 'public' (default) or 'private'.

    Returns:
        Created event object with id, title, description, eventTypeId, eventType, eventColor,
        eventDate, startTime (null for all-day), endTime, visibility, createdBy, createdAt, updatedAt.

    Example:
        # All-day public event of type 'Agent task'
        calendar_create_event("Deploy to staging", "2026-09-30", event_type="Agent task")
        # Precise-time private event
        calendar_create_event("Team sync", "2026-09-28", start_time="10:00", end_time="10:30", visibility="private")
    """
    _calendar_validate_date(date, "date")
    if start_time is not None:
        _calendar_validate_time(start_time, "start_time")
    if end_time is not None:
        _calendar_validate_time(end_time, "end_time")
    body = {
        "title": title,
        "eventDate": date,
        "visibility": _calendar_validate_visibility(visibility),
    }
    if event_type is None:
        # The backend requires an event type; default to the first available one
        # (seed types come first, ordered by id).
        available = _api_request("GET", "/v1/calendar/event-types")
        if not available:
            raise MCPToolError(
                "No event types are available. Create one first with calendar_create_event_type()."
            )
        body["eventType"] = available[0]["name"]
    else:
        body["eventType"] = event_type
    if description is not None:
        body["description"] = description
    if start_time is not None:
        body["startTime"] = start_time
    if end_time is not None:
        body["endTime"] = end_time
    return _api_request("POST", "/v1/calendar/events", body)


def calendar_list_events(
    from_date: Optional[str] = None,
    to_date: Optional[str] = None,
    event_type: Optional[str] = None,
    mine: bool = False,
) -> dict:
    """List calendar events in a date range.

    Returns public events plus the current user's own private events (identity
    from the client's JWT; ADMIN users see all events). Results are sorted by
    date and time (all-day events first).

    Args:
        from_date: Start day of the range in YYYY-MM-DD format (optional, inclusive).
            Default: 1st day of the current month.
        to_date: End day of the range in YYYY-MM-DD format (optional, inclusive).
            Default: last day of the current month.
        event_type: Optional filter by event type name (case-insensitive), e.g. 'Agent task'.
        mine: If True, return only the current user's own events (both visibilities).

    Returns:
        Dict {"items": [...]} of event objects (WIKI4AI-265: the MCP protocol
        requires structured content to be an object, so the list travels under
        `items`). Each contains: id, title, description, eventTypeId, eventType,
        eventColor, eventDate, startTime (null for all-day), endTime, visibility, createdBy,
        createdAt, updatedAt.

    Example:
        # Events of the current month (default range)
        calendar_list_events()
        # Only my 'Agent task' events in a specific week
        calendar_list_events(from_date="2026-09-28", to_date="2026-10-04", event_type="Agent task", mine=True)
    """
    if from_date is not None:
        _calendar_validate_date(from_date, "from_date")
    if to_date is not None:
        _calendar_validate_date(to_date, "to_date")
    params = {}
    if from_date is not None:
        params["from"] = from_date
    if to_date is not None:
        params["to"] = to_date
    if event_type is not None:
        params["type"] = event_type
    if mine:
        params["mine"] = "true"
    query = _urlencode(params)
    path = "/v1/calendar/events" + (f"?{query}" if query else "")
    return {"items": _api_request("GET", path)}


def calendar_update_event(
    event_id: int,
    title: Optional[str] = None,
    description: Optional[str] = None,
    date: Optional[str] = None,
    start_time: Optional[str] = None,
    end_time: Optional[str] = None,
    event_type: Optional[str] = None,
    visibility: Optional[str] = None,
    clear_time: bool = False,
) -> dict:
    """Update an existing calendar event. Partial update — only provided fields change.

    Only the event's creator or ADMIN users may update it (backend enforces this:
    someone else's private event → 404, someone else's public event → 403).

    Args:
        event_id: ID of the event to update (required). Get IDs from calendar_list_events().
        title: New title (optional, max 255 chars). Omit to keep the current value.
        description: New description (optional, max 10000 chars). Omit to keep the current value.
        date: New calendar day in YYYY-MM-DD format (optional). Omit to keep the current value.
        start_time: New precise start time in HH:MM format (optional). Omit to keep the current value.
        end_time: New precise end time in HH:MM format (optional). Omit to keep the current value.
        event_type: New event type name (case-insensitive, optional). An unknown name is rejected
            with a clear error listing all available types. Omit to keep the current value.
        visibility: New visibility, 'public' or 'private' (optional). Omit to keep the current value.
        clear_time: Set True to turn a timed event back into an all-day event (startTime and
            endTime are both set to null). Because omitted fields mean "no change", this explicit
            flag is the only way to clear a precise time. Default False.

    Returns:
        Updated event object (same shape as calendar_create_event's return value).

    Example:
        # Change only the title
        calendar_update_event(42, title="Renamed event")
        # Move to another day and make it private
        calendar_update_event(42, date="2026-10-01", visibility="private")
        # Revert a timed event to all-day
        calendar_update_event(42, clear_time=True)
    """
    body = {}
    if title is not None:
        body["title"] = title
    if description is not None:
        body["description"] = description
    if date is not None:
        body["eventDate"] = _calendar_validate_date(date, "date")
    if start_time is not None:
        body["startTime"] = _calendar_validate_time(start_time, "start_time")
    if end_time is not None:
        body["endTime"] = _calendar_validate_time(end_time, "end_time")
    if event_type is not None:
        body["eventType"] = event_type
    if visibility is not None:
        body["visibility"] = _calendar_validate_visibility(visibility)
    if clear_time:
        body["clearTime"] = True
    if not body:
        raise MCPToolError(
            "No fields to update: provide at least one of title, description, date, start_time, "
            "end_time, event_type, visibility or clear_time=True."
        )
    return _api_request("PUT", f"/v1/calendar/events/{event_id}", body)


def calendar_delete_event(event_id: int) -> dict:
    """Delete a calendar event. This action is irreversible.

    Only the event's creator or ADMIN users may delete it (backend enforces this:
    someone else's private event → 404, someone else's public event → 403).

    Args:
        event_id: ID of the event to delete (required). Get IDs from calendar_list_events().

    Returns:
        Confirmation message on success.

    Example:
        calendar_delete_event(42)  # Deletes the event permanently
    """
    _api_request("DELETE", f"/v1/calendar/events/{event_id}")
    return {"message": f"Calendar event {event_id} deleted successfully"}


def calendar_list_event_types() -> dict:
    """List all calendar event types.

    Use this to discover available type names before creating or updating events
    (the event_type parameter of calendar_create_event / calendar_update_event).

    Returns:
        Dict {"items": [...]} of event type objects, ordered by id (seed types
        first). WIKI4AI-265: the MCP protocol requires structured content to be
        an object, so the list travels under `items`. Each contains:
        - id (int): Internal numeric ID
        - name (str): Type name used in the event_type parameter (e.g. 'Agent task')
        - color (str or null): Optional hex color for UI rendering (e.g. '#4f8cff')
        - createdAt (str): ISO 8601 creation timestamp

    Example:
        types = calendar_list_event_types()
        # → {"items": [{"id": 1, "name": "Agent task", "color": "#4f8cff", ...}, ...]}
    """
    return {"items": _api_request("GET", "/v1/calendar/event-types")}


def calendar_create_event_type(name: str, color: Optional[str] = None) -> dict:
    """Create a new calendar event type.

    A duplicate name (case-insensitive) is rejected with HTTP 409 — use
    calendar_list_event_types() to check existing names first.

    Args:
        name: Name of the event type (required, max 100 chars), e.g. 'Deployment'.
        color: Optional hex color used by the UI for rendering events of this type (e.g. '#4f8cff', max 20 chars).

    Returns:
        Created event type object with id, name, color, createdAt.

    Example:
        calendar_create_event_type("Deployment", color="#ff6b35")
        # → {"id": 3, "name": "Deployment", "color": "#ff6b35", ...}
    """
    body = {"name": name}
    if color is not None:
        body["color"] = color
    return _api_request("POST", "/v1/calendar/event-types", body)


# ─── Vault Crypto Helpers ─────────────────────────────────────────────────────
# Vault entries are end-to-end encrypted: username/password/notes are encrypted
# HERE, in this MCP server process. The backend only ever stores and returns
# opaque ciphertext for those three fields - it never sees plaintext.
# title/url/groupPath are NOT encrypted (plain columns), so they can be listed
# and searched without the master password.
#
# Two crypto versions coexist while the vault is being migrated (WIKI4AI-197):
# `crypto_version` is a per-row column, so one vault is legitimately a mix of v1
# and v2 rows. This module therefore READS both and WRITES v2 (see
# _vault_v2_write_body). A row decides which key opens it, never the client.
#
# The crypto here must byte-for-byte match the webui's implementation
# (frontend/src/services/encryptionService.ts, cryptoApi.ts, vaultCrypto.ts,
# vaultEntryCodec.ts) so that entries created via MCP decrypt correctly in the
# browser, and vice versa.
#
# v1 (read-only since D2b - the backend refuses v1 writes once a vault has a v2
# key, and this module never produces v1 bytes for a v2 row):
#   1. The raw master password is first hashed with SHA-256 (hex-encoded) -
#      this hash, `h`, not the raw password, is what v1's KDF consumes.
#   2. PBKDF2-HMAC-SHA256, 100_000 iterations, 32-byte key, salted with the
#      Base64 salt from GET /vault/master-password/salt.
#   3. AES-256-GCM, 12-byte random IV. The backend persists a single IV per
#      entry shared across all three fields, so all three must be encrypted
#      with the same IV.
#   4. Each field's plaintext is JSON-encoded before encryption (so a bare
#      string becomes `"like this"`) and JSON-decoded after decryption -
#      matching JSON.stringify()/JSON.parse() on the frontend.
#   `h` used to be sent to POST /vault/master-password/verify on every call. It
#   no longer is: a server holding h and the salt can derive K1 and read the
#   whole vault, which is the thing v2 exists to remove.
#
# v2 (the only thing this module writes):
#   master password ──PBKDF2(server salt, 600k)──▶ KEK ──AES-GCM──▶ DEK ──▶ fields
#   1. The KEK is derived from the RAW password, never from h. The server holds
#      the salt but not the password, so it cannot compute the KEK.
#   2. The DEK is random, stored sealed (wrapped) in users.vault_v2_wrapped_key,
#      and is what encrypts the entry fields. key_id = hex(SHA-256(DEK)).
#   3. The password is verified locally by unwrapping the DEK: the GCM tag is
#      the check, so no verifier round trip and no h on the wire.
#   4. One IV per field, folded inside the blob (`iv || ciphertext || tag`,
#      Base64), and an AAD naming the row, the user, the field and the key, so
#      a ciphertext cannot be replayed between fields or rows.
#   5. The plaintext keeps v1's JSON wrapper (`JSON.stringify`), because the
#      migration carries v1 bytes through unchanged - see _vault_json_string for
#      the exact escaping rules, which differ from json.dumps' defaults.

import hashlib as _vault_hashlib
import json as _vault_json
import secrets as _vault_secrets
import uuid as _vault_uuid

try:
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
except ImportError:
    AESGCM = None

_VAULT_PBKDF2_ITERATIONS = 100_000
_VAULT_KEY_LENGTH = 32  # AES-256
_VAULT_IV_LENGTH = 12  # AES-GCM standard nonce size


def _vault_require_crypto():
    if AESGCM is None:
        raise MCPToolError(
            "The 'cryptography' package is required for vault operations. "
            "Install it with: pip install cryptography"
        )


def _vault_password_hash(master_password: str) -> str:
    """Reproduce the frontend's SHA-256(hex) preprocessing of the raw master password."""
    import hashlib
    return hashlib.sha256(master_password.encode("utf-8")).hexdigest()


def _vault_derive_key(master_password_hash: str, salt_b64: str) -> bytes:
    """Derive the AES-256 vault key via PBKDF2-HMAC-SHA256 (100k iterations)."""
    import hashlib
    salt = base64.b64decode(salt_b64)
    return hashlib.pbkdf2_hmac(
        "sha256", master_password_hash.encode("utf-8"), salt, _VAULT_PBKDF2_ITERATIONS, dklen=_VAULT_KEY_LENGTH
    )


def _vault_describe_auth_error(error: MCPToolError, what: str) -> MCPToolError:
    """Turn a 401 from a vault GET into a message that names the real cause.

    Two failures wear the same status code:
      1. Spring Security rejecting the request before the controller runs, because
         this MCP session has no/invalid/expired JWT. That answer always carries a
         JSON body ({"message": ...} or {"error": ...}).
      2. A vault endpoint answering 401 itself, which it does with an empty body.
    Collapsing both into "incorrect master password" sends people hunting a wrong
    password when the session is simply not logged in.
    """
    if error.status_code == 401 and error.details:
        return MCPToolError(
            "Not authenticated with the Wiki4AI backend (missing, invalid or expired "
            "JWT token for this MCP session) while trying to " + what + ". "
            "Backend said: " + str(error.details)
        )
    return error


def _vault_v2_params() -> dict:
    """GET /vault/v2/params: salt, KDF, sealed DEK and key fingerprint."""
    try:
        params = _api_request("GET", "/v1/vault/v2/params")
    except MCPToolError as e:
        raise _vault_describe_auth_error(e, "read the vault v2 parameters") from e
    if not isinstance(params, dict):
        raise MCPToolError("GET /vault/v2/params returned an unexpected response")
    return params


def _vault_v1_salt() -> Optional[str]:
    """The v1 encryption salt, or None when this user's vault predates salt syncing.

    Still needed to READ v1 rows while the migration runs. Not needed to write
    them: MCP writes v2.
    """
    try:
        response = _api_request("GET", "/v1/vault/master-password/salt")
    except MCPToolError as e:
        if e.status_code == 404:
            return None
        raise
    return response.get("salt") if isinstance(response, dict) else None


def _vault_current_user_id() -> int:
    """The caller's user id, which is a component of the v2 AAD.

    The AAD binds a ciphertext to its owner, so a client has to know who it is
    before it can open its own rows. The JWT already says so; GET /auth/me is how
    the frontend learns the same thing.
    """
    try:
        profile = _api_request("GET", "/v1/auth/me")
    except MCPToolError as e:
        raise _vault_describe_auth_error(e, "read the current user profile") from e
    user_id = profile.get("id") if isinstance(profile, dict) else None
    if not isinstance(user_id, int):
        raise MCPToolError(
            "Could not read the current user's id from GET /auth/me, and the vault v2 "
            "AAD needs it to open an entry. This MCP session is probably not "
            "authenticated with a valid JWT token."
        )
    return user_id


def _vault_verify_v1_password(v1_key: Optional[bytes]) -> None:
    """Check the master password against a v1 row, for a vault with no v2 key.

    A vault initialised for v2 authenticates by unwrapping its DEK, and the GCM
    tag is the check. Before that there is no sealed key to open, so the only
    local check left is decrypting something the password already protects - the
    same thing the frontend does on that path.

    POST /vault/master-password/verify is deliberately not called: it takes h, and
    a server holding h plus the salt can derive K1 and read every v1 row it stores.
    """
    if v1_key is None:
        raise MCPToolError(
            "This vault has no vault v2 key and no v1 encryption salt stored for this "
            "user, so the master password cannot be checked locally. Open the vault "
            "once in the webui (Vault page) to initialise its v2 key."
        )

    entries = _api_request("GET", "/v1/vault/entries")
    candidates = [
        entry
        for entry in (entries if isinstance(entries, list) else [])
        if (entry.get("cryptoVersion") or 1) != 2
        and (entry.get("passwordEncrypted") or {}).get("ciphertext")
    ]
    if not candidates:
        raise MCPToolError(
            "This vault has no vault v2 key and no v1 entry to check the master "
            "password against. Open the vault once in the webui (Vault page) to "
            "initialise its v2 key - MCP writes v2, and a v2 write needs that key."
        )
    for entry in candidates:
        if _vault_decrypt_field(entry["passwordEncrypted"], v1_key) is not None:
            return
    raise MCPToolError(
        "Incorrect vault master password. If the password is right, these rows may be "
        "encrypted with a v1 salt other than the one the server stores: v1 preferred a "
        "salt from browser storage, so a browser whose copy disagreed wrote rows only "
        "it can open. Re-open the vault in that browser."
    )


# ─── Vault: per-session key cache (WIKI4AI-203) ──────────────────────────────
#
# 600k PBKDF2 iterations is the price of the server never learning the password,
# and it should be paid once per session, not once per tool call. The cache holds
# the already-unwrapped DEK (and the derived v1 key) in this process only.
#
# Rules this cache must never break:
#   * A cache key carries the SHA-256 of the master password as an in-process
#     identifier, plus the server's key_id and the exact wrappedKey the DEK was
#     unwrapped from. Neither the password, nor the DEK, nor the KEK ever goes
#     into a log, an error message, or tool output.
#   * A different password is a different key, so a wrong or changed master
#     password can never hit an entry derived from another one. A re-wrapped
#     DEK (master password change) changes the wrappedKey, which changes the
#     cache key: the old entry is unreachable the moment the server re-seals.
#   * Entries expire after a TTL and are dropped when an unwrap fails, so the
#     cache is a speed-up with a bounded lifetime, not a permanent key store.

import time as _vault_time

_VAULT_KEY_CACHE_TTL_SECONDS = 900.0
_VAULT_KEY_CACHE_MAX_ENTRIES = 32
_vault_key_cache: dict = {}  # cache key -> (monotonic stored_at, key material)


def _vault_key_cache_get(key: tuple):
    """Cached key material for `key`, or None when absent or past its TTL."""
    entry = _vault_key_cache.get(key)
    if entry is None:
        return None
    stored_at, value = entry
    if _vault_time.monotonic() - stored_at > _VAULT_KEY_CACHE_TTL_SECONDS:
        del _vault_key_cache[key]
        return None
    return value


def _vault_key_cache_put(key: tuple, value) -> None:
    """Store key material for at most TTL_SECONDS, evicting stale entries first."""
    now = _vault_time.monotonic()
    if len(_vault_key_cache) >= _VAULT_KEY_CACHE_MAX_ENTRIES:
        for stale in [k for k, (t, _) in _vault_key_cache.items()
                      if now - t > _VAULT_KEY_CACHE_TTL_SECONDS]:
            del _vault_key_cache[stale]
        while len(_vault_key_cache) >= _VAULT_KEY_CACHE_MAX_ENTRIES:
            _vault_key_cache.pop(next(iter(_vault_key_cache)))
    _vault_key_cache[key] = (now, value)


def _vault_key_cache_clear() -> None:
    """Explicitly discard every cached vault key (password change, logout, tests)."""
    _vault_key_cache.clear()


def _vault_key_cache_drop_user(user_id: int) -> None:
    """Drop this user's cached v2 entries; called when an unwrap fails."""
    for stale in [k for k in _vault_key_cache if k[0] == "v2" and k[1] == user_id]:
        del _vault_key_cache[stale]


def _vault_get_context(master_password: str) -> dict:
    """The keys that open this user's vault rows: the v2 DEK and/or the v1 key.

    `crypto_version` is a per-row column, so one vault is legitimately a mix of v1
    and v2 rows for as long as the migration runs. The row decides which key opens
    it, which is why both are resolved here.

    Nothing here sends the master password or h to the backend:

      * v2 - the KEK comes from the raw password, and the GCM tag on the wrapped
        DEK is the password check.
      * v1 - K1 comes from an h computed locally, and the password is checked by
        decrypting a row instead of asking the server.

    Raises MCPToolError with an actionable message when the vault has no key this
    client can reach, or when the master password is wrong.

    The expensive derivations are cached per session (see the key cache above),
    keyed so that only this exact password against this exact sealed key can hit
    them; the server round trips and the password check stay per call.
    """
    if not master_password:
        raise MCPToolError("master_password is required for this operation")

    # The password's SHA-256 is an in-process cache tag only; it never goes
    # on the wire (that is the D2b rule) and never into an error message.
    pw_tag = _vault_password_hash(master_password)

    params = _vault_v2_params()
    user_id = _vault_current_user_id()

    v2 = None
    if params.get("initialized") and params.get("salt") and params.get("wrappedKey"):
        iterations, key_bytes = _vault_v2_parse_kdf(params.get("kdf"))
        key_id = params.get("keyId")
        cache_key = ("v2", user_id, key_id, params["wrappedKey"], pw_tag) if key_id else None
        dek = _vault_key_cache_get(cache_key) if cache_key else None
        if dek is None:
            kek = _vault_derive_kek(master_password, params["salt"], iterations, key_bytes)
            dek = _vault_unwrap_dek(kek, params["wrappedKey"])
            if dek is None:
                # The tag is the verifier: a KEK derived from the wrong password opens
                # nothing, and there is nothing else in the vault that would either.
                _vault_key_cache_drop_user(user_id)
                raise MCPToolError("Incorrect vault master password")
            if cache_key:
                _vault_key_cache_put(cache_key, dek)
        v2 = {"dek": dek, "key_id": key_id or _vault_fingerprint(dek)}

    salt_b64 = _vault_v1_salt()
    if salt_b64:
        v1_cache_key = ("v1", salt_b64, pw_tag)
        v1_key = _vault_key_cache_get(v1_cache_key)
        if v1_key is None:
            v1_key = _vault_derive_key(pw_tag, salt_b64)
            _vault_key_cache_put(v1_cache_key, v1_key)
    else:
        v1_key = None

    if v2 is None:
        _vault_verify_v1_password(v1_key)

    return {"user_id": user_id, "v2": v2, "v1_key": v1_key}


def _vault_encrypt_field(value: str, key: bytes, iv: bytes) -> dict:
    """Encrypt one vault field value into the wire format the backend expects: {ciphertext, iv} (Base64)."""
    _vault_require_crypto()
    plaintext = _vault_field_plaintext(value)
    ciphertext = AESGCM(key).encrypt(iv, plaintext, None)
    return {
        "ciphertext": base64.b64encode(ciphertext).decode("ascii"),
        "iv": base64.b64encode(iv).decode("ascii"),
    }


def _vault_decrypt_field(field: Optional[dict], key: bytes) -> Optional[str]:
    """Decrypt one vault field. Returns None if the field is absent or fails to decrypt."""
    if not field or not field.get("ciphertext") or not field.get("iv"):
        return None
    _vault_require_crypto()
    try:
        ciphertext = base64.b64decode(field["ciphertext"])
        iv = base64.b64decode(field["iv"])
        plaintext = AESGCM(key).decrypt(iv, ciphertext, None)
        return _vault_field_text(plaintext)
    except Exception:
        return None


# ─── Vault v2: the plaintext encoding ────────────────────────────────────────
#
# v1 and v2 both store `JSON.stringify(value)` as the plaintext bytes. v2 keeps
# the wrapper rather than switching to a bare UTF-8 string for one reason: the
# migration has to prove it moved the bytes unchanged, and re-serialising does
# not give the same bytes for every value. So this has to be JSON.stringify,
# not json.dumps - the two differ:
#
#   * json.dumps defaults to ensure_ascii=True, which writes "é" as "\u00e9" -
#     the same characters, different bytes, and a row the browser reads as
#     something else than it wrote.
#   * json.dumps(ensure_ascii=False) leaves a lone surrogate as the character
#     itself, which UTF-8 cannot encode at all. JSON.stringify (ES2019
#     well-formed stringification) escapes it as "\udXXX", so it survives.
#
# Everything else - the short escapes for \b \f \n \r \t, \u00XX for the other
# control characters, DEL and U+2028 left raw - json.dumps(ensure_ascii=False)
# already agrees with JSON.stringify about, so only the surrogate case needs
# handling here. tests/fixtures/vault_v2_golden.json pins the result for both
# languages.

_VAULT_JSON_ESCAPES = {
    '"': '\\"',
    "\\": "\\\\",
    "\b": "\\b",
    "\f": "\\f",
    "\n": "\\n",
    "\r": "\\r",
    "\t": "\\t",
}


def _vault_json_string(value: str) -> str:
    """JSON.stringify for a single string, character for character."""
    out = ['"']
    for char in value:
        code = ord(char)
        replacement = _VAULT_JSON_ESCAPES.get(char)
        if replacement is not None:
            out.append(replacement)
        elif code < 0x20:
            out.append("\\u%04x" % code)
        elif 0xD800 <= code <= 0xDFFF:
            # A lone surrogate: UTF-16 half a pair that never got its partner.
            # Well-formed JSON.stringify escapes exactly these.
            out.append("\\u%04x" % code)
        else:
            out.append(char)
    out.append('"')
    return "".join(out)


def _vault_field_plaintext(value: str) -> bytes:
    """The exact bytes v1 and v2 store for a field value."""
    return _vault_json_string(value).encode("utf-8")


def _vault_field_text(plaintext: bytes) -> str:
    """Mirror of the frontend's decodeFieldText: bytes to displayable text.

    Lossy on purpose, in the same place the browser is lossy: TextDecoder
    replaces ill-formed UTF-8 with U+FFFD rather than failing, and a value that
    is not JSON is shown as-is instead of being dropped.
    """
    try:
        text = plaintext.decode("utf-8")
    except UnicodeDecodeError:
        text = plaintext.decode("utf-8", errors="replace")
    try:
        parsed = _vault_json.loads(text)
    except ValueError:
        return text
    return parsed if isinstance(parsed, str) else text


# ─── Vault v2: key hierarchy, AAD, field format ──────────────────────────────
#
# Transcription of frontend/src/services/vaultCrypto.ts. That module is the
# definition; this one follows it.

_VAULT_V2_AAD_DOMAIN = "w4ai-vault"
_VAULT_V2_AAD_VERSION = "2"
_VAULT_V2_DEK_BYTES = 32
# Fallback if the server ever omits `kdf`; the server's stored value wins, so
# raising the work factor later does not strand this client.
_VAULT_V2_DEFAULT_ITERATIONS = 600_000
_VAULT_V2_DEFAULT_KEY_BYTES = 32


def _vault_v2_parse_kdf(kdf_json: Optional[str]) -> tuple:
    """Read (iterations, key_bytes) out of the server's kdf JSON.

    Mirrors parseV2KdfParams: an unparseable value falls back to the known
    default instead of failing an unlock.
    """
    iterations = _VAULT_V2_DEFAULT_ITERATIONS
    key_bytes = _VAULT_V2_DEFAULT_KEY_BYTES
    if not kdf_json:
        return iterations, key_bytes
    try:
        parsed = _vault_json.loads(kdf_json)
    except ValueError:
        return iterations, key_bytes
    if not isinstance(parsed, dict):
        return iterations, key_bytes
    iter_value = parsed.get("iter")
    if isinstance(iter_value, int) and iter_value > 0:
        iterations = iter_value
    bits = parsed.get("dkLen")
    if isinstance(bits, int) and bits > 0:
        key_bytes = bits // 8
    return iterations, key_bytes


def _vault_derive_kek(raw_password: str, salt_b64: str, iterations: int, key_bytes: int) -> bytes:
    """KEK = PBKDF2-HMAC-SHA256(raw password, server salt, iterations).

    The raw password, not h. That single input is the difference between v1 and
    v2: the server stores the salt, so with h it could derive the key itself.
    """
    salt = base64.b64decode(salt_b64)
    return _vault_hashlib.pbkdf2_hmac(
        "sha256", raw_password.encode("utf-8"), salt, iterations, dklen=key_bytes
    )


def _vault_fingerprint(key: bytes) -> str:
    """key_id = hex(SHA-256(key)), 64 lowercase hex characters. Not a secret."""
    return _vault_hashlib.sha256(key).hexdigest()


def _vault_wrap_dek(kek: bytes, dek: bytes, iv: Optional[bytes] = None) -> str:
    """Seal the DEK under the KEK: base64(iv(12) || ciphertext || tag).

    No AAD here, unlike the entry fields: this blob is the only thing the KEK
    ever encrypts and it lives in its own column.
    """
    _vault_require_crypto()
    iv = iv or _vault_secrets.token_bytes(_VAULT_IV_LENGTH)
    sealed = AESGCM(kek).encrypt(iv, dek, None)
    return base64.b64encode(iv + sealed).decode("ascii")


def _vault_unwrap_dek(kek: bytes, wrapped_b64: str) -> Optional[bytes]:
    """Open the sealed DEK, or None.

    None is the password check: if the KEK derived from this password cannot
    open the wrapped key, the password is wrong and nothing else would decrypt
    either. There is no separate verifier to ask.
    """
    _vault_require_crypto()
    try:
        packed = base64.b64decode(wrapped_b64, validate=True)
    except Exception:
        return None
    if len(packed) <= _VAULT_IV_LENGTH:
        return None
    try:
        dek = AESGCM(kek).decrypt(packed[:_VAULT_IV_LENGTH], packed[_VAULT_IV_LENGTH:], None)
    except Exception:
        return None
    return dek if len(dek) == _VAULT_V2_DEK_BYTES else None


def _vault_v2_aad(user_id: int, entry_uuid: str, field: str, key_id: str) -> bytes:
    """AAD = "w4ai-vault" | 2 | user_id | entry_uuid | field | key_id, NUL-separated.

    Binds a ciphertext to its row, its user, its field and its key, so moving a
    password blob into another entry or another field fails the tag instead of
    silently showing someone else's secret.
    """
    parts = [
        _VAULT_V2_AAD_DOMAIN,
        _VAULT_V2_AAD_VERSION,
        str(user_id),
        entry_uuid.lower(),
        field,
        key_id,
    ]
    return "\u0000".join(parts).encode("utf-8")


def _vault_encrypt_v2_field(
    value: str,
    dek: bytes,
    user_id: int,
    entry_uuid: str,
    field: str,
    key_id: str,
    iv: Optional[bytes] = None,
) -> str:
    """Seal one field under the DEK, with its own IV and its own AAD."""
    _vault_require_crypto()
    iv = iv or _vault_secrets.token_bytes(_VAULT_IV_LENGTH)
    sealed = AESGCM(dek).encrypt(
        iv, _vault_field_plaintext(value), _vault_v2_aad(user_id, entry_uuid, field, key_id)
    )
    return base64.b64encode(iv + sealed).decode("ascii")


def _vault_decrypt_v2_field(
    packed_b64: Optional[str], dek: bytes, user_id: int, entry_uuid: str, field: str, key_id: str
) -> Optional[str]:
    """Open one v2 field. None covers absent, unparseable and tag-mismatch alike."""
    if not packed_b64:
        return None
    _vault_require_crypto()
    try:
        packed = base64.b64decode(packed_b64, validate=True)
    except Exception:
        return None
    if len(packed) <= _VAULT_IV_LENGTH:
        return None
    try:
        plaintext = AESGCM(dek).decrypt(
            packed[:_VAULT_IV_LENGTH],
            packed[_VAULT_IV_LENGTH:],
            _vault_v2_aad(user_id, entry_uuid, field, key_id),
        )
    except Exception:
        return None
    return _vault_field_text(plaintext)


def _vault_new_entry_uuid() -> str:
    """A client-side uuid for a row that has no id before the INSERT.

    The v2 AAD is computed before the encryption, so the row identity has to
    exist before the row does. Lowercase, hyphenated - the form the backend
    parses and the frontend generates.
    """
    return str(_vault_uuid.uuid4())

# Which column holds each field, per crypto version. A row's `crypto_version`
# picks the pair; nothing else gets to guess.
_VAULT_V1_COLUMNS = {
    "username": "usernameEncrypted",
    "password": "passwordEncrypted",
    "notes": "notesEncrypted",
}
_VAULT_V2_COLUMNS = {
    "username": "usernameV2",
    "password": "passwordV2",
    "notes": "notesV2",
}

# A field is in exactly one of these three states, and conflating the first two
# is the bug this module is here to fix: "no ciphertext" and "ciphertext I could
# not open" both used to come back as None, and the update path then omitted the
# field, and the backend's full-snapshot PUT read an omitted field as "cleared".
# That is how editing a password through MCP deleted the user's notes.
_VAULT_FIELD_ABSENT = "absent"
_VAULT_FIELD_READABLE = "readable"
_VAULT_FIELD_UNREADABLE = "unreadable"


def _vault_row_is_v2(entry: dict) -> bool:
    """Whether this row's secrets live in the v2 columns."""
    return (entry.get("cryptoVersion") or 1) == 2


def _vault_read_field(entry: dict, field: str, ctx: dict) -> tuple:
    """Open one field of one row, and say honestly whether it could be opened.

    Returns ``(value, status)``:

      * ``(_VAULT_FIELD_ABSENT, "absent")`` - the row holds no ciphertext for this
        field, so the value really is empty.
      * ``(value, "readable")`` - these bytes opened under this row's key.
      * ``(None, "unreadable")`` - there IS a ciphertext and this client cannot
        open it: a v2 row with no v2 key, or a v1 row written under a salt this
        client never saw (v1 took its salt from browser storage first).

    The third state is not a value and must never be turned into one.
    """
    if _vault_row_is_v2(entry):
        packed = entry.get(_VAULT_V2_COLUMNS[field])
        if not packed:
            return None, _VAULT_FIELD_ABSENT
        v2 = ctx.get("v2")
        entry_uuid = entry.get("entryUuid")
        key_id = entry.get("keyId")
        if not v2 or not entry_uuid or not key_id:
            return None, _VAULT_FIELD_UNREADABLE
        value = _vault_decrypt_v2_field(
            packed, v2["dek"], ctx["user_id"], entry_uuid, field, key_id
        )
        return (value, _VAULT_FIELD_READABLE) if value is not None else (None, _VAULT_FIELD_UNREADABLE)

    blob = entry.get(_VAULT_V1_COLUMNS[field])
    if not blob or not blob.get("ciphertext"):
        return None, _VAULT_FIELD_ABSENT
    key = ctx.get("v1_key")
    if key is None:
        return None, _VAULT_FIELD_UNREADABLE
    value = _vault_decrypt_field(blob, key)
    return (value, _VAULT_FIELD_READABLE) if value is not None else (None, _VAULT_FIELD_UNREADABLE)


def _vault_unreadable_reason(entry: dict, ctx: dict) -> str:
    """Why a row could not be opened, in as many words as the state actually says."""
    if _vault_row_is_v2(entry):
        if not ctx.get("v2"):
            return (
                "this entry is encrypted with vault crypto v2 and this vault has no "
                "v2 key yet - open it in the webui (Vault page) to initialise one"
            )
        if not entry.get("entryUuid") or not entry.get("keyId"):
            return "this entry is missing the row identity its v2 ciphertext is sealed to"
        return (
            "this entry's v2 ciphertext did not open under this vault's v2 key - it "
            "was sealed under a different key"
        )
    if ctx.get("v1_key") is None:
        return "this entry is encrypted with vault crypto v1 and no v1 salt is stored for this user"
    return (
        "this entry's v1 ciphertext did not open with this master password and the "
        "server's v1 salt - v1 rows may have been written with a salt that only lived "
        "in another browser's storage"
    )


def _vault_entry_metadata(entry: dict) -> dict:
    """Metadata-only view of a vault entry (no decryption - these fields are plaintext on the backend)."""
    return {
        "id": entry.get("id"),
        "title": entry.get("title"),
        "url": entry.get("url"),
        "groupPath": entry.get("groupPath"),
        # Which columns hold this row's secrets. Useful before unlocking: a v2 row
        # needs the v2 key, a v1 row the v1 salt, and a mixed vault needs both.
        "cryptoVersion": entry.get("cryptoVersion") or 1,
        "createdAt": entry.get("createdAt"),
        "updatedAt": entry.get("updatedAt"),
    }


def _vault_decrypt_entry(entry: dict, ctx: dict) -> dict:
    """Full decrypted view of a vault entry, in whichever format that row is in.

    `isReadable` is a state, not a string. The webui used to put the literal
    '[decryption failed]' in the password field, the edit form prefilled it, and
    saving wrote it back as the user's new password - a failed read became a
    write. A flag cannot be saved by accident.
    """
    view = _vault_entry_metadata(entry)
    view["entryUuid"] = entry.get("entryUuid")
    for field in ("username", "password", "notes"):
        value, status = _vault_read_field(entry, field, ctx)
        view[field] = value if status == _VAULT_FIELD_READABLE else None
    view["isReadable"] = view["password"] is not None
    if not view["isReadable"]:
        view["warning"] = "Could not open this entry's secrets: " + _vault_unreadable_reason(entry, ctx)
    return view


# ─── Vault v2 writes ─────────────────────────────────────────────────────────
#
# The backend's create/update takes a FULL SNAPSHOT of the entry: an omitted
# encrypted field is not "left alone", it is cleared. So a partial edit has to
# carry the other fields over, and the old code carried them over by decrypting
# and re-encrypting - which silently dropped any field it could not decrypt, and
# wrote the result back as v1 under the v1 key even on a v2 row. Both failures
# destroyed data the user never touched.
#
# Two rules decide every write here:
#   I1 - a v2 row is never written with v1 bytes.
#   I2 - a v2 row is never re-sealed under a different key.
# and one rule keeps the user's data:
#   a field this client cannot open is an ERROR, never an empty value.


def _vault_unreadable_fields(entry: dict, ctx: dict, values: dict) -> list:
    """Every field this write would silently lose, named before anything is sent.

    Only the fields the caller did NOT supply can be lost: a supplied value
    replaces whatever was there. Checking all three up front means one error that
    lists them all, rather than one per retry.
    """
    blocked = []
    for field in ("username", "password", "notes"):
        if values.get(field) is not None:
            continue
        if _vault_read_field(entry, field, ctx)[1] == _VAULT_FIELD_UNREADABLE:
            blocked.append(field)
    return blocked


def _vault_unreadable_write_error(entry: dict, fields: list, ctx: dict) -> MCPToolError:
    """Why refusing the write beats dropping the field."""
    listed = ", ".join(fields)
    plural = "s" if len(fields) > 1 else ""
    return MCPToolError(
        f"Refusing to update entry {entry.get('id')}: its {listed} field{plural} "
        f"{'are' if len(fields) > 1 else 'is'} encrypted and could not be opened "
        f"({_vault_unreadable_reason(entry, ctx)}). The update endpoint replaces the "
        f"whole entry, so leaving {'them' if len(fields) > 1 else 'it'} out would "
        f"clear {'them' if len(fields) > 1 else 'it'} rather than keep {'them' if len(fields) > 1 else 'it'}. "
        "Pass an explicit value for each, or fix the key first - nothing was written."
    )


def _vault_merged_value(entry: Optional[dict], field: str, ctx: dict, new_value: Optional[str]) -> Optional[str]:
    """Resolve one field of a write: an explicit value wins, otherwise the row's own.

    Raises when the row's own value exists but cannot be opened, because the only
    other options are writing an empty value over it (data loss) or lying about
    having kept it.
    """
    if new_value is not None:
        return new_value
    if entry is None:
        return None
    value, status = _vault_read_field(entry, field, ctx)
    if status == _VAULT_FIELD_UNREADABLE:
        raise _vault_unreadable_write_error(entry, [field], ctx)
    return value


def _vault_v2_write_body(
    meta: dict, values: dict, ctx: dict, entry_uuid: str, current: Optional[dict] = None
) -> dict:
    """Seal a full-snapshot write into the v2 columns.

    `values` maps username/password/notes to a new value, to None (keep what the
    row holds) or to "" (clear it - the frontend omits empty fields too, and the
    backend writes NULL for an absent column).

    A field that is being kept on a row that is ALREADY v2 under this vault's key
    is carried over byte for byte instead of decrypted and re-encrypted: the AAD
    names the same row, user, field and key, so the existing blob is still valid.
    Nothing can be lost in a translation that never happens, and a field the user
    did not touch keeps its exact bytes.
    """
    v2 = ctx["v2"]
    key_id = v2["key_id"]
    carry_existing = (
        current is not None
        and _vault_row_is_v2(current)
        and current.get("entryUuid") == entry_uuid
        and (current.get("keyId") or key_id) == key_id
    )

    body = dict(meta)
    body.update({"cryptoVersion": 2, "keyId": key_id, "entryUuid": entry_uuid})

    for field in ("username", "password", "notes"):
        new_value = values.get(field)
        if new_value is None and carry_existing:
            existing = current.get(_VAULT_V2_COLUMNS[field])
            if existing:
                body[_VAULT_V2_COLUMNS[field]] = existing
                continue
        merged = _vault_merged_value(current, field, ctx, new_value)
        if not merged:
            continue
        body[_VAULT_V2_COLUMNS[field]] = _vault_encrypt_v2_field(
            merged, v2["dek"], ctx["user_id"], entry_uuid, field, key_id
        )

    if not body.get(_VAULT_V2_COLUMNS["password"]):
        raise MCPToolError(
            "This entry has no password to preserve - a password value is required. "
            "Nothing was written."
        )
    return body


def _vault_v1_write_body(meta: dict, values: dict, ctx: dict, current: Optional[dict] = None) -> dict:
    """The legacy write, for a vault that has no v2 key yet.

    Once a vault has a v2 key the backend refuses a v1-shaped write outright (409),
    and this module never produces one: it would be a row its owner cannot read.
    The v1 columns share a single IV per row, so all three fields are encrypted
    with the same one.
    """
    key = ctx.get("v1_key")
    if key is None:
        raise MCPToolError(
            "This vault has no v2 key and no v1 salt, so there is nothing to write "
            "with. Open the vault once in the webui (Vault page)."
        )

    iv = _vault_secrets.token_bytes(_VAULT_IV_LENGTH)
    body = dict(meta)
    for field in ("username", "password", "notes"):
        merged = _vault_merged_value(current, field, ctx, values.get(field))
        if not merged:
            continue
        body[_VAULT_V1_COLUMNS[field]] = _vault_encrypt_field(merged, key, iv)

    if not body.get(_VAULT_V1_COLUMNS["password"]):
        raise MCPToolError(
            "This entry has no password to preserve - a password value is required. "
            "Nothing was written."
        )
    return body


def _vault_write_body(
    meta: dict, values: dict, ctx: dict, current: Optional[dict] = None, entry_uuid: Optional[str] = None
) -> dict:
    """Build the request body for a create or an update, in the only format MCP writes.

    v2 whenever this vault has a v2 key - including for a row that is still v1,
    which the backend converts in the same write. v1 only for a vault that has no
    v2 key at all, where v1 is the format its owner reads.
    """
    if current is not None:
        blocked = _vault_unreadable_fields(current, ctx, values)
        if blocked:
            raise _vault_unreadable_write_error(current, blocked, ctx)

    if ctx.get("v2"):
        return _vault_v2_write_body(
            meta, values, ctx, entry_uuid or _vault_new_entry_uuid(), current
        )
    return _vault_v1_write_body(meta, values, ctx, current)


# ─── WIKI4AI-242: secrets inside the encrypted `notes` field ─────────────────
#
# The card is not about forbidding notes. It is guidance: when an entry is saved
# with a password or token inside its notes, the caller is told about it (kind +
# position, never the value) and offered the split into separate entries.
#
# The WIKI4AI-234 guard cannot see vault notes at all - the backend only ever
# stores ciphertext, so the plaintext of `notes` exists only here, in the client
# that encrypts it (and in the browser). That is why this guidance lives in the
# MCP layer: it is the only server-side-adjacent place where the notes text is
# readable at all. The 234 guard stays exactly as it is; this only reads.
#
# Two hard rules, both inherited from 234:
#   * a finding is (kind, position) - the matched value never enters the
#     response, a log line or the scan report;
#   * the split suggestion never routes a value through url or groupPath, the
#     two vault columns the backend stores in plaintext.

import math as _vault_math
import re as _vault_notes_re

# The same four formats as SecretGuardService.FORMAT_RULES (234), with the same
# kind names - an agent that met the 422 there recognises the finding here.
_VAULT_NOTES_FORMAT_RULES = (
    ("w4a-agent-token", r"w4a_[A-Za-z0-9_\-]{16,}"),
    ("gitlab-pat", r"glpat-[A-Za-z0-9_\-]{16,}"),
    ("jwt", r"eyJ[A-Za-z0-9_\-]{8,}\.[A-Za-z0-9_\-]{8,}\.[A-Za-z0-9_\-]{8,}"),
    ("private-key-block", r"-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----"),
)

# "user / heslo", "login/password" - a pair header means a credential list follows.
_VAULT_NOTES_PAIR_RE = _vault_notes_re.compile(
    r"(?i)\b(user|uzivatel|login|account|username)\b\s*[/|]\s*(heslo|password|passwd|pass)\b")

# "heslo: <value>", "password = <value>", "api_key: <value>". The value is only
# a finding when it is password-SHAPED (234's candidate filter, same reasoning):
# prose like "password reset" stays quiet, because a rule that fires on prose is
# a false alarm the next agent learns to route around, and then the rule dies.
_VAULT_NOTES_LABELED_RE = _vault_notes_re.compile(
    r"(?i)\b(heslo|pr[ií]stupov[eé] heslo|password|passwd|token|api[\s_\-]?key|secret)\b"
    r"\s*[:=]?\s*([A-Za-z0-9+/_\-]{6,128})")

# High-entropy blob, base64-shaped. Hex runs and UUIDs stay under the bar on
# purpose - they are identifiers, not secrets (random hex caps at 4.0 bits/char).
_VAULT_NOTES_ENTROPY_RE = _vault_notes_re.compile(r"[A-Za-z0-9+/=_\-]{16,128}")
_VAULT_NOTES_ENTROPY_BITS = 4.2


def _vault_notes_password_shaped(value: str) -> bool:
    """234's shape filter: a letter, and a digit or mixed case."""
    lower = any(c.islower() for c in value)
    upper = any(c.isupper() for c in value)
    digit = any(c.isdigit() for c in value)
    return (lower or upper) and (digit or (lower and upper))


def _vault_notes_strict_shape(value: str) -> bool:
    """Stricter shape for a label whose value is only whitespace-separated:
    three classes, >=8. Keeps "token WIKI4AI-242" (no lowercase) quiet."""
    return (len(value) >= 8
            and any(c.islower() for c in value)
            and any(c.isupper() for c in value)
            and any(c.isdigit() for c in value))


def _vault_notes_entropy(token: str) -> float:
    counts: dict = {}
    for ch in token:
        counts[ch] = counts.get(ch, 0) + 1
    n = len(token)
    return -sum((k / n) * _vault_math.log2(k / n) for k in counts.values())


def _vault_notes_findings(text: Optional[str]) -> list:
    """Kind + position of anything secret-shaped in a notes text. Never the value.

    One finding per kind (first occurrence), like the 234 guard: the point is to
    tell the user WHERE to look, not to enumerate every character.
    """
    if not text:
        return []
    findings: list = []
    seen: set = set()

    def add(kind: str, position: int) -> None:
        if kind not in seen:
            seen.add(kind)
            findings.append({"kind": kind, "location": f"notes character {position}"})

    for kind, pattern in _VAULT_NOTES_FORMAT_RULES:
        m = _vault_notes_re.search(pattern, text)
        if m:
            add(kind, m.start())

    m = _VAULT_NOTES_PAIR_RE.search(text)
    if m:
        add("credential-pair", m.start())

    for m in _VAULT_NOTES_LABELED_RE.finditer(text):
        value = m.group(2)
        separated = ":" in m.group(0) or "=" in m.group(0)
        if (separated and _vault_notes_password_shaped(value)) or (
                not separated and _vault_notes_strict_shape(value)):
            add("labeled-secret", m.start())
            break

    for m in _VAULT_NOTES_ENTROPY_RE.finditer(text):
        token = m.group(0)
        three_classes = (any(c.islower() for c in token)
                         and any(c.isupper() for c in token)
                         and any(c.isdigit() for c in token))
        if three_classes and _vault_notes_entropy(token) >= _VAULT_NOTES_ENTROPY_BITS:
            add("high-entropy-token", m.start())
            break

    return findings


_VAULT_NOTES_SPLIT_SUGGESTION = {
    "action": "Presunúť do nového záznamu - move each secret into its own vault entry",
    "how": [
        "Create one entry per secret with vault_create_entry: the secret goes into the password field, notes keeps only non-secret context.",
        "Reference the original entry by id/title in the new entry's notes (the link back) - a reference, never the secret value.",
        "Then vault_update_entry on the original entry with notes stripped of the secret lines.",
    ],
    "never": [
        "Never copy a secret value into url or groupPath - the backend stores those two columns in plaintext.",
        "Never paste the secret value into the warning, a log line, a comment or a report - findings carry kind and position only.",
    ],
}


def _vault_notes_secret_warning(notes: Optional[str]) -> Optional[dict]:
    """The save-time warning: None when the notes text holds nothing secret-shaped."""
    findings = _vault_notes_findings(notes)
    if not findings:
        return None
    return {
        "field": "notes",
        "findings": findings,
        "message": "The entry was saved, but its notes look like they carry secrets. "
                   "Consider moving each secret into its own entry (values are never echoed here).",
        "suggestion": _VAULT_NOTES_SPLIT_SUGGESTION,
    }


# ─── Vault Tools ──────────────────────────────────────────────────────────────

def vault_status() -> dict:
    """Check whether the current user has a vault master password set up.

    Call this before any other vault_* tool that takes a master_password, so you
    can give the user a clear message instead of a confusing error. MCP tools
    intentionally do NOT create the initial master password - choosing and
    confirming it is a one-time, high-stakes action best done in the webui
    (Vault page -> Set up Vault), which has proper confirm-password UX.

    WIKI4AI-264: for an agent token (w4a_) every vault_* tool below is 403
    VAULT_SCOPE_REQUIRED unless a human issued the token with a vault grant
    ('vault:read:<entryId[,entryId…]>' or 'vault:group:<groupPath>'); a granted
    token sees only the entries its grant names. Vault writes have no scope and
    stay human-only. A human session (web JWT) is unchanged.

    `v2Initialized` says which format this vault is written in: true means every
    write is v2, false means the vault is still v1 and its first unlock in the
    webui will give it a v2 key.

    Returns:
        Dict with "hasMasterPasswordSet" (bool) and "v2Initialized" (bool).
    """
    is_set = _api_request("GET", "/v1/vault/master-password/status")
    params = _vault_v2_params()
    return {
        "hasMasterPasswordSet": bool(is_set),
        "v2Initialized": bool(params.get("initialized")),
    }


def vault_list_entries() -> dict:
    """List all vault entries (metadata only: title, url, group, timestamps).

    Does NOT require the master password and does NOT return usernames/passwords -
    those are end-to-end encrypted and only decrypted by vault_get_entry(). Use
    this to browse/organize entries before fetching a specific one's credentials.

    WIKI4AI-264: an agent token without a vault grant gets 403
    VAULT_SCOPE_REQUIRED; a granted token lists only the entries its grant names.

    Returns:
        Dict {"items": [...]} of dicts with id, title, url, groupPath, createdAt,
        updatedAt. WIKI4AI-265: the MCP protocol requires structured content to
        be an object, so the list travels under `items`.

    Example:
        entries = vault_list_entries()
        # Use entries['items'][0]['id'] with vault_get_entry() to read its credentials
    """
    entries = _api_request("GET", "/v1/vault/entries")
    return {"items": [_vault_entry_metadata(e) for e in entries]}


def vault_search_entries(query: str, group_path: Optional[str] = None) -> dict:
    """Search vault entries by title/URL (metadata only, no master password needed).

    Args:
        query: Search text matched against title and URL (case-insensitive, required).
        group_path: Optional group_path prefix filter (e.g., '/Work').

    WIKI4AI-264: an agent token without a vault grant gets 403
    VAULT_SCOPE_REQUIRED; a granted token searches only within its grant.

    Returns:
        Dict {"items": [...]} of matching entries (metadata only - see
        vault_list_entries). WIKI4AI-265: the MCP protocol requires structured
        content to be an object, so the list travels under `items`.

    Example:
        vault_search_entries("github")
    """
    from urllib.parse import quote_plus as _quote_plus
    params = f"?q={_quote_plus(query)}"
    if group_path:
        params += f"&groupPath={_quote_plus(group_path)}"
    entries = _api_request("GET", f"/v1/vault/search{params}")
    return {"items": [_vault_entry_metadata(e) for e in entries]}


def vault_get_entry(entry_id: int, master_password: str) -> dict:
    """Get a single vault entry WITH its decrypted username/password/notes.

    Requires the vault master password (the same one that unlocks the webui vault).
    It is used locally: v2 rows are opened with the DEK unwrapped from the sealed
    key, v1 rows with a key derived from a locally computed hash. Neither the
    password nor its hash is sent to the backend.

    A row says which format it is in (`crypto_version`), and a vault is a mix of
    both while the migration runs, so this reads either. When the secrets cannot be
    opened, `isReadable` is false and a `warning` says why - the values come back
    null rather than as a placeholder string, because a placeholder can be saved
    back by accident and a flag cannot.

    WIKI4AI-264: an agent token reaches an entry only when its grant names it
    ('vault:read:<entryId>' or a 'vault:group:<groupPath>' covering it); without a
    grant, or for an entry outside it, the backend answers 403
    VAULT_SCOPE_REQUIRED and the read is written to the vault audit.

    Args:
        entry_id: Numeric ID of the entry (from vault_list_entries/vault_search_entries).
        master_password: The vault master password.

    Returns:
        Dict with id, title, url, groupPath, cryptoVersion, entryUuid, username,
        password, notes (plaintext), createdAt, updatedAt, and isReadable
        (+ warning when the secrets could not be opened).

    Example:
        vault_get_entry(42, "my-master-password")
    """
    ctx = _vault_get_context(master_password)
    entry = _api_request("GET", f"/v1/vault/entries/{entry_id}")
    return _vault_decrypt_entry(entry, ctx)


def vault_create_entry(
    title: str,
    password: str,
    master_password: str,
    username: Optional[str] = None,
    notes: Optional[str] = None,
    url: Optional[str] = None,
    group_path: Optional[str] = None,
) -> dict:
    """Add a new password entry to the vault, encrypted client-side (here) before sending.

    The resulting entry is immediately visible and decryptable in the webui vault
    with the same master password - MCP and webui share one vault. Once the vault
    has a v2 key the row is written as v2 (its own IV per field, its AAD naming the
    row); a vault that has no v2 key yet is still written as v1, because that is
    the format its owner reads and the only one the backend accepts for it.

    Args:
        title: Entry title (e.g., "GitHub"), required. Stored in plaintext.
        password: The password to store, required. Encrypted before sending.
        master_password: The vault master password used to derive the encryption key.
        username: Optional username/email for this entry. Encrypted.
        notes: Optional free-text notes. Encrypted.
        url: Optional URL. Stored in PLAINTEXT (used for search/display, not encrypted).
        group_path: Optional folder path (e.g., "/Work"). Stored in PLAINTEXT.

    Returns:
        Dict with id, title, url, groupPath, cryptoVersion, createdAt, updatedAt
        (no plaintext credentials echoed back). WIKI4AI-242 adds `notesSecretWarning`
        when the notes text looks like it carries secrets - findings are kind +
        position only, never the value, plus the split suggestion.

    Example:
        vault_create_entry("GitHub", "s3cr3t!", "my-master-password", username="me@example.com")
    """
    if not password:
        raise MCPToolError("password is required to create a vault entry")

    ctx = _vault_get_context(master_password)
    body = _vault_write_body(
        {"title": title, "url": url, "groupPath": group_path},
        {"username": username, "password": password, "notes": notes},
        ctx,
    )
    created = _api_request("POST", "/v1/vault/entries", body)
    # WIKI4AI-242: the warning rides only on a write that actually succeeded -
    # if the backend refused (422 from the 234 guard, 409, anything), the
    # exception propagates and this function never reports success.
    result = _vault_entry_metadata(created)
    warning = _vault_notes_secret_warning(notes)
    if warning:
        result["notesSecretWarning"] = warning
    return result


def vault_update_entry(
    entry_id: int,
    master_password: str,
    title: Optional[str] = None,
    username: Optional[str] = None,
    password: Optional[str] = None,
    notes: Optional[str] = None,
    url: Optional[str] = None,
    group_path: Optional[str] = None,
) -> dict:
    """Edit an existing vault entry. Only pass the fields you want to change.

    The backend stores a full snapshot per entry (not a diff), so this tool fetches
    the current row first and re-submits the whole thing. What that means in
    practice, and what it used to get wrong:

      * A field left as None keeps its current value. On a v2 row that value is
        carried over byte for byte - not decrypted and re-encrypted - so a field
        you did not touch cannot change.
      * A field whose ciphertext cannot be opened is an ERROR, not an empty value.
        The write is refused and nothing is written. Silently dropping the fields
        this client could not decrypt is how updating a password through MCP used
        to delete the entry's username and notes.
      * Pass "" (empty string) to clear an optional field.
      * A v1 row in a vault that has a v2 key is converted to v2 by this write,
        which the backend does in the same transaction; the result reports
        cryptoVersion 2.

    Args:
        entry_id: Numeric ID of the entry to edit.
        master_password: The vault master password.
        title, username, password, notes, url, group_path: New values (optional).
            Leave as None to keep the entry's current value for that field.

    Returns:
        Dict with id, title, url, groupPath, cryptoVersion, createdAt, updatedAt.
        WIKI4AI-242 adds `notesSecretWarning` when the notes value this write
        stores looks like it carries secrets (kind + position only, never the
        value). A write that does not touch notes gets no warning - existing
        entries are covered by vault_scan_notes_secrets instead.

    Example:
        vault_update_entry(42, "my-master-password", password="new-s3cr3t!")
    """
    ctx = _vault_get_context(master_password)
    current = _api_request("GET", f"/v1/vault/entries/{entry_id}")

    meta = {
        "title": title if title is not None else current.get("title"),
        "url": url if url is not None else current.get("url"),
        "groupPath": group_path if group_path is not None else current.get("groupPath"),
    }
    body = _vault_write_body(
        meta,
        {"username": username, "password": password, "notes": notes},
        ctx,
        current=current,
        # The row's own uuid, whichever version it is in: the v2 AAD is sealed to
        # it, the column is not updatable, and the backend keeps the value it
        # already has on an update. Encrypting with a fresh uuid would produce a
        # row whose own ciphertext nothing can open - including this client.
        entry_uuid=current.get("entryUuid"),
    )

    updated = _api_request("PUT", f"/v1/vault/entries/{entry_id}", body)
    result = _vault_entry_metadata(updated)
    # WIKI4AI-242: only the notes value this write actually stores is scanned;
    # a field carried over byte for byte is untouched, and the scan tool covers
    # what is already in the vault. The warning rides only on a successful write.
    warning = _vault_notes_secret_warning(notes)
    if warning:
        result["notesSecretWarning"] = warning
    return result


def vault_delete_entry(entry_id: int) -> dict:
    """Permanently delete a vault entry. This action is irreversible.

    Does not require the master password (deletion doesn't need decryption).

    Args:
        entry_id: Numeric ID of the entry to delete.

    Returns:
        Confirmation message on success.
    """
    _api_request("DELETE", f"/v1/vault/entries/{entry_id}")
    return {"message": f"Vault entry {entry_id} deleted successfully"}


def vault_scan_notes_secrets(master_password: str) -> dict:
    """WIKI4AI-242: scan every entry's notes for secrets and report WITHOUT values.

    The card's acceptance: existing entries can be re-scanned and what comes back
    is a report that never shows the secret values themselves. Decryption happens
    locally, exactly like vault_get_entry - the backend only ever serves
    ciphertext, so this is the scan of the entries that already exist.

    A finding is kind + position, in the same vocabulary the WIKI4AI-234 guard
    uses (w4a-agent-token, gitlab-pat, jwt, private-key-block) plus the notes
    heuristics (labeled-secret, credential-pair, high-entropy-token). Entries
    whose notes cannot be opened are counted, not guessed at. Nothing is written:
    this tool only reads.

    WIKI4AI-264: for an agent token the scan covers only the entries its vault
    grant names; without a grant the backend answers 403 VAULT_SCOPE_REQUIRED.

    Args:
        master_password: The vault master password.

    Returns:
        Dict with entriesScanned, entriesWithFindings, entriesUnreadable, report
        (entryId, title, groupPath, findings - never notes text or values) and
        the split suggestion.

    Example:
        vault_scan_notes_secrets("my-master-password")
    """
    ctx = _vault_get_context(master_password)
    entries = _api_request("GET", "/v1/vault/entries")
    report: list = []
    unreadable = 0
    for entry in entries:
        value, status = _vault_read_field(entry, "notes", ctx)
        if status == _VAULT_FIELD_UNREADABLE:
            unreadable += 1
            continue
        findings = _vault_notes_findings(value)
        if findings:
            report.append({
                "entryId": entry.get("id"),
                "title": entry.get("title"),
                "groupPath": entry.get("groupPath"),
                "findings": findings,
            })
    return {
        "entriesScanned": len(entries),
        "entriesWithFindings": len(report),
        "entriesUnreadable": unreadable,
        "report": report,
        "valuesShown": False,
        "suggestion": _VAULT_NOTES_SPLIT_SUGGESTION,
    }


# ─── MCP Resources (for agents that support resource reading) ────────────────

@mcp.resource("wiki://{project_slug}/{doc_slug}")
async def get_document_markdown_resource(project_slug: str, doc_slug: str) -> str:
    """Read the raw markdown content of a wiki document.

    This is an MCP Resource that agents can read directly without calling a tool.
    Use this for fast access to document markdown content.

    WORKFLOW — Reading all documents in a project via Resources:
        1. list_documents("servers") → get list of slugs from the tools API
        2. Read wiki://servers/overview → returns raw markdown content directly
    
    Args:
        project_slug: URL-friendly slug of the project (e.g., 'servers', 'overview')
        doc_slug: URL-friendly slug of the document (from list_documents())

    Returns:
        Raw markdown text content of the document

    Example — Agent reads a resource directly:
        # Instead of calling get_document() tool, agent can read:
        wiki://servers/overview  → "# Overview\\n\\nThis is the server documentation..."
        wiki://servers/api-reference  → "## API Endpoints\\n\\nGET /api/v1/..."

    Example — Read all docs in project via resources:
        list_documents("servers")  # → [{"slug": "overview", ...}, {"slug": "api-ref", ...}]
        # Then read each resource: wiki://servers/{slug}
    """
    result = _api_request("GET", f"/v1/projects/{project_slug}/documents/{doc_slug}")
    return result.get("content", "")


@mcp.resource("wiki://{project_slug}/{doc_slug}/html")
async def get_document_html_resource(project_slug: str, doc_slug: str) -> str:
    """Read rendered HTML content of a wiki document.

    This is an MCP Resource that agents can read directly without calling a tool.
    Use this when you need formatted/structured output or extracted links.

    WORKFLOW — Reading documents via HTML Resources:
        1. list_documents("servers") → get list of slugs from the tools API
        2. Read wiki://servers/overview/html → returns rendered HTML + link metadata
    
    Args:
        project_slug: URL-friendly slug of the project (e.g., 'servers', 'overview')
        doc_slug: URL-friendly slug of the document (from list_documents())

    Returns:
        Rendered HTML content string with wiki links resolved as <a> tags

    Example — Agent reads an HTML resource directly:
        # Instead of calling get_document_content() tool, agent can read:
        wiki://servers/overview/html  → "<h1>Overview</h1><p>This is the server documentation...</p>"

    Note: For extracted wiki links and linked document details, use the 
          get_document_content() tool instead.
    """
    result = _api_request("GET", f"/v1/projects/{project_slug}/documents/{doc_slug}/content")
    return result.get("htmlContent", "")


# ─── Coordination Layer: actors, work items, inbox (WIKI4AI-158) ─────────────
#
# The coordination layer is what an agent talks to when it *works*: work items and
# their comments, the actor inbox, and the capacity ledger. The rules of that layer
# (who may claim, what a cursor means, what a comment kind must carry, how much
# capacity is left) live in the backend services — SPEC rule 7 — with exactly ONE
# deliberate exception, enforced here as well:
#
#     status="claimed" never leaves this server through an update.
#
# Why here and not only there: the backend answers that attempt with a 409 whose
# reason the agent has to guess ("invalid transition"? "already claimed"?). The MCP
# layer refuses it before the request is sent and names the call to make instead.
# See _reject_claimed_status and test_workitem_tools.py.

WORK_ITEM_STATUSES = (
    "backlog", "ready", "claimed", "running", "review", "done", "blocked", "cancelled",
)
WORK_ITEM_COMMENT_KINDS = ("status", "blocker", "result", "handoff", "note", "decision",
                           "review", "question", "approval_request")
INBOX_LIMIT_MIN = 1
INBOX_LIMIT_MAX = 50

# Payload contract of each comment kind (WIKI4AI-149). A payload that does not
# satisfy it is answered 422 by the backend — never 400, never a silent success.
_COMMENT_CONTRACTS = {
    "result": "payload needs 'where', 'next' and 'artifacts' (a list)",
    "blocker": "payload needs 'blocking' and 'needs_human' (true/false)",
    "handoff": "payload needs 'to_handle' (handle of an existing active actor) and 'context'",
    "decision": "payload needs 'what', 'why' and 'applies_to'",
    "status": "payload is optional",
    "note": "payload is optional",
    # WIKI4AI-230: the seventh kind. Its verdict is enumerated on purpose — the merge
    # workflow filters on it, and a free-text verdict cannot be filtered.
    "review": "payload needs 'verdict' ('ok' | 'ok-with-notes' | 'blocker');"
              " optionally 'change_id' (a positive number) — the change the verdict judges;"
              " only a verdict that names its change clears that change's merge gate",
    # WIKI4AI-246: a question with a deadline and a stated fallback. The sentence is
    # not decoration — a 422 on a 'question' comment is formatted from this table,
    # and a kind listed in WORK_ITEM_COMMENT_KINDS without a row here is a KeyError.
    "question": "payload needs 'blocking' (true/false), 'deadline' (an ISO 8601 date"
                " or date-time) and 'default_if_no_answer' (non-empty text);"
                " optionally 'options' (a list) and 'recommended' (one of the options)",
    # WIKI4AI-240: the eighth kind — a structured request for a change on the host
    # machine. Never put a secret value in any field: reference it out-of-band
    # (e.g. a vault entry id). The Approve/Deny decision is a human action over REST
    # (POST .../approvals/{requestId}/decision), not an MCP tool — an agent must not
    # approve its own host change.
    "approval_request": "payload needs 'host', 'command', 'reason', 'risk', 'rollback'"
                        " and 'verification' (all non-empty text); optionally 'patch'"
                        " — the patch itself or a reference to it. No secret values in"
                        " any field.",
}

# The sentence an agent needs when a coordination write is refused because the
# credential names a user but no actor. The backend says it in one line; an agent
# that only sees "403 Forbidden" cannot act on it, so the MCP layer repeats it
# together with the fix (WIKI4AI-159: the error must tell the agent what to do).
ACTOR_CREDENTIAL_HINT = (
    "The credential this MCP server sends is not bound to an agent actor. "
    "Fix it in this order: (1) use an agent token — prefix 'w4a_', created with an actorId "
    "via POST /api/v1/tokens or in the web UI under Profile -> API tokens; (2) if no such actor "
    "exists yet, create one first (POST /api/v1/actors with a unique handle) and bind it to the "
    "token. A legacy web JWT authenticates a user only: it can read work items, comments and "
    "inboxes, but it cannot hold a claim, a lease or a reservation."
)

# Backend messages that mean "this credential names no actor", as opposed to a 403
# that means "you have no write role on this project". Kept as data so the two
# answers are never merged into one sentence.
_ACTOR_LESS_MARKERS = (
    "names no actor",
    "does not name one",
    "no actor identity",
    "actor no longer exists",
    "is archived",
    "must be attributed to an actor",
)


def _is_actor_less_error(err: MCPToolError) -> bool:
    """True when a backend 403 means 'this credential names no actor'."""
    message = (err.message or "").lower()
    return any(marker in message for marker in _ACTOR_LESS_MARKERS)


def _raise_actor_required(action: str, err: MCPToolError) -> None:
    """Re-raise a backend 403 as an instruction, keeping the status code and the original text."""
    raise MCPToolError(
        f"403 — {action} must be done AS AN ACTOR, and this credential names none. {ACTOR_CREDENTIAL_HINT} "
        f"Backend said: {err.message}",
        status_code=403,
        details=err.details,
    )


def _reject_claimed_status(value: Optional[str], *, tool: str) -> None:
    """Refuse status='claimed' before the request leaves this server (WIKI4AI-158).

    'claimed' is the product of a claim, never of a write: the claim is one atomic
    conditional UPDATE that also writes the assignee, the claim token and the lease
    expiry. An update that could set it would let an agent take an item with no lease.
    """
    if value is None or str(value).strip().lower() != "claimed":
        return
    raise MCPToolError(
        "Rejected by the MCP server before any HTTP request was sent: status 'claimed' is not "
        "writable. 'claimed' is reachable only by claiming — workitem_claim "
        "(POST /api/v1/work-items/{id}/claim) — which assigns a lease and a claim token. "
        f"{tool} cannot create a claim. Route to 'claimed': workitem_update(work_item_id, "
        "status='ready') when the item is in 'backlog', then workitem_claim(work_item_id). "
        "Why the refusal happens here: the backend answers the same attempt with a 409 whose reason "
        "you would have to guess; this message names the call to make.",
        status_code=400,
    )


def _normalize_work_item_status(value: Optional[str], *, field: str = "status") -> Optional[str]:
    """Lowercase a work item state and refuse an unknown one before any HTTP request."""
    if value is None:
        return None
    normalized = str(value).strip().lower()
    if normalized not in WORK_ITEM_STATUSES:
        raise MCPToolError(
            f"Invalid {field} '{value}': allowed values are {', '.join(WORK_ITEM_STATUSES)}. "
            "Rejected by the MCP server before any HTTP request was sent.",
            status_code=400,
        )
    return normalized


def _validate_inbox_limit(limit: Optional[int]) -> int:
    """Refuse an inbox page size outside 1..50 before any HTTP request (WIKI4AI-158).

    The backend answers the same value with a 400 naming 'limit'. Refusing it here
    costs the agent nothing and saves a round trip that would teach it nothing.
    """
    if limit is None:
        return INBOX_LIMIT_MAX
    try:
        limit_int = int(limit)
    except (TypeError, ValueError):
        raise MCPToolError(
            f"limit must be an integer (got {limit!r}). Rejected by the MCP server before any "
            f"HTTP request was sent; the range is {INBOX_LIMIT_MIN}..{INBOX_LIMIT_MAX}.",
            status_code=400,
        )
    if limit_int < INBOX_LIMIT_MIN or limit_int > INBOX_LIMIT_MAX:
        raise MCPToolError(
            f"limit must be between {INBOX_LIMIT_MIN} and {INBOX_LIMIT_MAX} (got {limit_int}). "
            "A page is per stream and the backend caps it at 50. Rejected by the MCP server "
            "before any HTTP request was sent.",
            status_code=400,
        )
    return limit_int


def _validate_positive_id(value: Optional[int], *, field: str) -> Optional[int]:
    """Refuse a non-positive or non-numeric id before any HTTP request."""
    if value is None:
        return None
    try:
        value_int = int(value)
    except (TypeError, ValueError):
        raise MCPToolError(
            f"{field} must be an integer (got {value!r}). Rejected by the MCP server before any "
            "HTTP request was sent.",
            status_code=400,
        )
    if value_int <= 0:
        raise MCPToolError(
            f"{field} must be a positive integer (got {value_int}). Rejected by the MCP server "
            "before any HTTP request was sent.",
            status_code=400,
        )
    return value_int


def _query_string(params: dict) -> str:
    """Build '?a=b&c=d' from a dict, dropping None values. An empty dict means no query."""
    pairs = {k: v for k, v in params.items() if v is not None}
    return f"?{_urlencode(pairs)}" if pairs else ""


def _path_segment(value) -> str:
    """URL-encode one path segment (a resource key, a handle) so it cannot forge a path."""
    from urllib.parse import quote as _quote_path

    return _quote_path(str(value), safe="")


def _comment_body(kind: str, payload: Optional[dict]) -> str:
    """Text the backend requires next to the payload.

    The backend refuses a comment with no body (400 — 'Comment body is required'),
    while this tool's input is the payload. A payload key 'body' (or 'summary',
    'text', 'note') is used verbatim; otherwise a placeholder is written so the
    comment is never lost to a 400 the agent did not cause.
    """
    if payload:
        for key in ("body", "summary", "text", "note"):
            value = payload.get(key)
            if isinstance(value, str) and value.strip():
                return value.strip()
    return f"[{kind}] comment written by the MCP tool workitem_comment"


# ─── Actor tools (WIKI4AI-158) ───────────────────────────────────────────────

def actor_whoami() -> dict:
    """Return who this MCP credential is: the user, the actor it acts as, and the token scopes.

    Calls GET /api/v1/actors/whoami. Nothing is taken from the request — the identity
    is what the verified credential says, so this is the tool to call FIRST to learn
    whether you can act as an actor at all.

    Error codes this tool can return:
    401 — no credential, or an expired/revoked one. Re-authenticate; do not retry.
    No other code is expected, and a legacy web JWT is NOT one of them: it is a valid
    answer and this tool returns it as actorId null with scopes []. With actorId null you
    can still read the coordination layer, but workitem_claim, workitem_comment and
    reservation_create will be refused with 403 until the credential names an actor.

    Returns:
        Dict with:
        - userId (int or null): authenticated user, null when it cannot be resolved
        - username (str): authenticated principal name
        - actorId (int or null): the actor the token names, null when it names none
        - handle (str or null): that actor's handle, null when there is no actor
        - kind (str or null): 'agent' | 'human' | 'service'
        - scopes (list): token scopes; empty for a legacy web JWT

    Example:
        actor_whoami()  ->  {"username": "example-user", "actorId": 7, "handle": "ci-runner",
                             "kind": "agent", "scopes": ["workitems", "resources"]}
    """
    return _api_request("GET", "/v1/actors/whoami")


# ─── Work item tools (WIKI4AI-158) ───────────────────────────────────────────

def project_questions(project_slug: str, state: str = "open") -> dict:
    """List the questions a project is sitting on (WIKI4AI-246).

    This is the read half of the `question` comment kind. The kind exists because an
    agent must never wait forever, and a list of open questions with a deadline and a
    fallback answer is what makes that checkable. `default_if_no_answer` is on every row
    for a reason: when the deadline passes and nobody answered, that is what to do.

    Calls GET /api/v1/projects/{slug}/questions. Visibility is the backend's project
    rule, not a new one: a caller who cannot see the project cannot see what it waits for.

    Error codes this tool can return:
    400 — `state` is not one of open / answered / all. Refused by the MCP server before
    any HTTP request is sent, and the message names the three.
    404 — no project has this slug, or it is private to somebody else.

    Args:
        project_slug: the project's slug, not its numeric id — the project API addresses
            projects by slug everywhere (`/{slug}`, `/{slug}/tree`, `/{slug}/export`).
        state: 'open' (default: questions nobody answered with a decision carrying
            `answers_question_id`), 'answered', or 'all'.

    Returns:
        {"items": [...], "state": str, "returned": int}
        Each item: id, workItemId, body, blocking, deadline, defaultIfNoAnswer, options,
        recommended, answered, answeredByCommentId, deadlinePassed, createdAt, waitingMs.
        waitingMs (WIKI4AI-238) is how long the question has waited, in ms: an open row
        counts from createdAt to the moment of reading — it still waits, and an elapsed
        deadline decides nothing — an answered row froze at the answering decision's stamp.
        Sorted blocking first, then by the deadline that bites soonest, then oldest.

        `deadlinePassed` is the backend's answer to "has the deadline bitten yet", computed
        by the same parse that orders the list. When it is true and `default_if_no_answer`
        is set, that fallback is what to do — the agent does not parse three date shapes
        against its own clock, and a deadline nobody can read is reported as not passed
        rather than as expired.

    Example:
        project_questions("my-project")            -> the open ones
        project_questions("my-project", "all")     -> including answered
    """
    wanted = (state or "open").strip().lower()
    if wanted not in ("open", "answered", "all"):
        raise MCPToolError(
            f"state must be one of: open, answered, all (got {state!r}). Rejected by the MCP "
            "server before any HTTP request was sent.",
            status_code=400,
        )
    if not str(project_slug or "").strip():
        raise MCPToolError(
            "project_slug is required and must be the project's slug. Rejected by the MCP "
            "server before any HTTP request was sent.",
            status_code=400,
        )
    items = _api_request("GET", f"/v1/projects/{project_slug}/questions"
                         f"{_query_string({'state': wanted})}") or []
    return {"items": items, "state": wanted, "returned": len(items)}


def project_approvals(project_slug: str, state: str = "pending") -> dict:
    """List the host-change approvals a project is sitting on (WIKI4AI-238).

    This is the read half of the `approval_request` comment kind at project scope — the
    sibling of project_questions, and the "Čaká na rozhodnutie" overview of the card:
    an agent that asked for permission is blocked from the moment it asks, so the pending
    rows are exactly the sessions standing still. The six contract fields of WIKI4AI-240
    (host, command, reason, risk, rollback, verification) travel on every row, so the
    decision can be made from this list alone.

    Calls GET /api/v1/projects/{slug}/approvals. Visibility is the backend's project
    rule, not a new one: a caller who cannot see the project cannot see what it waits for.

    Deciding is NOT this tool: it is the REST door
    POST /api/v1/work-items/{workItemId}/approvals/{id}/decision, which enforces a human
    decider that is not the author. An agent reads here and waits; a person decides there.
    The one exception is the project's own standing policy (WIKI4AI-238): when
    auto_approval_policy matches the request's command, the project's director decides on
    the spot and the row says so — autoResolved true, policy_rule quoted in the decision
    comment. A pending row here is genuinely waiting for a person.

    Every row carries waitingMs: how long the request has been sitting — for a decided
    row until its decision, for a pending row until this very read. That is the card's
    "čas čakania agentov na rozhodnutia": sum it, or read the maximum, no counters and
    no timers anywhere.

    Error codes this tool can return:
    400 — `state` is not one of pending / decided / all. Refused by the MCP server before
    any HTTP request is sent, and the message names the three.
    404 — no project has this slug, or it is private to somebody else.

    Args:
        project_slug: the project's slug, not its numeric id.
        state: 'pending' (default: requests no decision door has answered yet),
            'decided' (approved/denied, with decisionCommentId/decisionReason/
            decidedByActorId/decidedAt/autoResolved), or 'all'.

    Returns:
        {"items": [...], "state": str, "returned": int}
        Each item: id, workItemId, body, host, command, reason, risk, rollback,
        verification, patch, deadline (optional, WIKI4AI-238: the escalation deadline
        as written — null when the request named none; it only ever flags, it never
        decides), status (pending|approved|denied), decisionCommentId,
        decisionReason, decidedByActorId, decidedAt, decidedAtUtc, autoResolved
        (true when the project policy decided it without a human), createdAt,
        createdAtUtc, waitingMs.
        waitingMs (WIKI4AI-238) is how long the request has waited, in ms: a pending
        row counts from createdAt to the moment of reading — it still waits, and an
        elapsed deadline decides nothing — a decided row froze at the decision
        comment's stamp.
        Sorted: the waiting ones first, then the oldest request.

    Example:
        project_approvals("my-project")           -> what is blocking agents right now
        project_approvals("my-project", "decided") -> who decided what, and why
    """
    wanted = (state or "pending").strip().lower()
    if wanted not in ("pending", "decided", "all"):
        raise MCPToolError(
            f"state must be one of: pending, decided, all (got {state!r}). Rejected by the MCP "
            "server before any HTTP request was sent.",
            status_code=400,
        )
    if not str(project_slug or "").strip():
        raise MCPToolError(
            "project_slug is required and must be the project's slug. Rejected by the MCP "
            "server before any HTTP request was sent.",
            status_code=400,
        )
    items = _api_request("GET", f"/v1/projects/{project_slug}/approvals"
                         f"{_query_string({'state': wanted})}") or []
    return {"items": items, "state": wanted, "returned": len(items)}


def project_notification_channels(project_slug: str) -> dict:
    """Read where a project's decisions and escalations are supposed to go (WIKI4AI-233).

    The read half of the notification layer: the channels per addressee role
    (owner / director — the two the card names; the project's escalation actor is
    the director of WIKI4AI-228) and the policies mapping an event kind to a role.
    An agent reads this to see who receives what; it never decides routing itself.

    Calls GET /api/v1/projects/{slug}/notification-channels and
    GET /api/v1/projects/{slug}/notification-policies. Visibility is the backend's
    project rule. A target is an address (chat id, e-mail, URL) — never a secret:
    the backend's secret guard (WIKI4AI-234) refuses token-shaped values at write time.

    Error codes this tool can return:
    400 — `project_slug` is blank. Refused by the MCP server before any HTTP request.
    404 — no project has this slug, or it is private to somebody else.

    Args:
        project_slug: the project's slug, not its numeric id.

    Returns:
        {"channels": [...], "policies": [...]}
        channel: id, projectId, role, channelType, target, enabled, createdAtUtc,
        updatedAtUtc. policy: id, projectId, eventType, role, createdAtUtc.

    Example:
        project_notification_channels("my-project") -> who gets questions, where
    """
    if not str(project_slug or "").strip():
        raise MCPToolError(
            "project_slug is required and must be the project's slug. Rejected by the MCP "
            "server before any HTTP request was sent.",
            status_code=400,
        )
    channels = _api_request("GET", f"/v1/projects/{project_slug}/notification-channels") or []
    policies = _api_request("GET", f"/v1/projects/{project_slug}/notification-policies") or []
    return {"channels": channels, "policies": policies}


def project_notify(project_slug: str, kind: str, text: str,
                   work_item_id: Optional[int] = None,
                   dedup_key: Optional[str] = None) -> dict:
    """notify(kind, text) — the agent says WHAT happened, wiki4ai decides WHERE it goes.

    WIKI4AI-233: the agent never names a channel, an address or a transport. The
    project's policy maps `kind` to a role (owner/director), the role's channel names
    the target; the row lands in the project's outbox for an external sender. Swapping
    Telegram for e-mail changes a row, never an agent.

    When it is NOT sent — the WIKI4AI-239 pattern: pass `dedup_key` naming the episode
    (e.g. "episode-f14"). A second notify with the same (kind, dedup_key) returns
    status "suppressed" and writes nothing — one channel per episode, never two. A new
    episode uses a new key. Without a key every notify is its own event.

    An unaddressable event is an error, never a silent skip: no policy for `kind`, or
    no enabled channel for the routed role, is a 409 naming exactly what to configure.

    Calls POST /api/v1/projects/{slug}/notifications.

    Error codes this tool can return:
    400 — blank slug/kind/text, `kind` not a lowercase token, text over 4000 chars,
        dedup_key over 128, or work_item_id not an item of this project. Refused by
        the backend (or, for the slug, by this server before any HTTP request).
    404 — no project has this slug, or it is private to somebody else.
    409 — no policy routes `kind`, or the routed role has no enabled channel —
        nothing was sent; the message names the door to configure.
    422 — the text carries a secret (WIKI4AI-234); the error names kind+position only,
        never the value.

    Args:
        project_slug: the project's slug.
        kind: lowercase event token (question, blocker, milestone, incident, review...).
        text: the message body, up to 4000 characters.
        work_item_id: optional item this event belongs to.
        dedup_key: optional episode key; same key + kind = at most one notification.

    Returns:
        {"status": "created"|"suppressed", "notificationId": int, "role": str,
         "channelType": str, "target": str}

    Example:
        project_notify("my-project", "question", "may I deploy?", dedup_key="wi-54-q1")
    """
    if not str(project_slug or "").strip():
        raise MCPToolError(
            "project_slug is required and must be the project's slug. Rejected by the MCP "
            "server before any HTTP request was sent.",
            status_code=400,
        )
    body = {"kind": kind, "text": text}
    if work_item_id is not None:
        body["workItemId"] = work_item_id
    if dedup_key is not None:
        body["dedupKey"] = dedup_key
    return _api_request("POST", f"/v1/projects/{project_slug}/notifications", body) or {}


def workitem_list(project_id: Optional[int] = None, status: Optional[str] = None,
                  label: Optional[str] = None, priority: Optional[str] = None,
                  page: int = 0, size: int = 20) -> dict:
    """List work items, optionally filtered by project, status, label and priority.

    Calls GET /api/v1/work-items with projectId / status / label. That endpoint is
    unpaged and has no priority filter, so `priority`, `page` and `size` are applied
    by the MCP layer on the list it returns — the envelope below says what was applied.

    Error codes this tool can return:
    400 — an unknown status value, a page below 0, or a size outside 1..200. Refused by
    the MCP server before any HTTP request is sent; the message names the parameter.
    403 — the project is public but the caller has no role in it.
    404 — the project does not exist, or it is private to somebody else. A private
    project of another user is 404 and not 403: its existence is not revealed.

    Args:
        project_id: filter by project. Without it, items of private projects the
            caller cannot see are dropped by the backend.
        status: 'backlog' | 'ready' | 'claimed' | 'running' | 'review' | 'done' |
            'blocked' | 'cancelled'. Validated here before any request.
        label: matched as a whole token, not as a substring.
        priority: 'low' | 'medium' | 'high' (applied by the MCP layer).
        page: 0-indexed page (MCP layer), validated before any request is sent.
        size: page size, 1..200 (MCP layer), validated before any request is sent.

    Returns:
        {"items": [...], "page": int, "size": int, "total": int, "returned": int}
        Each item: id, projectId, title, body, status, priority, labels, parentId,
        externalRef, assigneeActorId, claimToken?, leaseExpiresAt?, createdByUserId,
        createdByActorId?, updatedByActorId?, createdAt, updatedAt, version.
    """
    normalized_status = _normalize_work_item_status(status)
    try:
        page_int = int(page)
        size_int = int(size)
    except (TypeError, ValueError):
        raise MCPToolError(
            f"page and size must be integers (got page={page!r}, size={size!r}). Rejected by the "
            "MCP server before any HTTP request was sent.",
            status_code=400,
        )
    if page_int < 0:
        raise MCPToolError(
            f"page must be 0 or greater (got {page_int}). Rejected by the MCP server before any "
            "HTTP request was sent.",
            status_code=400,
        )
    if size_int < 1 or size_int > 200:
        raise MCPToolError(
            f"size must be between 1 and 200 (got {size_int}). Rejected by the MCP server before "
            "any HTTP request was sent.",
            status_code=400,
        )

    query = _query_string({"projectId": project_id, "status": normalized_status, "label": label})
    items = _api_request("GET", f"/v1/work-items{query}") or []

    if priority:
        wanted = str(priority).strip().lower()
        items = [item for item in items
                 if str(item.get("priority") or "").lower() == wanted]

    total = len(items)
    start = page_int * size_int
    window = items[start:start + size_int]
    return {
        "items": window,
        "page": page_int,
        "size": size_int,
        "total": total,
        "returned": len(window),
    }


def workitem_get(work_item_id: int) -> dict:
    """Read one work item: its state, its assignee and its lease.

    Calls GET /api/v1/work-items/{id}. Read this before workitem_claim: a claim only
    works on an item whose status is exactly 'ready'.

    Error codes this tool can return:
    404 — the item does not exist, or it lives in a private project the caller cannot
    see; existence is not revealed.
    401 — no credential.
    400 — work_item_id is not a positive integer. Refused by the MCP server before any
    HTTP request is sent.

    Args:
        work_item_id: numeric id of the work item.

    Returns:
        WorkItemDTO — see workitem_list for the fields. claimToken and leaseExpiresAt
        are present only while a lease exists.
    """
    work_item_id = _validate_positive_id(work_item_id, field="work_item_id")
    return _api_request("GET", f"/v1/work-items/{work_item_id}")


def workitem_create(project_id: int, title: str, description: Optional[str] = None,
                    status: Optional[str] = None, priority: Optional[str] = None,
                    labels: Optional[list] = None, external_ref: Optional[str] = None,
                    parent_id: Optional[int] = None, touches: Optional[list] = None) -> dict:
    """Create a work item. It starts in 'backlog' — reaching 'claimed' takes TWO calls.

    Calls POST /api/v1/work-items. The most common agent mistake this documents: a
    created item is NOT claimable until it is 'ready'. So the route to a claim is
    workitem_create(...) -> workitem_update(work_item_id, status='ready') ->
    workitem_claim(work_item_id). There is no shortcut and none is offered.

    Error codes this tool can return:
    400 — missing project_id or a blank title (refused by the MCP server before any HTTP
    request is sent), an unknown status or priority value, a parent in another project,
    or a self-parent.
    403 — the project is public but the caller has no write role in it.
    404 — the project does not exist or is private to somebody else.
    409 — external_ref is already taken (it is unique across the whole system), or
    status 'done' was requested: that body starts with the token
    RESULT_COMMENT_REQUIRED, because 'done' requires a 'result' comment and a comment
    needs an item that already exists.
    422 — never produced by this tool: 422 belongs to workitem_comment payloads.
    Remember the route: this tool lands in 'backlog', so a claim takes
    workitem_update(status='ready') and then workitem_claim — two calls.

    Args:
        project_id: required. The project the item belongs to.
        title: required, at most 255 characters.
        description: sent as the backend field `body` (the API calls it body).
        status: initial state. Default 'backlog'. 'claimed' is refused here (see
            _reject_claimed_status) and 'done' is refused by the backend with 409
            RESULT_COMMENT_REQUIRED, because 'done' requires a 'result' comment and a
            comment needs an item that already exists.
        priority: 'low' | 'medium' | 'high'.
        labels: list of label tokens.
        external_ref: optional unique external reference (e.g. a Jira key). Unique
            across the whole system — a duplicate is 409.
        parent_id: optional parent work item; it must be in the same project.
        touches: WIKI4AI-220. Declared touches — file globs ('backend/src/**', '*.rs')
            and 'branch:<name>' entries. Entries may not contain commas. The overlap
            check runs on claim and on an update that rewrites them.

    Returns:
        The created WorkItemDTO (201), including its id and version.
    """
    if project_id is None:
        raise MCPToolError(
            "project_id is required. Call list_projects() to find the id.", status_code=400)
    if title is None or not str(title).strip():
        raise MCPToolError("title is required and must not be blank.", status_code=400)
    project_id = _validate_positive_id(project_id, field="project_id")
    parent_id = _validate_positive_id(parent_id, field="parent_id")
    _reject_claimed_status(status, tool="workitem_create")
    normalized_status = _normalize_work_item_status(status)

    body = {
        "projectId": project_id,
        "title": str(title).strip(),
        "body": description,
        "status": normalized_status,
        "priority": str(priority).strip().lower() if priority else None,
        "labels": labels,
        "externalRef": external_ref,
        "parentId": parent_id,
        "touches": touches,
    }
    return _api_request("POST", "/v1/work-items", {k: v for k, v in body.items() if v is not None})


def workitem_claim(work_item_id: int) -> dict:
    """Claim a 'ready' work item for the actor of this credential. The only way to get 'claimed'.

    Calls POST /api/v1/work-items/{id}/claim. The claim is one atomic conditional
    UPDATE guarded by the state, so two agents racing for the same item cannot both
    win: one gets 200, the other 409.

    Error codes this tool can return:
    403 — this credential names no actor. The message then names the fix instead of
    leaving you with "403 Forbidden": issue an agent token 'w4a_' bound to an actorId, or
    create an actor first. Also 403 when the caller has no write role on the item's
    project.
    404 — the item does not exist, or it is in a private project the caller cannot see.
    409 — the item is not 'ready': somebody else claimed it first, it is already being
    worked on, or it is finished or cancelled. Re-read it with workitem_get; if it is
    'backlog', move it to 'ready' with workitem_update and claim again.
    409 — also, since WIKI4AI-214, on an item that IS 'ready': a sweep took it from another
    actor less than wiki4ai.work-items.claim-grace-minutes ago, and it is still reserved for
    the actor that lost it. The message then starts with the machine-readable token
    CLAIM_GRACE_ACTIVE: and states the moment the reservation ends. Do not retry in a loop
    and do not treat it as a bug in the item: the item is 'ready' because a reaper made it
    so, not because its holder finished, and claiming it now puts two agents in the same
    files. Take another card, or come back at the stated time.
    400 — work_item_id is not a positive integer. Refused by the MCP server before any
    HTTP request is sent.

    Args:
        work_item_id: id of an item whose status is exactly 'ready'.

    Returns:
        {"id", "status": "claimed", "assigneeActorId", "claimToken", "leaseExpiresAt",
         "version", "updatedAt"} — the claim triple. claimToken is returned here and
        nowhere else; keep it, workitem_lease-style proof needs it.
        Since WIKI4AI-220 the response may also carry "overlapWarnings": a list of
        sentences naming the project's other active items whose declared `touches`
        overlap this item's. The claim still succeeded — the warning is a chance to
        steer around a shared file, not a refusal. The other holder receives an
        'overlap' inbox event for the same fact.
    """
    work_item_id = _validate_positive_id(work_item_id, field="work_item_id")
    try:
        return _api_request("POST", f"/v1/work-items/{work_item_id}/claim")
    except MCPToolError as err:
        if err.status_code == 403 and _is_actor_less_error(err):
            _raise_actor_required("Claiming a work item", err)
        if err.status_code == 409:
            if "CLAIM_GRACE_ACTIVE:" in (err.message or ""):
                # WIKI4AI-214: the item IS 'ready', so the advice below would be wrong and
                # an agent following it would poll workitem_update for a state that is
                # already correct. The reservation ends at a moment in time; say so.
                raise MCPToolError(
                    f"409 — work item {work_item_id} is reserved for the actor whose lease a "
                    f"sweep just took. {err.message} This is not a state to fix: the item is "
                    "already 'ready'. Take another item, or come back after the moment named "
                    "in the message.",
                    status_code=409,
                    details=err.details,
                ) from None
            raise MCPToolError(
                f"409 — work item {work_item_id} could not be claimed. {err.message} "
                "A claim only succeeds on status 'ready'. Read the item with workitem_get; "
                "if it is 'backlog', move it to 'ready' with workitem_update first.",
                status_code=409,
                details=err.details,
            ) from None
        raise


# ─── Lease heartbeat and voluntary release (WIKI4AI-215) ─────────────────────

def workitem_renew(work_item_id: int) -> dict:
    """Heartbeat: extend the lease of an item you hold. Call it before a long run, not after.

    Calls POST /api/v1/work-items/{id}/lease with no body. The holder is the actor of
    this credential, so no token needs to be sent — identity alone proves the hold.

    **Why this tool exists:** the lease is a TTL, not a suggestion. When it lapses the
    reaper returns the item to 'ready' with the assignee cleared, and the work you are
    still doing is then owned by nobody — another agent can claim the same item while
    you are mid-edit. Managers lost claims exactly this way. The rule of thumb the
    card asks for: **if a run can take longer than 20 minutes, renew before it does**
    (a full test suite, a long build, a wait on CI). Renewing is cheap and idempotent;
    losing a claim is not.

    The length of the extension is the server's setting
    (wiki4ai.work-items.lease-minutes), never the caller's choice — a client cannot
    negotiate a longer hold than the operator allows.

    **You will be warned (WIKI4AI-214).** About ten minutes before a lease passes its TTL
    (wiki4ai.work-items.lease-warn-minutes) the sweep writes a 'lease_expiring' event into
    your inbox, in the 'released' stream — the same stream that later carries
    'lease_expired'. The two halves of one story stay in one stream on purpose: a loss with
    no warning is exactly what this card was filed about, and an agent that reads one stream
    should see the warning and the loss, not the loss alone. One warning per lease window,
    so a renewal earns a fresh one and the same window is never repeated. Do not wait for
    the warning: it is a backstop for the run you forgot to renew, not the mechanism.

    Error codes this tool can return:
    403 — this credential names no actor, or the item is held by a different actor.
    Renewing somebody else's lease is not a heartbeat, it is interference.
    404 — the item does not exist, or it is in a private project the caller cannot see.
    409 — the item holds no lease: it is not 'claimed'/'running', or the reaper already
    took it back. Re-read it with workitem_get; if it is 'ready', claim it again.
    400 — work_item_id is not a positive integer. Refused before any HTTP request.

    Args:
        work_item_id: id of an item this credential's actor is holding.

    Returns:
        {"id", "status", "assigneeActorId", "claimToken", "leaseExpiresAt", "version",
         "updatedAt"} — the refreshed triple. **Store leaseExpiresAt and claimToken
         from this response**: workitem_get never returns the token, so the response of
         claim and renew is the only place it exists.
    """
    work_item_id = _validate_positive_id(work_item_id, field="work_item_id")
    try:
        return _api_request("POST", f"/v1/work-items/{work_item_id}/lease")
    except MCPToolError as err:
        if err.status_code == 403 and _is_actor_less_error(err):
            _raise_actor_required("Renewing a lease", err)
        if err.status_code == 409:
            raise MCPToolError(
                f"409 — work item {work_item_id} holds no lease to renew. {err.message} "
                "The lease expired and the reaper returned the item to 'ready', or the item "
                "was never claimed. Read it with workitem_get and claim it again if it is "
                "'ready' — do not keep working on an item you no longer hold.",
                status_code=409,
                details=err.details,
            ) from None
        raise


def workitem_release(work_item_id: int, reason: str) -> dict:
    """Hand a held item back to the pool, with a comment saying who and why (WIKI4AI-215).

    Calls POST /api/v1/work-items/{id}/release. Prefer this over
    workitem_update(status='ready'): the transition table refuses 'running' -> 'ready'
    because a status change is a claim about the work, and giving up a hold is not one.
    Release is a lease operation — it clears assignee, token and lease in one guarded
    write and appends a comment, so the next holder can read why the item is free.

    **reason is required and is not optional politeness.** An item that appears back in
    'ready' with no explanation tells the next agent nothing: abandoned, blocked, done
    elsewhere, or handed over on purpose? The pool is shared, so the answer travels with
    the item. A blank reason is refused locally, before any request is sent.

    Error codes this tool can return:
    400 — reason is missing or blank, or work_item_id is not a positive integer.
    403 — this credential names no actor, or the item is held by a different actor.
    404 — the item does not exist, or it is in a private project the caller cannot see.
    409 — nothing is held: the item is not 'claimed'/'running', or its lease expired and
    the reaper took it back while this call was in flight.
    422 — the reason tripped the secret guard (WIKI4AI-234); the whole release rolls
    back and the item stays held. Re-send a reason that does not carry a secret.

    Args:
        work_item_id: id of an item this credential's actor is holding.
        reason: why it is being handed back, e.g. "waiting on second-manager OK for the
            migration; taking another card meanwhile".

    Returns:
        The claim triple after the release — assigneeActorId, claimToken and
        leaseExpiresAt are all null, because nothing is held any more.
    """
    work_item_id = _validate_positive_id(work_item_id, field="work_item_id")
    if reason is None or not str(reason).strip():
        raise MCPToolError(
            "400 — a release must carry a reason. An item that returns to 'ready' without one "
            "tells the next holder nothing about why it is free. Pass reason=\"...\".",
            status_code=400,
        )
    try:
        return _api_request(
            "POST",
            f"/v1/work-items/{work_item_id}/release",
            {"reason": str(reason).strip()},
        )
    except MCPToolError as err:
        if err.status_code == 403 and _is_actor_less_error(err):
            _raise_actor_required("Releasing a work item", err)
        if err.status_code == 409:
            raise MCPToolError(
                f"409 — work item {work_item_id} is not held, so there is nothing to release. "
                f"{err.message} Read it with workitem_get: if its lease expired, the reaper "
                "already returned it to 'ready' and no comment is needed from you.",
                status_code=409,
                details=err.details,
            ) from None
        raise


# ─── Actor work queue tools (WIKI4AI-244) ────────────────────────────────────

def workitem_next(project_id: int, claim: bool = False) -> dict:
    """Answer "čo ďalej" in ONE call: the next queue item for the actor of this credential.

    Calls GET /api/v1/projects/{project_id}/actors/me/next. The backend returns the
    first entry of this actor's queue that is 'ready' and has no unmet 'after:<ref>'
    dependency, together with the entries the scan skipped and the reason for each.
    When claim=true the tool then claims it through the SAME atomic path as
    workitem_claim (POST /work-items/{id}/claim) — one agent call, and the claim
    race stays the backend's conditional UPDATE: nothing here pre-checks 'ready'.

    Empty queue (backend 204): the tool returns {"next": null, "queueEmpty": true}
    and the backend has already notified the project's director through the inbox
    (a deduplicated handoff comment — the mention stream), so the manager is not
    left waiting for a human to notice the stall.

    Error codes this tool can return:
    400 — project_id is not a positive integer. Refused by the MCP server before
    any HTTP request is sent.
    403 — this credential names no actor (the message names the fix), or the actor
    has no role in the project.
    404 — the project does not exist or is private to somebody else.
    409 — only with claim=true: the item was handed out but somebody else claimed
    it between the scan and the claim. Call workitem_next again.

    Args:
        project_id: the project whose queue to read.
        claim: when true, claim the returned item immediately for this actor.

    Returns:
        With an item: {"projectId", "actorId", "position", "queueSize",
        "skipped": [{"itemId", "position", "reason"}, ...], "item": WorkItemDTO}
        — plus "claim" (the claim triple) when claim=true.
        When empty: {"next": null, "queueEmpty": true, "note": ...}.
    """
    project_id = _validate_positive_id(project_id, field="project_id")
    try:
        result = _api_request("GET", f"/v1/projects/{project_id}/actors/me/next")
    except MCPToolError as err:
        if err.status_code == 403 and _is_actor_less_error(err):
            _raise_actor_required("Reading an actor's queue", err)
        raise

    if not result:
        # The backend's 204 arrives as an empty body: nothing to hand out. The
        # director notification already happened server-side, deduplicated.
        return {
            "next": None,
            "queueEmpty": True,
            "note": f"The queue of this actor in project {project_id} has nothing claimable. "
                    "The project's director was notified in their inbox (handoff 'queue_empty_for'). "
                    "Ask the director to arrange items with workitem_queue_set.",
        }

    if not claim:
        return result

    item = result.get("item") or {}
    item_id = item.get("id")
    if item_id is None:
        return result
    try:
        claim_result = _api_request("POST", f"/v1/work-items/{item_id}/claim")
    except MCPToolError as err:
        if err.status_code == 409:
            raise MCPToolError(
                f"409 — work item {item_id} was returned as next but could not be claimed: "
                f"{err.message} Someone else won the race between the scan and the claim. "
                "Call workitem_next again — it will hand out the next claimable entry.",
                status_code=409,
                details=err.details,
            ) from None
        if err.status_code == 403 and _is_actor_less_error(err):
            _raise_actor_required("Claiming the next work item", err)
        raise
    result["claim"] = claim_result
    return result


def workitem_queue_get(project_id: int, actor_id: int) -> dict:
    """Read the ordered work queue of one actor in one project (WIKI4AI-244).

    Calls GET /api/v1/projects/{project_id}/actors/{actor_id}/queue. Every entry
    carries its position and, when the next-scan would skip it, the reason
    ('status=claimed', 'after:WIKI4AI-9 is ready', ...).

    Error codes this tool can return:
    400 — project_id or actor_id is not a positive integer (refused here, before
    any HTTP request).
    404 — the project does not exist / is private to somebody else, or the actor
    does not exist.

    Args:
        project_id: the project.
        actor_id: the actor whose queue to read.

    Returns:
        {"projectId", "actorId", "entries": [{"position", "itemId", "title",
        "status", "claimable", "reason"}, ...]}
    """
    project_id = _validate_positive_id(project_id, field="project_id")
    actor_id = _validate_positive_id(actor_id, field="actor_id")
    return _api_request("GET", f"/v1/projects/{project_id}/actors/{actor_id}/queue")


def workitem_queue_set(project_id: int, actor_id: int, items: list) -> dict:
    """Replace an actor's queue — the director/planner edits order WITHOUT writing comments.

    Calls POST /api/v1/projects/{project_id}/actors/{actor_id}/queue with the whole
    ordered list. This is a replacement, not a delta: the list IS the new queue,
    and items[] is the order the agent will be handed work in. [] clears the queue.

    The credential must be the project owner, an ADMIN user, or an actor holding at
    least the 'planner' role in the project.

    Error codes this tool can return:
    400 — a non-positive or non-numeric id in items, or a duplicate id (refused
    here before any HTTP request when possible); an id that is not a work item of
    this project (backend 400 naming it).
    403 — the caller is not owner/ADMIN/planner+ in the project.
    404 — the project or the actor does not exist.

    Args:
        project_id: the project.
        actor_id: the actor whose queue is being arranged.
        items: work item ids in the order to hand them out; [] clears.

    Returns:
        The stored queue, same shape as workitem_queue_get — the editor sees the
        saved order without a second read.
    """
    project_id = _validate_positive_id(project_id, field="project_id")
    actor_id = _validate_positive_id(actor_id, field="actor_id")
    if not isinstance(items, list):
        raise MCPToolError(
            "items must be a list of work item ids (got "
            f"{type(items).__name__}). Rejected by the MCP server before any HTTP request.",
            status_code=400,
        )
    cleaned = []
    for value in items:
        parsed = _validate_positive_id(value, field="items[]")
        if parsed is None:
            raise MCPToolError(
                "items[] must not contain null. Rejected by the MCP server before any "
                "HTTP request was sent.",
                status_code=400,
            )
        cleaned.append(parsed)
    if len(set(cleaned)) != len(cleaned):
        raise MCPToolError(
            "items contains duplicate work item ids — the queue lists each item once. "
            "Rejected by the MCP server before any HTTP request was sent.",
            status_code=400,
        )
    return _api_request("POST", f"/v1/projects/{project_id}/actors/{actor_id}/queue",
                        {"itemIds": cleaned})


# ─── Cross-project pick-next over the stack (WIKI4AI-236 vrstva 2) ───────────

# Priority order of the card's rule (b). Unknown priorities sort last but still
# sort — a typo in a priority must not make an item invisible to the picker.
_QUEUE_PRIORITY_RANK = {"urgent": 0, "high": 1, "medium": 2, "low": 3}

# The label that marks a stack item as a bug (the card's "chyby (kind=bug)").
# Work items carry no kind column, so the convention is a label; queue_next is
# the reader and the campaign gate is the writer's reminder.
_QUEUE_BUG_LABEL = "kind:bug"


def queue_next(project_ids: Optional[list] = None, claim: bool = False) -> dict:
    """Pick the next task across the stack, the card's rules (a)-(d) in one call.

    The per-project queue of WIKI4AI-244 answers "čo ďalej v tomto projekte".
    This tool answers the card's "vezmi ďalšiu úlohu" over the WHOLE stack:

    (a) a bug of an ACTIVE campaign before everything else — a work item whose
        labels carry 'kind:bug', member of a campaign that is not done;
    (b) priority (urgent > high > medium > low), then
    (c) queue order — the per-project order the 244 scan already gives;
    (d) only items whose dependencies are satisfied. Unmet ones are never
        returned; each comes back in skipped[] with its reason.

    It composes existing REST only — GET /campaigns, GET /campaigns/{id},
    GET /work-items/{id}, GET /work-items/{id}/dependencies,
    GET /projects/{id}/actors/me/next — and never invents a queue endpoint
    (D-85: the 244 surface is untouched). With claim=true the pick is taken
    through the SAME atomic POST /work-items/{id}/claim as workitem_next; the
    race stays the backend's conditional UPDATE.

    Error codes this tool can return:
    400 — project_ids contains a non-positive id (refused before any HTTP).
    403 — this credential names no actor (the message names the fix).
    404 — a named project does not exist / is private (from the per-project scan).
    409 — only with claim=true: somebody else won the claim race, or the window
          gate refused the claim — 409 WINDOW_CLOSING, when the actor's window or
          that of a resource the item holds closes inside
          wiki4ai.availability.window-closing-minutes. The per-project scan also
          carries a 'windowClosing' warning on the picked item, so the same fact
          can be read before the refusal instead of after it.

    Args:
        project_ids: optional projects to scan with me/next besides the projects
            of ready campaign items.
        claim: when true, claim the picked item immediately for this actor.

    Returns:
        {"picked": WorkItemDTO, "source": "campaign-bug"|"queue",
         "campaign": <name|null>, "projectId": <id>, "skipped":
         [{"itemId", "reason", "campaign"|"projectId"}, ...], "note": ...}
        — plus "claim" when claim=true. When nothing is pickable:
        {"picked": null, "queueEmpty": true, "skipped": [...], "note": ...}.
    """
    if project_ids is not None:
        if not isinstance(project_ids, list):
            raise MCPToolError(
                "project_ids must be a list of project ids (got "
                f"{type(project_ids).__name__}). Rejected before any HTTP request.",
                status_code=400,
            )
        project_ids = [_validate_positive_id(p, field="project_ids[]") for p in project_ids]

    def _actorless_guard(err: MCPToolError):
        if err.status_code == 403 and _is_actor_less_error(err):
            _raise_actor_required("Reading the work stack", err)

    try:
        campaigns = _api_request("GET", "/v1/campaigns") or []
    except MCPToolError as err:
        _actorless_guard(err)
        raise
    active_campaigns = [c for c in campaigns if not c.get("done")]

    # (a) bugs of active campaigns first. A campaign member is a bug candidate
    # when it is 'ready' and labelled kind:bug; (d) then vetoes it through the
    # SAME gate the claim would hit: native dependsOn and campaign blockers.
    bug_candidates = []      # (rank, id, item, campaign_name)
    skipped = []
    scanned_projects = set()
    for campaign in active_campaigns:
        try:
            detail = _api_request("GET", f"/v1/campaigns/{campaign['id']}") or {}
            for member in detail.get("items") or []:
                if not member.get("visible") or member.get("status") != "ready":
                    continue
                item = _api_request("GET", f"/v1/work-items/{member['id']}") or {}
                scanned_projects.add(item.get("projectId"))
                labels = item.get("labels") or []
                if _QUEUE_BUG_LABEL not in labels:
                    continue
                deps = _api_request("GET", f"/v1/work-items/{member['id']}/dependencies") or {}
                unmet = [d for d in (deps.get("dependsOn") or []) if not d.get("satisfied")]
                blockers = deps.get("campaignBlockers") or []
                if unmet or blockers:
                    reasons = [f"dependsOn {d.get('id')} is {d.get('status')}" for d in unmet] + \
                              [f"campaign blocked by {b}" for b in blockers]
                    skipped.append({"itemId": member["id"], "campaign": campaign.get("name"),
                                    "reason": "; ".join(reasons)})
                    continue
                rank = _QUEUE_PRIORITY_RANK.get((item.get("priority") or "").lower(), 9)
                bug_candidates.append((rank, member["id"], item, campaign.get("name")))
        except MCPToolError as err:
            _actorless_guard(err)
            raise

    picked = None
    source = None
    campaign_name = None
    picked_project = None
    if bug_candidates:
        bug_candidates.sort(key=lambda t: (t[0], t[1]))
        _, _, picked, campaign_name = bug_candidates[0]
        source = "campaign-bug"
        picked_project = picked.get("projectId")
    else:
        # (b)+(c): the per-project me/next already applies (d) and reports the
        # skipped entries with their reasons; across projects the pick is by
        # priority, then by queue position.
        queue_heads = []
        for pid in sorted({p for p in (list(project_ids or []) + list(scanned_projects)) if p}):
            try:
                result = _api_request("GET", f"/v1/projects/{pid}/actors/me/next")
            except MCPToolError as err:
                _actorless_guard(err)
                if err.status_code == 404:
                    # A project of a campaign item I cannot see: its own gate
                    # already told me nothing, so it contributes no head.
                    continue
                raise
            for entry in (result or {}).get("skipped") or []:
                skipped.append({"itemId": entry.get("itemId"), "projectId": pid,
                                "reason": entry.get("reason")})
            head = (result or {}).get("item")
            if head:
                rank = _QUEUE_PRIORITY_RANK.get((head.get("priority") or "").lower(), 9)
                queue_heads.append((rank, result.get("position", 0), pid, head))
        if queue_heads:
            queue_heads.sort(key=lambda t: (t[0], t[1], t[2]))
            _, _, picked_project, picked = queue_heads[0]
            source = "queue"

    if picked is None:
        return {
            "picked": None,
            "queueEmpty": True,
            "skipped": skipped,
            "note": "Nothing pickable: no bug of an active campaign, and no project "
                    "queue head is claimable. skipped[] carries why each candidate lost.",
        }

    result = {
        "picked": picked,
        "source": source,
        "campaign": campaign_name,
        "projectId": picked_project,
        "skipped": skipped,
        "note": ("Rule (a): a kind:bug item of an active campaign outranks every queue head."
                 if source == "campaign-bug" else
                 "No bug of an active campaign; picked the best queue head by priority, then position."),
    }
    if not claim:
        return result
    try:
        result["claim"] = _api_request("POST", f"/v1/work-items/{picked['id']}/claim")
    except MCPToolError as err:
        if err.status_code == 409:
            raise MCPToolError(
                f"409 — work item {picked['id']} was picked but could not be claimed: "
                f"{err.message} Someone else won the race, or the dependency gate refused "
                "it meanwhile. Call queue_next again.",
                status_code=409,
                details=err.details,
            ) from None
        raise
    return result


# ─── Stack management for humans, directors and agents alike (WIKI4AI-237) ───
#
# The card's rule: everything the AI director does by hand with the stack must
# be wiki4ai's own API — the same doors the human UI calls. These tools are thin
# wrappers over the three REST doors added by the card (GET /queue,
# POST /queue/reorder, POST /work-items/{id}/cancel) plus the existing
# create/update/dependencies/campaign endpoints. queue_add and queue_update are
# the card's §7 names for composing those; they add no new backend behaviour.

def queue_view(campaign: Optional[str] = None, project_id: Optional[int] = None,
               kind: Optional[str] = None, blocked: Optional[bool] = None) -> dict:
    """The whole stack in the order agents will take it — the human overview, same read.

    Calls GET /api/v1/queue. The order is the queue_next comparator (a kind:bug
    item of an active campaign first, then priority, then queue position, then
    id), so this view and queue_next can never disagree — that is the card's
    acceptance line "Prehľad zodpovedá tomu, čo vráti queue/next".

    Args:
        campaign: filter by campaign name.
        project_id: filter by project id.
        kind: 'bug' to see only bugs.
        blocked: true to see only items with unmet blockers.

    Returns:
        {"items": [{"itemId", "title", "projectId", "campaigns", "priority",
                    "status", "bug", "assigneeHandle", "waitingOn", "waitedBy",
                    "blocked", "queuedForActorIds"}, ...], "note": ...}
        waitingOn strings are the same blockers a claim would answer with 409
        DEPENDENCY_BLOCKED.

    Error codes: 403 — no actor credential.
    """
    params = {}
    if campaign:
        params["campaign"] = campaign
    if project_id is not None:
        params["projectId"] = _validate_positive_id(project_id, field="project_id")
    if kind:
        params["kind"] = kind
    if blocked is not None:
        params["blocked"] = "true" if blocked else "false"
    query = ("?" + "&".join(f"{k}={v}" for k, v in params.items())) if params else ""
    try:
        return _api_request("GET", f"/v1/queue{query}")
    except MCPToolError as err:
        if err.status_code == 403 and _is_actor_less_error(err):
            _raise_actor_required("Reading the work stack", err)
        raise


def queue_move(project_id: int, item_ids: list) -> dict:
    """Move items in the stack — guarded by dependencies, stored as the 244 queue labels.

    Calls POST /api/v1/queue/reorder. item_ids is the desired relative order of
    the named items of ONE project; unlisted items keep their order and land
    after. The order is written as the queue:<actorId>:<position> label
    positions of WIKI4AI-244 — no new ordering storage exists.

    The guard: an item must never end up below something it waits for (native
    dependsOn of 236 or an after: label of 244). A violating move is refused
    with 409 DEPENDENCY_BLOCKED naming every violated pair.

    Error codes: 400 — missing/duplicate ids. 403 — needs planner+ in the
    project. 404 — item not found. 409 — DEPENDENCY_BLOCKED, the move is refused
    and nothing changed.
    """
    project_id = _validate_positive_id(project_id, field="project_id")
    if not isinstance(item_ids, list) or not item_ids:
        raise MCPToolError("item_ids must be a non-empty list of work item ids.",
                          status_code=400)
    cleaned = [_validate_positive_id(i, field="item_ids[]") for i in item_ids]
    try:
        return _api_request("POST", "/v1/queue/reorder",
                            {"projectId": project_id, "itemIds": cleaned})
    except MCPToolError as err:
        if err.status_code == 403 and _is_actor_less_error(err):
            _raise_actor_required("Reordering the work stack", err)
        raise


def queue_cancel(work_item_id: int, reason: str, dependents: str = "keep",
                 redirect_to: Optional[int] = None) -> dict:
    """Retire a work item with a mandatory reason and an explicit choice for its dependents.

    Calls POST /api/v1/work-items/{id}/cancel. Nothing is deleted; the item
    lands in 'cancelled' and the reason goes into the thread.

    Args:
        reason: mandatory — a retired item without a stated reason is refused 400.
        dependents: what to do with items waiting for this one:
            'keep' (default) — drop the dependency edges, dependents run free;
            'cancel' — retire the dependents too, with the same reason;
            'redirect' — re-point the edges onto redirect_to (cycle-checked).
        redirect_to: required when dependents='redirect'.

    Error codes: 400 — no reason / bad dependents value. 403 — worker role may
    propose, not retire (needs planner+). 404 — unknown item or redirect target.
    409 — CANCEL_REQUIRES_RELEASE (the item is claimed/running: the holding
    agent must release it first) or DEPENDENCY_CYCLE on a redirect.
    """
    work_item_id = _validate_positive_id(work_item_id, field="work_item_id")
    if not reason or not str(reason).strip():
        raise MCPToolError("cancel requires a non-empty reason.", status_code=400)
    if dependents not in ("keep", "cancel", "redirect"):
        raise MCPToolError("dependents must be one of keep|cancel|redirect.",
                          status_code=400)
    body = {"reason": reason, "dependents": dependents}
    if redirect_to is not None:
        body["redirectTo"] = _validate_positive_id(redirect_to, field="redirect_to")
    return _api_request("POST", f"/v1/work-items/{work_item_id}/cancel", body)


def queue_add(project_id: int, title: str, description: Optional[str] = None,
              priority: Optional[str] = None, labels: Optional[list] = None,
              campaign: Optional[str] = None, depends_on: Optional[list] = None,
              external_ref: Optional[str] = None) -> dict:
    """Add an item to the stack in one call: create + dependencies + campaign membership.

    Composes the existing doors — POST /work-items, POST /work-items/{id}
    /dependencies, and campaign membership via GET /campaigns + POST
    /campaigns/{id}/items. The item starts in 'backlog'; the system moves it to
    'ready' when its dependencies are met (WIKI4AI-236). A cycle or a missing
    dependency target is refused by the backend (409/404) and the created item
    is reported so nothing is lost.

    Args:
        labels: pass ['kind:bug'] to file a bug — the convention queue_next uses.
        campaign: exact campaign name; an unknown name is created (campaigns are
            global, the 236 rule).
        depends_on: work item ids this item waits for.

    Error codes: 400 — bad values. 403 — no write role in the project. 404 —
    unknown dependency target. 409 — external_ref taken, or DEPENDENCY_CYCLE.
    """
    project_id = _validate_positive_id(project_id, field="project_id")
    body = {"projectId": project_id, "title": title}
    if description is not None:
        body["body"] = description
    if priority is not None:
        body["priority"] = priority
    if labels is not None:
        body["labels"] = labels
    if external_ref is not None:
        body["externalRef"] = external_ref
    item = _api_request("POST", "/v1/work-items", body)

    warnings = []
    if depends_on:
        cleaned = [_validate_positive_id(i, field="depends_on[]") for i in depends_on]
        try:
            _api_request("POST", f"/v1/work-items/{item['id']}/dependencies",
                         {"dependsOn": cleaned})
        except MCPToolError as err:
            warnings.append(f"item created but dependencies refused: {err.message}")
    if campaign:
        campaigns = _api_request("GET", "/v1/campaigns") or []
        match = next((c for c in campaigns if c.get("name") == campaign), None)
        if match is None:
            match = _api_request("POST", "/v1/campaigns", {"name": campaign})
        try:
            _api_request("POST", f"/v1/campaigns/{match['id']}/items",
                         {"workItemId": item["id"]})
        except MCPToolError as err:
            warnings.append(f"item created but campaign membership refused: {err.message}")
    result = dict(item)
    if warnings:
        result["warnings"] = warnings
    return result


def queue_update(work_item_id: int, title: Optional[str] = None,
                 description: Optional[str] = None, priority: Optional[str] = None,
                 labels: Optional[list] = None, depends_on: Optional[list] = None,
                 reason: Optional[str] = None) -> dict:
    """Edit a stack item (and optionally its dependencies) — the card's §3 door.

    Composes PUT /work-items/{id} (PATCH semantics, audit comment on state
    changes) and POST /work-items/{id}/dependencies for new dependencies. An
    agent currently holding the item sees the change through the item's comment
    thread and inbox.

    Error codes: as workitem_update; a cycle in depends_on is 409 DEPENDENCY_CYCLE.
    """
    work_item_id = _validate_positive_id(work_item_id, field="work_item_id")
    body = {}
    if title is not None:
        body["title"] = title
    if description is not None:
        body["body"] = description
    if priority is not None:
        body["priority"] = priority
    if labels is not None:
        body["labels"] = labels
    if reason is not None:
        body["reason"] = reason
    item = _api_request("PUT", f"/v1/work-items/{work_item_id}", body) if body else {}
    if depends_on:
        cleaned = [_validate_positive_id(i, field="depends_on[]") for i in depends_on]
        _api_request("POST", f"/v1/work-items/{work_item_id}/dependencies",
                     {"dependsOn": cleaned})
    return item


def workitem_external_create(work_item_id: int, source: str, project_ref: str,
                             issue_type: Optional[str] = None) -> dict:
    """Create one issue in the tracker through the external adapter and bind it.

    Calls POST /api/v1/work-items/{id}/external/create — the stack form's
    „vytvoriť Jira úlohu cez adaptér" (WIKI4AI-237 §2). WIKI4AI-231 MR3 could
    move and comment on an issue the item already pointed at; this is the door
    that produces that issue, and it is the same adapter: the tracker
    credential lives in server configuration only, so no token travels through
    this call in either direction and the request cannot name a tracker host.

    The created issue's summary is the item's title and its description the
    item's body — the two systems cannot be told two different jobs — and the
    ref the tracker returns is bound through the item's own update path, so the
    binding is audited like any other field change.

    Args:
        source: 'jira' or 'github' — which adapter speaks this tracker.
        project_ref: where to file it: a Jira project key ('SMOKE') or a GitHub
            repository ('owner/repo').
        issue_type: Jira only, optional; the adapter's default ('Task') is used
            when omitted. A tracker without that type refuses the create with
            its own answer rather than substituting a different type.

    Error codes: 400 — missing source/project_ref, unknown source. 403 — the
    actor is below 'planner' in this project (a worker may propose, not file).
    404 — unknown item, or an item in a private project you cannot see.
    409 — ALREADY_BOUND (the item already has an external_ref; nothing was
    created) or the ref is taken by another item — then the message names the
    tracker issue that exists unlinked, because the two systems have no shared
    transaction. 503 — the tracker is not configured or refused the create.
    """
    work_item_id = _validate_positive_id(work_item_id, field="work_item_id")
    if not source or str(source).strip().lower() not in ("jira", "github"):
        raise MCPToolError("source must be 'jira' or 'github' — wiki4ai does not"
                          " guess which tracker an issue is filed into.", status_code=400)
    if not project_ref or not str(project_ref).strip():
        raise MCPToolError("project_ref is required: a Jira project key ('SMOKE') or a"
                          " GitHub repository ('owner/repo').", status_code=400)
    body = {"source": str(source).strip().lower(), "projectRef": str(project_ref).strip()}
    if issue_type is not None:
        body["issueType"] = issue_type
    return _api_request("POST", f"/v1/work-items/{work_item_id}/external/create", body)


def workitem_update(work_item_id: int, title: Optional[str] = None,
                    description: Optional[str] = None, status: Optional[str] = None,
                    priority: Optional[str] = None, labels: Optional[list] = None,
                    reason: Optional[str] = None, touches: Optional[list] = None,
                    clear_external_ref: Optional[bool] = None) -> dict:
    """Change a work item. PATCH semantics: a field you omit is left as it is.

    Calls PUT /api/v1/work-items/{id}.

    A state change writes a comment (WIKI4AI-216). Any change of state appends a 'status'
    comment naming who made the change and why, so a card that moves while nobody thought
    to write about it is still attributable. The incident this prevents: item 5 went
    'backlog' -> 'ready' on 2026-11-18 through a legacy token with no actor, and two
    managers spent an afternoon on it — the audit trail answered 'when' and 'into what'
    and said nothing about 'who' or 'why'. Send `reason` with the sentence; without it the
    comment records 'bez dôvodu', which is honest but says nothing. The reason is not a
    field of the item and is never stored on it — its only home is that comment.

    Hard rule enforced in the MCP layer (WIKI4AI-158): status='claimed' is refused
    HERE, before any HTTP request is sent. 'claimed' is reachable only through
    workitem_claim, because a claim is what writes the assignee, the claim token and
    the lease; an update that could set it would produce a held item nobody holds.

    Error codes this tool can return:
    400 — refused by the MCP server before any HTTP request is sent: status 'claimed'
    (see the MCPToolError line below), an unknown status value, a blank title, or a
    work_item_id that is not a positive integer.
    403 — the item is in a public project the caller has no write role in.
    404 — the item does not exist, or it is in a private project the caller cannot see.
    409 — an illegal status transition (the message lists the legal ones), a duplicate
    external_ref, or 'review' -> 'done' without a 'result' comment: that body starts
    with the token RESULT_COMMENT_REQUIRED, so write
    workitem_comment(work_item_id, 'result', ...) and retry.
    422 — only when you send `reason`: the automatic 'status' comment of WIKI4AI-216 goes
    through the secret guard of WIKI4AI-234, and a reason carrying a vault value is
    refused. The state change rolls back with it, so the item stays where it was — a board
    whose own thread contradicts it is worse than a refused move. Send a reason that does
    not contain the secret.
    MCPToolError — status 'claimed'. This never reaches the backend: the MCP layer
    refuses it locally, because only workitem_claim writes the assignee, the claim token
    and the lease that 'claimed' is supposed to describe.

    Args:
        work_item_id: id of the item to change.
        title: new title (at most 255 characters).
        description: sent as the backend field `body`.
        status: target state. It must be a legal transition from the current state
            ('backlog' -> 'ready', 'ready' -> 'claimed' is NOT one of them here,
            'running' -> 'review', 'review' -> 'done', ...). Keeping the same state
            is allowed. 'claimed' -> MCPToolError, no request sent.
        priority: 'low' | 'medium' | 'high'.
        labels: null/omitted = keep labels; [] = remove all labels.
        reason: optional, at most 500 characters. Why the change is being made. It is not
            a field of the item and is never stored on it; it is written into the
            automatic 'status' comment that a state change now leaves behind. Omitted or
            blank is recorded there as 'bez dôvodu'.
        touches: WIKI4AI-220. Declared touches — file globs and 'branch:<name>' entries.
            Same PATCH semantics as labels: omitted = keep, [] = clear. Rewriting them
            (or moving the item into 'running') runs the overlap check against the
            project's other active items; the response then carries `overlapWarnings`
            and both holders get an 'overlap' inbox event.
        clear_external_ref: WIKI4AI-237 follow-up — the additive unbind signal.
            true releases the item's external-tracker binding; omitted or false
            keeps it, and the older semantics of this tool are untouched (there
            is no external_ref parameter here, so nothing could clear it before).
            Releasing never writes to the tracker — it is a wiki4ai-side decision
            about a local column. The unbind leaves an 'external_unbound' event
            on the item's timeline naming the reference that was cut.

    Returns:
        The updated WorkItemDTO with its new `version`.
    """
    work_item_id = _validate_positive_id(work_item_id, field="work_item_id")
    _reject_claimed_status(status, tool="workitem_update")
    normalized_status = _normalize_work_item_status(status)

    body = {
        "title": str(title).strip() if title is not None else None,
        "body": description,
        "status": normalized_status,
        "priority": str(priority).strip().lower() if priority else None,
        "labels": labels,
        # WIKI4AI-220: omitted keeps, [] clears — the filter below drops None but
        # lets an empty list through, which is exactly the difference.
        "touches": touches,
        # WIKI4AI-216: not a column of the item. It travels to the automatic 'status'
        # comment and nowhere else, which is why an omitted reason is not a missing field
        # on the item but a missing sentence in the thread.
        "reason": reason.strip() if reason is not None else None,
        # WIKI4AI-237 follow-up: the unbind signal. The None filter below drops an
        # omitted flag, so a caller that never sends it cannot observe a difference.
        "clearExternalRef": clear_external_ref,
    }
    return _api_request("PUT", f"/v1/work-items/{work_item_id}",
                        {k: v for k, v in body.items() if v is not None})


def workitem_comment(work_item_id: int, kind: str, payload: Optional[dict] = None,
                     body: Optional[str] = None, body_file: Optional[str] = None) -> dict:
    """Append a comment to a work item. The payload contract of the kind is enforced by the backend.

    Calls POST /api/v1/work-items/{id}/comments. The author is the actor of this
    credential — the API has no author field, so a comment cannot be attributed to
    somebody else.

    SAFE WRITING (WIKI4AI-243). Agents that write comments through `python3 -c "..."`
    or curl with the text in double quotes lose backticked identifiers: the shell runs
    them as command substitution and the stored comment silently loses the code names
    (two agents, one evening, MyHood WI 54 comments #526 and #548). This tool therefore
    accepts the text WITHOUT the shell ever seeing it:
      - body: the text as a direct tool argument (the MCP transport is JSON — no shell
        is involved when you call this tool; call the tool instead of shelling out);
      - body_file: a path to a file holding the text — the bytes are read here and
        posted verbatim, backticks and all.
    When you must use a shell, write the file with a QUOTED heredoc (cat > note.md <<
    'EOF' ... EOF) and post it with --body-file / curl --data @file. Never put the text
    in double quotes on the command line.

    The backend may answer with an advisory 'warnings' list when the body looks like a
    substitution already happened (double spaces where `code` was). The comment is
    stored exactly as sent either way — the warning never rejects or edits anything.
    Two more advisories share that channel (WIKI4AI-263): a 'question' whose
    'default_if_no_answer' would perform a privileged action (merge, deploy, host
    change) gets a warning naming the policy doors (auto_approval_policy WIKI4AI-238,
    approval_request WIKI4AI-240) and the response flag 'defaultRequiresPolicy': true;
    and any comment citing '#<id>' of an OPEN question of the same item gets a warning
    suggesting the closure door — a decision with 'answers_question_id': <id> — because
    prose that discusses a question never closes it.

    NAMING A COLLEAGUE (WIKI4AI-213). Writing @<handle> in the body delivers the comment
    into that actor's inbox, on any item: you do not have to file a handoff, and the other
    agent does not have to own or have created the item. Handles are lowercase and
    hyphen-joined ('owner-opus', 'dsh219-3082-manager'); GET /api/v1/actors lists them.
    Three things the response tells you, because a mention that silently goes nowhere is
    the failure this card exists for:
      - a handle-shaped token that names no actor ('@dsh219-3082-managerr') is reported in
        'warnings' — a typo cannot look like a delivered message;
      - an actor that is not a member of this project is NOT delivered to, and the warning
        says so: a mention is not a way to grant read access across projects;
      - '@param', 'user@example.com' or a URL fragment are text, not mentions, and stay
        silent. A mention of the author, or of an actor who already receives every comment
        on this item, writes nothing: the inbox would show the same comment twice.

    CORRECTING A COMMENT (WIKI4AI-243). Comments are immutable; there is no edit and no
    delete. Put 'supersedes_comment_id': <id> in the payload: the new comment then
    replaces your earlier comment of the same work item, and reading the comments
    reports the replaced one with the added field 'supersededBy'. Only the author of
    the target may supersede it (403 otherwise); a target that does not exist on this
    item is 422.

    Error codes this tool can return:
    422 — the payload breaks the contract of its kind: kind='handoff' without 'to_handle'
    or 'context', kind='result' without 'where' / 'next' / 'artifacts', and so on. This
    is NOT a JSON syntax error and not a malformed request: the request was parsed and
    understood, and its payload does not satisfy the contract of the kind. The message
    names the kind and the keys it expected, so fix the payload rather than the JSON.
    400 — refused by the MCP server for an unknown kind, a payload that is not an
    object, or a body_file that cannot be read; no request is sent in those cases. From
    the backend it means a required field of the request is absent, e.g. no body at all.
    400 and 422 are different failures: 400 means the request was malformed, 422 means
    it was understood.
    403 — the item's project is public and the caller has no role there, this
    credential names no actor, or payload 'supersedes_comment_id' names a comment
    written by another actor.
    404 — the item does not exist or is in a private project the caller cannot see.
    409 — the 'done' invariant: an item may enter 'done' only when it has a 'result'
    comment; the body starts with the token RESULT_COMMENT_REQUIRED.

    Args:
        work_item_id: id of the item.
        kind: 'status' | 'blocker' | 'result' | 'handoff' | 'note' | 'decision'
            | 'review' | 'question' | 'approval_request'.
            Validated here before any request.
        payload: structured details. Contract per kind (422 when broken):
            result   -> 'where', 'next', 'artifacts' (a list)
            blocker  -> 'blocking', 'needs_human' (true/false)
            handoff  -> 'to_handle' (handle of an existing ACTIVE actor), 'context'
            decision -> 'what', 'why', 'applies_to'
            review   -> 'verdict' ('ok' | 'ok-with-notes' | 'blocker')
                   plus optional 'change_id' — the change this verdict judges. Without it
                   the review is of the work item as a whole and clears no merge gate.
            question (WIKI4AI-246) -> 'blocking' (true/false), 'deadline' (ISO 8601
                   date or date-time), 'default_if_no_answer' (non-empty text);
                   optional 'options' (a list) and 'recommended' (one of the options).
            approval_request (WIKI4AI-240) -> 'host', 'command', 'reason', 'risk',
                   'rollback', 'verification' (all non-empty text), optional 'patch'.
                   A request for a change on the HOST machine — outside the agent's
                   borders. NEVER put a secret value (token, password) in any field:
                   reference it out-of-band, e.g. 'credential: vault entry 74'. While
                   waiting, move the item to 'blocked' (workitem_update) and record a
                   'blocker' with needs_human=true (WIKI4AI-151). The Approve/Deny
                   decision is made by a human over REST (POST /api/v1/work-items/{id}
                   /approvals/{requestId}/decision — not an MCP tool) and reaches you
                   as a 'decision' comment in your inbox; the request then reads
                   approvalStatus approved|denied.
            status/note -> payload optional
            WIKI4AI-243 added the optional key 'supersedes_comment_id' (see above).
            WIKI4AI-240: never hand-write 'approval_request_comment_id' or
            'approval_outcome' into a payload — the decision door writes them (422).
        body: the comment text directly (WIKI4AI-243). Wins over a payload text key.
        body_file: path to a UTF-8 file holding the comment text (WIKI4AI-243). Wins
            over 'body'. The file's content is sent verbatim — the safe way to carry
            backticks, quotes or newlines.
        The backend also requires a non-empty text body. Resolution order: body_file,
        body, payload['body'] (also accepted: 'summary', 'text', 'note'); when all are
        absent the MCP layer writes a placeholder so the comment is not lost to a 400
        the agent did not cause.

    Returns:
        The created WorkItemCommentDTO: id, workItemId, authorActorId, kind, body,
        payload, createdAt — plus, when the body shows traces of a failed shell
        substitution, an advisory 'warnings' list (WIKI4AI-243).
    """
    work_item_id = _validate_positive_id(work_item_id, field="work_item_id")
    normalized_kind = (kind or "").strip().lower()
    if normalized_kind not in WORK_ITEM_COMMENT_KINDS:
        raise MCPToolError(
            f"Invalid kind '{kind}': allowed values are {', '.join(WORK_ITEM_COMMENT_KINDS)}. "
            "Rejected by the MCP server before any HTTP request was sent.",
            status_code=400,
        )
    if payload is not None and not isinstance(payload, dict):
        raise MCPToolError(
            "payload must be an object (a JSON object), not a list or a scalar.",
            status_code=400,
        )

    text = _resolve_comment_text(body, body_file, normalized_kind, payload)

    request_body = {
        "kind": normalized_kind,
        "body": text,
        "payload": payload,
    }
    try:
        return _api_request("POST", f"/v1/work-items/{work_item_id}/comments",
                            {k: v for k, v in request_body.items() if v is not None})
    except MCPToolError as err:
        if err.status_code == 403 and _is_actor_less_error(err):
            _raise_actor_required("Writing a work item comment", err)
        if err.status_code == 422:
            raise MCPToolError(
                f"422 — the payload of kind '{normalized_kind}' breaks its contract: "
                f"{_COMMENT_CONTRACTS[normalized_kind]}. This is not a JSON syntax error — the "
                f"request was understood. Backend said: {err.message}",
                status_code=422,
                details=err.details,
            ) from None
        raise


def _resolve_comment_text(body: Optional[str], body_file: Optional[str],
                          kind: str, payload: Optional[dict]) -> str:
    """The comment text, in the order body_file > body > payload text key > placeholder.

    WIKI4AI-243: body_file is read here, from disk, and posted verbatim — the whole
    point is that the text never passes through a shell that would eat backticks. A
    file that cannot be read is refused BEFORE any HTTP request: silently falling back
    to another source would post text the caller did not mean to post.
    """
    if body_file is not None and str(body_file).strip():
        import pathlib
        try:
            text = pathlib.Path(str(body_file)).read_text(encoding="utf-8")
        except OSError as exc:
            raise MCPToolError(
                f"body_file '{body_file}' could not be read: {exc}. The request was NOT sent. "
                "Write the file first (a quoted heredoc: cat > note.md << 'EOF' ... EOF) "
                "and pass its path.",
                status_code=400,
            ) from None
        if text.strip():
            return text.strip()
    if body is not None and str(body).strip():
        return str(body).strip()
    return _comment_body(kind, payload)


def workitem_comment_supersede(work_item_id: int, comment_id: int,
                               reason: Optional[str] = None,
                               body_file: Optional[str] = None) -> dict:
    """Correct one of YOUR OWN comments by appending its replacement (WIKI4AI-243).

    Comments are immutable — the API has no PUT, PATCH or DELETE for them and never
    will (four enforcement layers; see the backend docs). The supported correction is a
    NEW append-only comment carrying payload 'supersedes_comment_id'; the read then
    reports the replaced comment with the added field 'supersededBy'. This tool is the
    ergonomic door to exactly that POST — nothing is edited, nothing is deleted.

    The replacement text comes from body_file when given (safe from shell quoting),
    otherwise it is generated: 'Supersedes comment #<id>.' plus the reason.

    Error codes this tool can return:
    403 — the target comment was written by another actor (only its author may
        supersede it), or this credential names no actor.
    422 — the target comment does not exist on this work item.
    400 — body_file could not be read; no request was sent.

    Args:
        work_item_id: id of the item whose comment is being corrected.
        comment_id: id of YOUR comment that is being replaced.
        reason: optional one-line reason for the correction; stored in the new
            comment's payload and body so the discussion says WHY there are two versions.
        body_file: optional path to a UTF-8 file with the corrected text — the safe
            way to carry backticks (the incident this story answers).

    Returns:
        The created replacement comment (WorkItemCommentDTO). The replaced comment
        gains 'supersededBy' pointing at it when the comments are read.
    """
    work_item_id = _validate_positive_id(work_item_id, field="work_item_id")
    comment_id = _validate_positive_id(comment_id, field="comment_id")

    text = None
    if body_file is not None and str(body_file).strip():
        text = _resolve_comment_text(None, body_file, "note", None)
    if not text:
        text = f"Supersedes comment #{comment_id}."
        if reason and str(reason).strip():
            text += f" Reason: {str(reason).strip()}"

    payload: dict = {"supersedes_comment_id": comment_id}
    if reason and str(reason).strip():
        payload["reason"] = str(reason).strip()

    try:
        return _api_request("POST", f"/v1/work-items/{work_item_id}/comments",
                            {"kind": "note", "body": text, "payload": payload})
    except MCPToolError as err:
        if err.status_code == 403 and _is_actor_less_error(err):
            _raise_actor_required("Superseding a work item comment", err)
        raise


def workitem_comment_retract(work_item_id: int, comment_id: int, reason: str) -> dict:
    """Mark one comment as withdrawn, keeping the audit (WIKI4AI-217).

    Comments are immutable — nothing here edits or deletes the comment's row. The
    backend appends a retraction comment (payload key 'retracts_comment_id' plus the
    reason) and the read then reports the target with the added fields 'retracted':
    true, 'retractedBy' and 'retractionReason'. The retracted comment drops out of
    every actor's inbox streams — agents stop re-reading a statement that was
    withdrawn — while remaining in the item's comment list and in the audit.

    Only the comment's author may retract it (or an ADMIN user). Retracting twice is
    a retry, not a second statement: the same view comes back and no second audit
    row is appended.

    Error codes this tool can return:
    400 — 'reason' is missing or blank; no request was sent. A retraction without a
        reason is the confusion this story exists to end.
    403 — the comment was written by another actor and you are no ADMIN, or this
        credential names no actor.
    404 — no comment with that id on this work item.

    Args:
        work_item_id: id of the item whose comment is retracted.
        comment_id: id of the comment to retract.
        reason: why it is withdrawn; required, non-blank, shown to every reader.

    Returns:
        The target comment annotated with 'retracted': true, 'retractedBy' and
        'retractionReason'.
    """
    work_item_id = _validate_positive_id(work_item_id, field="work_item_id")
    comment_id = _validate_positive_id(comment_id, field="comment_id")
    if not reason or not str(reason).strip():
        raise MCPToolError(
            "A retraction needs a non-blank 'reason': readers must see why the comment was"
            " withdrawn. Rejected by the MCP server before any HTTP request was sent.",
            status_code=400,
        )

    try:
        return _api_request("POST",
                            f"/v1/work-items/{work_item_id}/comments/{comment_id}/retract",
                            {"reason": str(reason).strip()})
    except MCPToolError as err:
        if err.status_code == 403 and _is_actor_less_error(err):
            _raise_actor_required("Retracting a work item comment", err)
        raise


def workitem_comment_get(work_item_id: int, comment_id: int) -> dict:
    """Read ONE comment of a work item in full — whole body, whole payload (WIKI4AI-248).

    Calls GET /api/v1/work-items/{workItemId}/comments/{commentId}. This is the tool an
    agent reaches for when it is HOLDING a comment id — from an inbox item, from
    'supersededBy', from 'retractedBy', from 'decisionCommentId' — and wants that one
    comment without paging through the item's discussion and without a helper script.

    It is not a workaround for truncation. The comment list never truncated these bodies;
    what was missing was a way to address one comment by id. The response is the same
    WorkItemCommentDTO a list entry is: id, workItemId, authorActorId, kind, body,
    payload, createdAt (+ createdAtLocal), and the derived fields when they apply
    ('supersededBy', 'retracted'/'retractedBy'/'retractionReason', 'approvalStatus').

    Access is the backend's, unchanged: the same rule that guards the comment list of the
    item. This tool authorizes nothing of its own.

    Error codes this tool can return:
    400 — work_item_id or comment_id is not a positive integer; refused by the MCP
        server before any HTTP request is sent.
    403 — the item is in a public project your credential has no role in.
    404 — no comment with that id on this work item. A comment that exists on a
        DIFFERENT work item answers with the identical 404 and the identical message,
        on purpose: this endpoint must not tell you whether an id exists somewhere you
        are not allowed to look. The same 404 also covers an item that does not exist
        or sits in a private project you cannot see.

    Args:
        work_item_id: id of the item whose comment is being read (path).
        comment_id: id of the comment to read (path).

    Returns:
        The comment as WorkItemCommentDTO, with its complete 'body' and complete
        'payload' — no pagination, no truncation.
    """
    work_item_id = _validate_positive_id(work_item_id, field="work_item_id")
    comment_id = _validate_positive_id(comment_id, field="comment_id")
    return _api_request("GET", f"/v1/work-items/{work_item_id}/comments/{comment_id}")


def comment_get(comment_id: int) -> dict:
    """Read one comment by its id ALONE — no work item needed (WIKI4AI-263).

    Calls GET /api/v1/comments/{commentId}. Comment ids are global, but until this
    door existed the only way to read one comment by id was the nested endpoint,
    which forces you to already know the work item — and an agent holding a comment
    id from an inbox item, a 'supersededBy', a 'decisionCommentId' or a pasted '#id'
    reference often knows the id and nothing else. Guessing the item means 404s that
    look like missing comments.

    The response is the same WorkItemCommentDTO the nested read gives: id, workItemId,
    authorActorId, kind, body, payload, createdAt (+ createdAtLocal) and the derived
    fields when they apply ('supersededBy', 'retracted'/'retractedBy'/
    'retractionReason', 'approvalStatus').

    Access is the backend's comment-read rule, unchanged: your credential must have a
    role in the project that owns the comment's item. A comment in a foreign PUBLIC
    project is 403; a comment behind a foreign PRIVATE project is 404 with the exact
    sentence an unknown id gets — this endpoint is not an id oracle.

    Error codes this tool can return:
    400 — comment_id is not a positive integer; refused by the MCP server before any
        HTTP request is sent.
    403 — the comment's item is in a public project your credential has no role in.
    404 — no comment with that id, or the comment sits behind a private project you
        cannot see; both answer with the identical message on purpose.

    Args:
        comment_id: id of the comment to read.

    Returns:
        The comment as WorkItemCommentDTO, with its complete 'body' and 'payload'.
    """
    comment_id = _validate_positive_id(comment_id, field="comment_id")
    return _api_request("GET", f"/v1/comments/{comment_id}")


# ─── Decision register (WIKI4AI-229) ─────────────────────────────────────────

def workitem_decision(work_item_id: int, what: Optional[str] = None, why: Optional[str] = None,
                      applies_to: Optional[str] = None,
                      body: Optional[str] = None, body_file: Optional[str] = None,
                      supersedes_decision_id: Optional[int] = None,
                      answers_question_id: Optional[int] = None) -> dict:
    """Record a decision, optionally replacing an earlier one (WIKI4AI-229).

    A decision is an ordinary append-only comment of kind 'decision' with the payload
    contract what / why / applies_to (WIKI4AI-149) — this tool is the ergonomic door
    that fills that contract correctly and never loses backticks to a shell (the text
    travels as a tool argument or a body_file, never through a command line).

    REPLACING A DECISION (the card's „nahrádza“). Pass supersedes_decision_id=<id of
    the decision comment being replaced>: the new decision then appears in the item's
    register as the successor, and the replaced decision reads back as
    'decisionStatus': 'superseded' with 'supersededByDecision' pointing here. Chains
    work (A→B→C): the current view then shows exactly C. Only the decision's author
    may replace it — or an ADMIN user, which is how a director decision (D-xx) gets
    retired by the registry's owner; the ADR-#577 confusion the card ends was a valid-
    looking decision nobody could retire.

    ANSWERING A QUESTION (WIKI4AI-263). Pass answers_question_id=<id of an open
    question comment>: the decision then CLOSES that question — it leaves the project's
    open-question list (project_questions state=open) and reads back as answered with
    answeredByCommentId pointing here. The MyHood incident this answers: a question
    was discussed across a dozen comments and never formally closed, so the board kept
    showing it as waiting. Citing '#<id>' in prose is not closure; this parameter is.
    The target must be a 'question' comment on THIS work item — anything else is 422.

    What is NOT a decision replacement: retract (WIKI4AI-217, workitem_comment_retract)
    withdraws a comment entirely; supersedes_comment_id (WIKI4AI-243) corrects your own
    comment of any kind. The decision key relates decisions to decisions.

    Error codes this tool can return:
    400 — what/why/applies_to missing or blank, or body_file unreadable; refused by the
        MCP server before any HTTP request. From the backend: no text body at all.
    403 — supersedes_decision_id names a decision written by another actor and you are
        no ADMIN, or this credential names no actor.
    404 — the work item does not exist or is in a private project you cannot see.
    422 — the target of supersedes_decision_id is not a decision comment on this work
        item (a note cannot be replaced by a decision, and an id from another item is
        not a correction of this one); likewise answers_question_id not naming an open
        question of this item.

    Args:
        work_item_id: id of the item the decision applies to.
        what: the decision itself (payload 'what', required by the contract).
        why: the reasoning (payload 'why', required).
        applies_to: scope the decision binds to (payload 'applies_to', required).
        body: optional comment text; defaults to the 'what' text.
        body_file: optional path to a UTF-8 file with the text — safe for backticks.
        supersedes_decision_id: optional id of the decision comment this one replaces.
        answers_question_id: optional id of the question comment this decision closes
            (WIKI4AI-263).

    Returns:
        The created decision comment (WorkItemCommentDTO). Reading the register
        (workitem_decisions) then reports the replaced decision as superseded.
    """
    work_item_id = _validate_positive_id(work_item_id, field="work_item_id")
    for name, value in (("what", what), ("why", why), ("applies_to", applies_to)):
        if value is None or not str(value).strip():
            raise MCPToolError(
                f"'{name}' is required and non-blank: the decision contract (WIKI4AI-149) "
                "guarantees every reader finds what/why/applies_to. Rejected by the MCP "
                "server before any HTTP request was sent.",
                status_code=400,
            )
    payload: dict = {
        "what": str(what).strip(),
        "why": str(why).strip(),
        "applies_to": str(applies_to).strip(),
    }
    if supersedes_decision_id is not None:
        payload["supersedes_decision_id"] = _validate_positive_id(
            supersedes_decision_id, field="supersedes_decision_id")
    if answers_question_id is not None:
        payload["answers_question_id"] = _validate_positive_id(
            answers_question_id, field="answers_question_id")

    # Text: body_file (read verbatim, the WIKI4AI-243 safety) > body > the 'what'
    # itself. A decision's body is its statement, so unlike workitem_comment there is
    # no placeholder — 'what' is already the sentence the reader needs.
    if body_file is not None and str(body_file).strip():
        text = _resolve_comment_text(None, body_file, "decision", None)
    elif body is not None and str(body).strip():
        text = str(body).strip()
    else:
        text = str(what).strip()

    try:
        return _api_request("POST", f"/v1/work-items/{work_item_id}/comments",
                            {"kind": "decision", "body": text, "payload": payload})
    except MCPToolError as err:
        if err.status_code == 403 and _is_actor_less_error(err):
            _raise_actor_required("Recording a decision", err)
        raise


def workitem_decisions(work_item_id: int, current: Optional[bool] = None,
                       page: int = 0, size: int = 50) -> dict:
    """Read an item's decision register: which decisions stand today (WIKI4AI-229).

    Calls GET /api/v1/work-items/{id}/decisions. The feed is the item's decision
    comments, oldest first, each with the derived 'decisionStatus': 'current' (stands
    today) or 'superseded' (replaced — 'supersededByDecision' names the successor).
    Retracted decisions (WIKI4AI-217) are never in the feed; they stay in the comment
    audit. current=True narrows to exactly what stands now — a chain A→B→C returns
    just C.

    Error codes this tool can return:
    400 — work_item_id is not a positive integer (refused here, no request sent).
    403 — the item is in a public project you have no role in.
    404 — the item does not exist or is in a private project you cannot see.

    Args:
        work_item_id: id of the item.
        current: True = only decisions standing today; None/False = every
            non-retracted decision, superseded ones annotated with their successor.
        page: 0-indexed page. size: 1..100.

    Returns:
        A Spring Page of decision comments: content (ids, bodies, payloads,
        decisionStatus, supersededByDecision), totalElements, page metadata.
    """
    work_item_id = _validate_positive_id(work_item_id, field="work_item_id")
    query = _query_string({
        "current": None if current is None else str(bool(current)).lower(),
        "page": page,
        "size": size,
    })
    return _api_request("GET", f"/v1/work-items/{work_item_id}/decisions{query}")


# ─── Inbox tools (WIKI4AI-158) ───────────────────────────────────────────────

def inbox_poll(actor_id: int, cursor: Optional[str] = None, limit: int = 50) -> dict:
    """Read an actor's inbox. This is the ONLY tool that reads it, and it never writes.

    Calls GET /api/v1/actors/{id}/inbox. A GET never moves the seen-marker — that is
    a property of the backend and the MCP layer does not work around it. To record
    that you have read something, call inbox_mark_seen; that separation is deliberate.
    The nextCursor a page returned is itself a valid argument for that call —
    inbox_mark_seen(actor_id, before=nextCursor) acknowledges everything the page covered
    in one request (WIKI4AI-245).

    Nine streams are returned in one chronological list: (1) items assigned to this
    actor, (2) comments on items this actor created or holds, (3) mentions — 'handoff'
    comments whose payload 'to_handle' is this actor's handle, (4) 'released' items that
    slipped away — a claim this actor held was taken back from it (lease_expired /
    stale_claim_cleared events), (5) change events — 'ci_finished'
    and 'review_requested' on a work item this actor owns or holds (WIKI4AI-230),
    plus 'ready_to_merge' once a review verdict clears a change's merge gate
    (WIKI4AI-230 part 5b), (6) decision requests awaiting a human — a 'question' comment
    whose deadline passed with no answer (WIKI4AI-246), and since WIKI4AI-238 also an
    undecided 'approval_request', which has no deadline because the agent is blocked the
    moment it asks — in a project whose escalation policy names this actor. The item
    carries the comment's payload, so the fallback a question agreed to, or the six
    fields of an approval, are readable without another call, (7) windows about to close —
    a 'window_closing' entry for an actor whose availability window ends within the
    configured threshold (WIKI4AI-251 MR2), (8) vault reads — a 'vault' entry for every
    granted read of a sensitive vault entry by ANOTHER agent of the same owner
    (WIKI4AI-151), (9) answers owed to a question this actor asked — a
    'question_answered' entry for every 'decision' comment whose payload carries
    'answers_question_id' pointing at one of this actor's own questions (WIKI4AI-269).

    That seventh stream is worth reading first. It is derived: no row of any table is
    written for it, its 'id' is the epoch second of the closing instant rather than a row
    id, and that is what makes it self-deduplicating — a window that stays inside the
    threshold is announced once, not on every poll. It is also the stream that tells an
    agent working on a machine which switches itself off (a host up only Mon–Fri
    07:00–21:30, say) that the door is closing before it closes, so the agent can push its
    work and stop cleanly instead of being cut off mid-task. The same comparison is what
    refuses a new claim with 409 WINDOW_CLOSING inside that window, so the warning and the
    refusal cannot disagree about when the door closes.

    The eighth stream, 'vault', is a projection of the vault read audit (WIKI4AI-264's
    log), not a table of its own: an item exists for a read that was granted, flagged
    sensitive, named a single entry, and was made by a different agent of the same owner
    — your own reads never appear in your own inbox. The item carries entryId, operation,
    sensitive and the reading agent's handle, and never any secret material, not even the
    entry's title. Its 'id' is a vault_read_audit id — a different id-space from event
    ids — so inbox_mark_seen never advances this stream: repeated reads of one (agent,
    entry) pair inside one page collapse into one item, and only returning the cursor
    opens the next episode.

    The ninth stream, 'question_answered', is derived from work_item_comments through the
    answer link a 'decision' comment carries when it closes a question (payload
    'answers_question_id', WIKI4AI-263): an item exists for the AUTHOR of the question the
    decision closes — even when the decision text never @mentioned them and the question
    sat on a card they do not own. The item is the decision: its 'id' is the decision
    comment id, its payload carries decisionCommentId, questionCommentId and
    questionBody. Two suppressions keep one fact in one item: if the decision @mentioned
    you the mention stream already carries it and question_answered stays silent, and if
    you created or hold the card the decision sits on, the comment stream carries it. A
    retracted decision, or a retracted question, hides the item. Like the vault stream,
    inbox_mark_seen never advances this stream — its position is a comment id, not an
    event id — only the cursor does.

    Every item carries 'stream' with one of: item, comment, mention, released, events,
    escalation, window_closing, vault, question_answered. The cursor carries one position
    per stream. A cursor written before the fifth, the sixth, the seventh, the eighth or
    the ninth stream is still accepted — the missing position means 0, which re-reads that
    one stream from its start. Do not treat a repeated event as a bug: it is the upgrade
    being late.

    Error codes this tool can return:
    400 — `limit` is not an integer, or is outside 1..50: refused by the MCP server
    before any HTTP request is sent, and the message names `limit`. From the backend it
    means an unreadable cursor or a non-numeric limit; both name the parameter. An
    actor_id that is not a positive integer is refused here too, with no request sent.
    A cursor of null or "" is the FIRST page and is never an error.
    403 — the inbox belongs to another actor, or the credential names an actor that is
    not this one.
    404 — the actor does not exist.

    Args:
        actor_id: whose inbox to read. The backend refuses another actor's inbox (403)
            unless the caller may see it.
        cursor: the opaque string from the previous page's nextCursor. None or "" is
            the FIRST page and is not an error — never invent a cursor, store the one
            you were given and send it back.
        limit: page size PER STREAM, 1..50, default 50. Validated here: a value
            outside the range is refused before any request is sent.

    Returns:
        {"items": [{"stream", "id", "workItemId", "kind", "title", "body", "payload",
        "createdAt"}], "nextCursor": str|null, "limit": int, "totalElements": int}
        nextCursor is null when a page is the last one for every stream.

        WIKI4AI-245: when a page left rows out, the answer also carries 'expiredCount'
        (rows whose 'expires_at' had already passed) and 'supersededCount' (rows a newer
        message replaced, or older than a 'resets_queue' directive of the same author).
        They are absent rather than 0 when nothing was left out: a page that skipped
        nothing has exactly the four keys above. This tool returns what the backend
        returned and adds no key of its own.
    """
    actor_id = _validate_positive_id(actor_id, field="actor_id")
    limit_int = _validate_inbox_limit(limit)
    query = _query_string({"cursor": cursor if cursor else None, "limit": limit_int})
    try:
        return _api_request("GET", f"/v1/actors/{actor_id}/inbox{query}")
    except MCPToolError as err:
        if err.status_code == 403 and _is_actor_less_error(err):
            _raise_actor_required("Reading an actor inbox", err)
        raise


def inbox_mark_seen(actor_id: int, event_id: Optional[int] = None,
                    before: Optional[str] = None) -> dict:
    """Move the actor's seen-marker. The write half of the inbox, kept apart from inbox_poll.

    Calls POST /api/v1/actors/{id}/inbox/mark-seen. Idempotent: calling it again with
    nothing new changes nothing and is not an error. The server, not the client,
    decides the value: an event_id is clipped to the highest event id that actually
    exists in this actor's stream, and the marker never moves backwards.

    Two ways to say how far you have read; WIKI4AI-245 adds the second one:
    - event_id: the highest event id you have seen.
    - before: an ISO 8601 timestamp — the marker moves to the newest event of this actor
      written before that instant — or the exact cursor a previous inbox_poll returned,
      which acknowledges everything that call covered (the higher of its two event-stream
      positions; the other positions name rows of other tables and mean nothing to a
      marker that is an event id). This is how you acknowledge a whole pause in one call
      instead of walking it id by id.
    - neither: everything that exists right now.

    Send both and eventId takes precedence: 'before' is ignored by the server, and the
    marker moves exactly as event_id alone would have moved it. That precedence is the
    server's rule, not this tool's — the MCP layer forwards both fields verbatim and
    decides nothing.

    The marker is an id of work_item_events and it acknowledges only the event-shaped
    streams. The 'vault' position of a cursor (WIKI4AI-151) is an id of vault_read_audit —
    a different id-space counting unrelated rows — so no mark-seen call, with event_id or
    with before=cursor, ever advances the vault stream: a vault item is retired only by
    polling inbox_poll with the cursor that carried it. The 'question_answered' position
    of a cursor (WIKI4AI-269) is an id of work_item_comments — a different id-space again
    — and the same rule holds for it: mark-seen never advances the question_answered
    stream, only the cursor does.

    The format of before is the server's rule too, and this tool does not parse it: a
    value that is neither an ISO 8601 instant nor a valid inbox cursor comes back as a
    400 naming 'before'. A blank before is read by the server as 'no before' at all, so
    it marks everything that exists right now.

    Error codes this tool can return:
    400 — event_id is not a positive integer: refused by the MCP server before any HTTP
    request is sent. From the backend it means 'eventId' is not a number or is negative,
    or that 'before' is neither an ISO 8601 timestamp nor an inbox cursor — that 400
    names 'before'.
    403 — the inbox belongs to another actor.
    404 — the actor does not exist.
    The marker is clamped by the server, not by you: an event_id above the highest event
    that actually exists in this actor's stream is lowered to that id, so you are never
    given a marker for events that do not exist yet, and the marker never moves
    backwards. A before that resolves to nothing — no event before that instant, a cursor
    at its start — changes nothing and is not an error. Calling this again with nothing
    new is not an error.

    Args:
        actor_id: whose marker to move.
        event_id: optional. Mark everything up to this event as read. Omit it to mark
            everything that exists right now.
        before: optional (WIKI4AI-245). An ISO 8601 timestamp or the inbox cursor from
            inbox_poll. Sent as {"before": ...} and resolved by the server, which clamps
            it the same way it clamps event_id. Ignored by the server when event_id is
            given too.

    Returns:
        {} on success (the backend answers 204 No Content). To see what is still
        unseen, GET /api/v1/actors/{id}/inbox/unseen (no MCP tool for it in this story).
    """
    actor_id = _validate_positive_id(actor_id, field="actor_id")
    event_id = _validate_positive_id(event_id, field="event_id")
    # WIKI4AI-245. 'before' goes out exactly as it came in. Validating its format here
    # would put a second, weaker opinion next to the server's — the backend already
    # answers a value that is neither an ISO instant nor an inbox cursor with a 400
    # naming 'before', and that answer is the contract.
    payload: dict = {}
    if event_id is not None:
        payload["eventId"] = event_id
    if before is not None:
        payload["before"] = before
    # Neither parameter: no body at all, which is the WIKI4AI-153 way of saying
    # "everything that exists right now". Unchanged.
    try:
        return _api_request("POST", f"/v1/actors/{actor_id}/inbox/mark-seen", payload or None)
    except MCPToolError as err:
        if err.status_code == 403 and _is_actor_less_error(err):
            _raise_actor_required("Marking an actor inbox as seen", err)
        raise


# ─── Project event feed tool (WIKI4AI-222) ───────────────────────────────────

def project_events(project_id: int, cursor: Optional[str] = None, limit: int = 50) -> dict:
    """Read the whole project's event feed — the observer's view a per-actor inbox is not.

    Calls GET /api/v1/projects/{id}/events. The watchdog of WIKI4AI-222 reads one
    endpoint instead of re-deriving state from every item and every comment: who fell
    from 'claimed' to 'ready', which leases expired, which handoffs were posted.

    Two streams merge into one chronological list: 'event' rows from work_item_events
    (created, status_changed, claimed, claim_released, lease_extended, lease_expired,
    stale_claim_cleared, deleted, ci_finished, review_requested) and 'comment' rows
    from work_item_comments (note, handoff, decision, ...; retracted ones withdrawn,
    WIKI4AI-217). A reaped lease carries actorHandle 'system/reaper' and the actor who
    lost it in subjectActorId/subjectActorHandle. A handoff carries its decoded toHandle.

    The cursor convention is the inbox's: one opaque string carrying one keyset
    position per stream, decided by the server, returned verbatim. A GET never
    advances anything — two calls with an unchanged cursor and no new rows return an
    empty items list (the card's AC).

    Error codes this tool can return:
    400 — limit outside 1..50 or a non-integer, refused here before any request and
    naming 'limit'; from the backend, a malformed cursor naming 'cursor'. A cursor of
    null or "" is the FIRST page and is never an error.
    403 — the project is public and the caller holds no role in it (feed needs viewer+).
    404 — the project does not exist or is a private project you cannot see.

    Args:
        project_id: the project observed.
        cursor: the opaque nextCursor from the previous page; None or "" = first page.
        limit: page size PER STREAM, 1..50, default 50.

    Returns:
        {"items": [{"stream", "id", "workItemId", "workItemTitle", "kind",
        "actorHandle", "subjectActorId", "subjectActorHandle", "toHandle", "body",
        "fromStatus", "toStatus", "payload", "createdAt", "createdAtUtc"}],
        "nextCursor": str, "limit": int, "totalElements": int}
    """
    project_id = _validate_positive_id(project_id, field="project_id")
    limit_int = _validate_inbox_limit(limit)
    query = _query_string({"cursor": cursor if cursor else None, "limit": limit_int})
    return _api_request("GET", f"/v1/projects/{project_id}/events{query}")


# ─── Project throughput tool (WIKI4AI-247) ───────────────────────────────────

def project_throughput(project_id: int, from_day: Optional[str] = None,
                       to_day: Optional[str] = None, group: str = "actor") -> dict:
    """Per-actor throughput of one project: closed items, merged MRs, median work time, idle and offline seconds.

    Calls GET /api/v1/projects/{id}/throughput. The card's question — do three agents
    do more than one? — answers as one call: the director reads the rows and sends the
    owner a daily report. A day is `from_day=<date>&to_day=<date>`; a bare date for
    `to_day` means the end of that day. The bounds accept an ISO date, a naive ISO
    date-time (wall clock in UTC), or an ISO date-time with an offset or 'Z'
    (2026-11-23T20:52:00+01:00) — the offset names an instant and is normalized to
    UTC (WIKI4AI-262: a zone-explicit rendering of this response's own `fromUtc` must
    feed back in cleanly).

    Every number is derived from work_item_events (V21), work_item_comments (V22),
    work_item_changes (V30) and the availability rows of WIKI4AI-251 — nothing is
    stored, no migration. The hold rule is WIKI4AI-239's: a hold opens at `claimed`
    and ends at `claim_released` / `lease_expired` / `stale_claim_cleared` or a
    `status_changed` out of `claimed`/`running`; overlapping holds are unioned, so an
    agent running three items is busy once, not three times.

    WIKI4AI-262 corrected three figures the incident of 2026-11-23 got wrong:
    - Work time runs from the FIRST ACTIVITY of the cycle — the claim, a transition
      into `running`, a comment the actor wrote, or a change the actor registered,
      whichever came first — to `done`, not from the claim alone. Samples under 60 s
      measure the transition, not the work: they are counted in
      `claimToDoneUnreliableSamples` and excluded from `claimToDoneMedianSeconds`,
      which is the median over `claimToDoneReliableSamples` only (null when none).
    - `idleSeconds` lives only inside the actor's EFFECTIVE availability window
      (recurring schedule + overrides; falling back to the windows of the resources
      the actor held reservations on, and to the whole window when neither exists —
      no schedule has ever meant available around the clock). Seconds outside that
      window are `offlineSeconds`: a machine switched off per its schedule is
      offline, not idle. `availableSeconds` + `offlineSeconds` = the window.
    - A merged MR counts when its merge was OBSERVED in the window (V30 has no
      mergedAt; `updated_at` is the trail's only timestamp — changes registered
      before the window but observed merged inside it are flagged in
      `mergedMrsLateMirror`). Attribution comes twice: `mergedMrs` under the holder
      who last claimed (else closed) the item, and `mergedMrsAuthored` under the
      actor of the `review_requested` event that registered the change. The merge
      actor itself is not persisted anywhere and is not invented here.

    GET never advances anything: two calls in an unchanged world return the same rows.

    Error codes this tool can return:
    400 — bad from_day/to_day format, to before from, or group other than 'actor',
    each naming the parameter.
    403 — the project is public and the caller holds no role in it (viewer+ needed).
    404 — the project does not exist or is a private project you cannot see.

    Args:
        project_id: the project measured.
        from_day: ISO date (2026-11-21), naive date-time, or date-time with an
            offset/'Z' (2026-11-21T08:00:00+01:00); None = no lower bound.
        to_day: same spellings; a bare date means the END of that day.
        group: only 'actor' exists today.

    Returns:
        {"projectId", "from", "to", "group",
        "rows": [{"actorId", "actorHandle", "closedItems", "mergedMrs",
        "mergedMrsAuthored", "mergedMrsLateMirror", "claimToDoneSamples",
        "claimToDoneReliableSamples", "claimToDoneUnreliableSamples",
        "claimToDoneMedianSeconds", "activeSeconds", "availableSeconds",
        "idleSeconds", "offlineSeconds"}],
        "totals": {"actorCount", "closedItems", "mergedMrs", "mergedMrsAuthored",
        "mergedMrsLateMirror", "claimToDoneSamples", "claimToDoneReliableSamples",
        "claimToDoneUnreliableSamples", "claimToDoneMedianSeconds", "idleSeconds",
        "offlineSeconds"}}
    """
    project_id = _validate_positive_id(project_id, field="project_id")
    query = _query_string({"from": from_day, "to": to_day,
                           "group": group if group and group != "actor" else None})
    return _api_request("GET", f"/v1/projects/{project_id}/throughput{query}")


# ─── Project flow metrics tool (WIKI4AI-270) ─────────────────────────────────

def _validate_flow_window(value: Optional[str], field: str) -> None:
    """Refuse a window bound that is none of the three spellings, before any request.

    The backend of WIKI4AI-270 parses `from`/`to` exactly like throughput does: an
    ISO date, a naive ISO date-time (wall clock in UTC), or an ISO date-time with
    an offset or 'Z' (the offset names an instant, normalized to UTC — WIKI4AI-262).
    A typo is refused HERE so the error names the Python parameter the caller
    actually used; anything that parses is still sent verbatim and the backend
    stays the authority on what it accepts (a `to` before a `from` is the
    backend's 400, not this layer's).
    """
    if value is None:
        return
    text = str(value).strip()
    if not text:
        return  # blank is 'absent' for the backend too (parseBoundary)
    probe = text[:-1] + "+00:00" if text.endswith(("Z", "z")) else text
    try:
        datetime.fromisoformat(probe)
    except ValueError:
        raise MCPToolError(
            f"{field} must be an ISO date (2026-10-01), an ISO date and time"
            " (2026-10-01T08:00:00, naive = UTC), or an ISO date-time with an"
            f" offset or 'Z' (2026-10-01T08:00:00+02:00); got {value!r}. Rejected"
            " by the MCP server before any HTTP request was sent.",
            status_code=400,
        )


def _validate_flow_group(group: Optional[str]) -> None:
    """Refuse a grouping the endpoint does not have, before any request.

    WIKI4AI-270: 'actor' is the only grouping flow metrics supports (the backend
    matches it case-insensitively and defaults to it when absent). Unlike
    throughput, this tool does not pass an unknown group on to the backend — the
    parameter is named here, in the language of the caller's call.
    """
    if group is None:
        return
    text = str(group).strip()
    if not text or text.lower() == "actor":
        return
    raise MCPToolError(
        f"group must be 'actor' — the only grouping flow metrics supports (got"
        f" {group!r}). Rejected by the MCP server before any HTTP request was sent.",
        status_code=400,
    )


def project_flow_metrics(project_id: int, from_day: Optional[str] = None,
                         to_day: Optional[str] = None, group: str = "actor") -> dict:
    """Per-actor flow metrics of one project: claim→merge, question→answer and review_requested→review waits.

    Calls GET /api/v1/projects/{id}/flow-metrics. WIKI4AI-270 added this door
    next to throughput without touching it: three waits measured over a window,
    per actor, derived from work_item_events, work_item_comments (the answer link
    of WIKI4AI-263) and work_item_changes — nothing is stored, no migration.
    Every metric carries samples, medianSeconds and p90Seconds (p90 is
    nearest-rank, index ceil(0.9*n)-1, median like throughput); with no samples
    the quantiles are null, never 0.

    - claim→merge: the first `claimed` event of a card to the last merged change
      OBSERVED in the window — the WIKI4AI-262 convention: work_item_changes has
      no mergedAt, so a merge counts when the mirror reported it (`updated_at` of
      the state=merged row), and a change registered before the window but
      observed merged inside it is flagged in `claimToMergeLateMirrorSamples`.
      A card whose change never merged is not a sample.
    - question→answer: a `question` comment to the `decision` comment that closes
      it (payload `answers_question_id`). A question nobody answered ends on its
      deadline and is flagged in `questionWaitExpiredSamples`; a question without
      a deadline and without an answer, or still open, is not a sample.
    - review_requested→review: a `review_requested` event to the nearest
      following `review` comment; one review comment satisfies exactly one event,
      and an unreviewed request is not a sample.

    A day is `from_day=<date>&to_day=<date>`; a bare date for `to_day` means the
    end of that day. The bounds accept an ISO date, a naive ISO date-time (wall
    clock in UTC), or an ISO date-time with an offset or 'Z'
    (2026-11-23T20:52:00+01:00) — the offset names an instant normalized to UTC,
    so a zone-explicit rendering of this response's own bounds feeds back in
    cleanly (WIKI4AI-262).

    GET never advances anything: two calls in an unchanged world return the same
    numbers.

    Error codes this tool can return:
    400 — bad from_day/to_day format or group other than 'actor', refused here
    before any request and naming the parameter; from the backend, `to` before
    `from`, each naming the parameter.
    403 — the project is public and the caller holds no role in it (viewer+ needed).
    404 — the project does not exist or is a private project you cannot see.

    Args:
        project_id: the project measured.
        from_day: ISO date (2026-11-21), naive date-time, or date-time with an
            offset/'Z' (2026-11-21T08:00:00+01:00); None = no lower bound.
        to_day: same spellings; a bare date means the END of that day.
        group: only 'actor' exists today; the default is not sent — the backend's
            default is the same word.

    Returns:
        {"projectId", "from", "to", "group",
        "rows": [{"actorId", "actorHandle", "claimToMergeSamples",
        "claimToMergeMedianSeconds", "claimToMergeP90Seconds",
        "claimToMergeLateMirrorSamples", "questionWaitSamples",
        "questionWaitMedianSeconds", "questionWaitP90Seconds",
        "questionWaitExpiredSamples", "reviewWaitSamples",
        "reviewWaitMedianSeconds", "reviewWaitP90Seconds"}],
        "totals": {"actorCount" plus the same metric fields}}
    """
    project_id = _validate_positive_id(project_id, field="project_id")
    _validate_flow_window(from_day, "from_day")
    _validate_flow_window(to_day, "to_day")
    _validate_flow_group(group)
    # Only the named bounds travel as query; the default group is not sent (the
    # backend's default is the same word), and there is no cursor, page or limit
    # to invent — one GET, no fan-out.
    query = _query_string({"from": from_day, "to": to_day})
    return _api_request("GET", f"/v1/projects/{project_id}/flow-metrics{query}")


# ─── Resource and reservation tools (WIKI4AI-159) ────────────────────────────

def resource_list() -> dict:
    """List every capacity resource with its live slot count. Read this before reserving.

    Calls GET /api/v1/resources. Reading the ledger is unrestricted for any
    authenticated caller; holding capacity is not (see reservation_create).

    Error codes this tool can return:
    401 — no credential. Reading the ledger is open to any authenticated caller; holding
    capacity is not (see reservation_create).
    500 — not expected.
    Related rule, because it surprises agents: a resource with active reservations cannot
    be deleted — DELETE /api/v1/resources/{key} answers 409 — and deleting a resource
    does NOT release the slots its reservations hold. Release them with
    reservation_release.

    Returns:
        Dict {"items": [...]} of {"id", "key", "name", "kind", "capacity",
        "activeSlots", "enabled", "metadata", "availableSlots", "createdAt"}.
        `key` is what every other tool takes — the numeric id is informational.
        availableSlots = capacity - activeSlots. WIKI4AI-265: the MCP protocol
        requires structured content to be an object, so the list travels under
        `items`.
    """
    return {"items": _api_request("GET", "/v1/resources")}


def resource_get(key: str) -> dict:
    """Read one resource by its key, including how many slots are free right now.

    Calls GET /api/v1/resources/{key}. Call it immediately before
    reservation_create when you need `availableSlots`: the reservation is atomic, so
    a value you read is a hint, not a guarantee — the reserve call is the authority.

    Error codes this tool can return:
    404 — no resource has this key. resource_list() shows the keys that do.
    401 — no credential.
    400 — key is missing or blank. Refused by the MCP server before any HTTP request is
    sent.

    Args:
        key: the resource key (at most 64 characters), not its numeric id.

    Returns:
        ResourceDTO — see resource_list.
    """
    if key is None or not str(key).strip():
        raise MCPToolError("key is required. Call resource_list() to see the keys.", status_code=400)
    return _api_request("GET", f"/v1/resources/{_path_segment(key)}")


def reservation_list(key: str) -> dict:
    """List a resource's reservations — live and released, newest first.

    Calls GET /api/v1/resources/{key}/reservations. Use it to find the id you need
    for reservation_release, and to see which of your own holdings are still open.

    Error codes this tool can return:
    404 — no resource has this key. resource_list() shows the keys that do.
    401 — no credential.
    400 — key is missing or blank. Refused by the MCP server before any HTTP request is
    sent.

    Args:
        key: the resource key.

    Returns:
        Dict {"items": [...]} of {"id", "resourceId", "resourceKey", "actorId",
        "workItemId", "slots", "reason", "expiresAt", "releasedAt", "createdAt"}.
        releasedAt == null means the slot is held. expiresAt is when the TTL reaper
        releases it without anyone asking. WIKI4AI-265: the MCP protocol requires
        structured content to be an object, so the list travels under `items`.
    """
    if key is None or not str(key).strip():
        raise MCPToolError("key is required. Call resource_list() to see the keys.", status_code=400)
    return {"items": _api_request("GET", f"/v1/resources/{_path_segment(key)}/reservations")}


def reservation_create(key: str, slots: int = 1, reason: Optional[str] = None,
                       work_item_id: Optional[int] = None) -> dict:
    """Reserve capacity on a resource. Atomic: two agents cannot both win the last slot.

    Calls POST /api/v1/resources/{key}/reserve. The precondition (enabled and enough
    room) is part of one conditional UPDATE in the backend, so the answer is never a
    guess and never a lost update.

    This tool acts AS AN ACTOR. A credential that names no actor — a legacy web JWT,
    or a token with no actorId — is refused with 403, and the message says what to do
    about it instead of leaving the agent to read "403 Forbidden".

    Error codes this tool can return:
    403 — this credential is not bound to an agent actor: a legacy web JWT, or a token
    with no actorId, is refused. The message then names the fix instead of leaving you
    with "403 Forbidden": issue an agent token 'w4a_' bound to an actorId, or create an
    actor first. A different 403 means work_item_id belongs to a project your actor does
    not have at least the 'worker' role in; that message does not ask for a token.
    400 — slots is not a positive integer (refused by the MCP server before any HTTP
    request is sent), or reason is longer than 255 characters.
    404 — no resource has this key. resource_list() shows the keys that do.
    409 — TWO DIFFERENT ANSWERS, never merged into one message:
    (a) the resource is disabled (enabled=false) — nothing is full, the resource is
    switched off; ask for it to be re-enabled or pick another key.
    (b) insufficient capacity — the resource is on but the remaining slots do not fit
    `slots`; the message states requested versus available, and since WIKI4AI-219 the
    backend body quoted in that message also carries the structure to act on:
    `resourceKey`, `requestedSlots`, `availableSlots`, `heldBy` and `until`.
      - `heldBy` is a LIST of the live holdings, each {actorId, handle, slots, until}.
        A list on purpose: with capacity > 1 the slots you are missing are spread over
        several actors, so waiting for one handle to finish does not free the resource.
      - `until` is the LATEST expiresAt among those holdings — the moment after which
        the TTL reaper has taken every current holding back and the resource is
        certainly free in full. It is NOT the moment a slot becomes free for you:
        another agent can take what frees up first, and a new reservation can push the
        busy period further out. Waiting until `until` still ends in a reserve call that
        you can lose.
      - What to do with it: do NOT start a subagent against a resource that is held —
        it collides with the same 409 and burns the TTL for nothing. Either wait for
        `until` (bounded: the server's reservation TTL, 60 minutes unless configured
        otherwise; reservation_list() shows each expiresAt), release one of your OWN
        holdings with reservation_release, ask for fewer slots when `availableSlots`
        covers that, or pick a resource whose availableSlots fits (resource_list()).
        Re-calling this tool in a loop is the worst option: the reservation is atomic,
        so a retry loses again until a holding actually ends.

    Args:
        key: resource key (see resource_list / resource_get).
        slots: positive integer, default 1. Validated here before any request.
        reason: optional free text, at most 255 characters.
        work_item_id: optional; ties the reservation to a work item, which then needs
            write access to that item's project.

    Returns:
        The created ReservationDTO (201): id, resourceId, resourceKey, actorId,
        workItemId, slots, reason, expiresAt, releasedAt (null), createdAt.
        Keep `id` — reservation_release takes it.
    """
    if key is None or not str(key).strip():
        raise MCPToolError("key is required. Call resource_list() to see the keys.", status_code=400)
    try:
        slots_int = int(slots)
    except (TypeError, ValueError):
        raise MCPToolError(
            f"slots must be a positive integer (got {slots!r}). Rejected by the MCP server before "
            "any HTTP request was sent.",
            status_code=400,
        )
    if slots_int <= 0:
        raise MCPToolError(
            f"slots must be a positive integer (got {slots_int}). Rejected by the MCP server before "
            "any HTTP request was sent.",
            status_code=400,
        )
    work_item_id = _validate_positive_id(work_item_id, field="work_item_id")

    body = {
        # The backend DTO carries slots as a String on purpose (a non-numeric value is
        # then a 400 naming 'slots' instead of a 500 from a failed Integer binding).
        "slots": str(slots_int),
        "reason": reason,
        "workItemId": work_item_id,
    }
    try:
        return _api_request("POST", f"/v1/resources/{_path_segment(key)}/reserve",
                            {k: v for k, v in body.items() if v is not None})
    except MCPToolError as err:
        message = (err.message or "")
        lowered = message.lower()
        if err.status_code == 403 and _is_actor_less_error(err):
            _raise_actor_required("Reserving capacity", err)
        if err.status_code == 409 and "disabled" in lowered:
            raise MCPToolError(
                f"409 — resource '{key}' is disabled. This is NOT a capacity problem: no slot is "
                "taken, the resource is switched off (enabled=false) and refuses reservations while "
                f"it is. {message} Ask an operator to re-enable it, or reserve a different resource "
                "(resource_list()).",
                status_code=409,
                details=err.details,
            ) from None
        if err.status_code == 409 and "capacity" in lowered:
            raise MCPToolError(
                f"409 — insufficient capacity on resource '{key}': the resource is enabled but the "
                f"free slots do not fit {slots_int}. {message} Options: wait for a lease to expire "
                "(reservation_list() shows expiresAt), release one of your own reservations with "
                "reservation_release, or pick a resource with availableSlots >= "
                f"{slots_int} (resource_list()).",
                status_code=409,
                details=err.details,
            ) from None
        if err.status_code == 404:
            raise MCPToolError(
                f"404 — no resource has the key '{key}'. {message} resource_list() returns the keys "
                "that exist.",
                status_code=404,
                details=err.details,
            ) from None
        raise


def reservation_release(reservation_id: int) -> dict:
    """Release a reservation you hold. Idempotent, but only for a reservation that exists.

    Calls POST /api/v1/reservations/{id}/release. Releasing an already-released
    reservation is 204 again and active_slots drops exactly once — a second call is
    not an error. An id that does not exist is 404, not a silent success.

    Error codes this tool can return:
    404 — no reservation has this id. reservation_list(key) lists the ids that do; a
    typo'd id is 404 and releases nothing.
    403 — the reservation belongs to another actor. An ADMIN user, or a token with the
    'admin' scope, may release any.
    400 — reservation_id is not a positive integer. Refused by the MCP server before any
    HTTP request is sent.
    Idempotent, and that is what makes 404 and 204 different: releasing a reservation that
    exists and was already released answers 204 again and active_slots drops exactly once,
    so a second call never lowers the counter twice.

    Args:
        reservation_id: the id returned by reservation_create (or reservation_list).

    Returns:
        {} on success (204 No Content).
    """
    reservation_id = _validate_positive_id(reservation_id, field="reservation_id")
    try:
        return _api_request("POST", f"/v1/reservations/{reservation_id}/release")
    except MCPToolError as err:
        if err.status_code == 404:
            raise MCPToolError(
                f"404 — no reservation with id {reservation_id}. {err.message} Releasing is "
                "idempotent for a reservation that exists and was already released; an unknown id is "
                "404 and releases nothing. reservation_list(key) lists the ids that exist.",
                status_code=404,
                details=err.details,
            ) from None
        raise


# ─── Availability tools (WIKI4AI-251 MR1) ────────────────────────────────────
#
# Availability answers WHEN a resource is meant to be up. It is a sibling of the
# capacity ledger, not a part of it: the ledger answers "how many slots are free",
# this answers "is the resource meant to be reachable right now, and when does that
# change". MR1 computes and reports; it never switches anything, and the derived
# state `scheduled_off` is deliberately not called `offline` — nothing here probed a
# host. An agent that needs to know whether a host is actually down has to look at
# the agent's own health events (actor_events), not at this schedule.

def resource_availability_get(key: str) -> dict:
    """Read the recurring availability window of a resource.

    Calls GET /api/v1/resources/{key}/availability.

    Error codes this tool can return:
    404 — no resource has this key. resource_list() shows the keys that do.
    400 — key is missing or blank. Refused by the MCP server before any HTTP request is
    sent.
    401 — no credential.

    Args:
        key: the resource key.

    Returns:
        {"resourceId", "resourceKey", "configured", "days", "from", "to", "tz",
        "createdAt", "createdAtUtc", "updatedAt", "updatedAtUtc"}.
        configured=false with null days/from/to/tz means NO schedule — that is 200, not
        404, and it means the resource is available around the clock, not unavailable.
        `days` is 'Mon-Fri' or 'Mon,Wed,Fri' (a range may wrap: 'Fri-Mon'); `from`/`to`
        are HH:mm wall-clock times read in `tz`; `to` earlier than `from` is a window
        that crosses midnight (22:00-06:00 is a night shift).
    """
    if key is None or not str(key).strip():
        raise MCPToolError("key is required. Call resource_list() to see the keys.", status_code=400)
    return _api_request("GET", f"/v1/resources/{_path_segment(key)}/availability")


def resource_availability_set(key: str, days: str, from_time: str, to_time: str,
                              tz: Optional[str] = None) -> dict:
    """Replace the recurring availability window of a resource.

    Calls PUT /api/v1/resources/{key}/availability. PUT is a whole replacement, not a
    patch: a schedule with a missing field is not a schedule, so days, from and to are
    all required on every call.

    Admin only: an ADMIN user, or a token carrying the 'admin' scope or its
    resource-family reduction 'admin:resources' (WIKI4AI-140) — the same authority
    that decides the capacity ledger, because a schedule decides when that capacity
    can be used.

    Error codes this tool can return:
    400 — an unknown day name, a time that is not HH:mm/HH:mm:ss, an unknown zone id, or
    from_time == to_time. The message names the field and quotes the value sent; an
    unknown tz is never silently replaced by the server's zone.
    403 — not an ADMIN user and neither 'admin' nor 'admin:resources' on the token.
    404 — no resource has this key.
    401 — no credential.

    Args:
        key: the resource key.
        days: 'Mon-Fri', 'Mon,Wed,Fri', 'Sat,Sun', 'Fri-Mon' (wraps), full names work
            too; case-insensitive.
        from_time: wall-clock open, HH:mm or HH:mm:ss — e.g. '07:00'. The parameter is
            named from_time because 'from' is a keyword in Python; the JSON body key is
            'from'.
        to_time: wall-clock close, exclusive. Earlier than from_time = the window
            crosses midnight. Equal to from_time is refused.
        tz: IANA zone id, e.g. 'Europe/Bratislava'. Optional, default 'UTC'.

    Returns:
        ResourceAvailabilityDTO — see resource_availability_get.
    """
    if key is None or not str(key).strip():
        raise MCPToolError("key is required. Call resource_list() to see the keys.", status_code=400)
    if not days or not str(days).strip():
        raise MCPToolError("days is required — e.g. 'Mon-Fri', 'Mon,Wed,Fri' or 'Sat,Sun'.",
                           status_code=400)
    if not from_time or not str(from_time).strip() or not to_time or not str(to_time).strip():
        raise MCPToolError(
            "from_time and to_time are required — times of day like '07:00' and '21:30'. "
            "to_time earlier than from_time is a window that crosses midnight.",
            status_code=400)
    body = {"days": days, "from": from_time, "to": to_time}
    if tz is not None:
        body["tz"] = tz
    return _api_request("PUT", f"/v1/resources/{_path_segment(key)}/availability", body)


def resource_override_add(key: str, mode: str, to: Optional[str] = None,
                          until: Optional[str] = None,
                          from_time: Optional[str] = None,
                          note: Optional[str] = None) -> dict:
    """Add a temporary exception to a resource's schedule — 'dnes do 23:00'.

    Calls POST /api/v1/resources/{key}/override. The window is absolute and expires on
    its own: after `to` the override simply no longer applies, and there is no job to
    clean it up. Nothing to undo later.

    `mode` is the direction of the exception and it is required: mode='on' makes the
    resource available for the window (even outside the recurring one), mode='off' takes
    it away for the window (maintenance, backup). There is no default and none is
    implied here either — an exception that does not state its direction is not an
    instruction, and guessing 'on' would turn a forgotten maintenance window into an
    announcement that the resource is up. The direction wins over the recurring window
    in both directions. When two overrides cover the same instant, the one created last
    is the one that stands.

    Admin only: an ADMIN user, or a token carrying the 'admin' scope or its
    resource-family reduction 'admin:resources' (WIKI4AI-140).

    Error codes this tool can return:
    400 — mode missing or not 'on'/'off' (checked here, before any request), no end
    given ('to' or 'until' is required), 'to' and 'until' given with different values,
    an unparseable date-time, or to <= from_time.
    403 — not an ADMIN user and neither 'admin' nor 'admin:resources' on the token.
    404 — no resource has this key.
    401 — no credential.

    Args:
        key: the resource key.
        mode: 'on' (available for the window) or 'off' (not available, e.g.
            maintenance). Required, no default. Case-insensitive; the body carries the
            lowercase form.
        to: end of the window. ISO 8601 with an offset ('2026-11-25T23:00:00+01:00') or
            'Z' is an instant; a naive date-time ('2026-11-25T23:00:00') is read as wall
            clock in the resource's availability zone — UTC if it has none. The 400
            message says which zone was used.
        until: alias of `to`. Giving both with different values is a 400, not a
            precedence.
        from_time: start of the window, same parsing as `to`. Optional, default now.
            Named from_time because 'from' is a Python keyword; the body key is 'from'.
        note: free text, at most 255 characters — the reason, shown on the transitions
            the override produces.

    Returns:
        {"id", "resourceId", "resourceKey", "fromAt", "fromAtUtc", "toAt", "toAtUtc",
        "mode", "status", "note", "active", "createdAt", "createdAtUtc"} — 201 Created.
        `mode` is the direction ('on'/'off'); `status` is whether the exception row is
        still open ('open'/'closed'), and nothing in this API closes one, so a created
        exception is 'open' whichever direction it states.
    """
    if key is None or not str(key).strip():
        raise MCPToolError("key is required. Call resource_list() to see the keys.", status_code=400)
    if mode is None or not str(mode).strip():
        raise MCPToolError(
            "mode is required — 'on' makes the resource available for the window, "
            "'off' takes it away (maintenance). There is no default: an exception that "
            "does not state its direction is not an instruction.", status_code=400)
    normalised = str(mode).strip().lower()
    if normalised not in ("on", "off"):
        raise MCPToolError(
            f"mode '{mode}' is not an override mode — use 'on' (available for the "
            f"window) or 'off' (not available, e.g. maintenance).", status_code=400)
    if not to and not until:
        raise MCPToolError(
            "an override needs an end: pass to= (or until=), e.g. "
            "'2026-11-25T23:00:00+01:00'. A naive '2026-11-25T23:00:00' is read in the "
            "resource's availability zone.", status_code=400)
    if to and until and str(to).strip() != str(until).strip():
        raise MCPToolError(
            f"to and until are the same field and were given different values "
            f"('{to}' vs '{until}'). Pass one.", status_code=400)
    body = {"mode": normalised, "to": to if to else until}
    if from_time is not None:
        body["from"] = from_time
    if note is not None:
        body["note"] = note
    return _api_request("POST", f"/v1/resources/{_path_segment(key)}/override", body)


def resource_schedule(key: str, transitions: Optional[int] = None) -> dict:
    """Is this resource up now, and when does that change? The computed future.

    Calls GET /api/v1/resources/{key}/schedule/next. The recurring window and the
    overrides that are not over yet are evaluated at the current instant; the answer
    carries the next flips (open/close) with their UTC instant and their wall-clock
    rendering in the resource's zone.

    Read by any authenticated caller — it is operational information about a global
    thing, like reading the ledger.

    Error codes this tool can return:
    400 — transitions outside 1..20 (default 7).
    404 — no resource has this key.
    401 — no credential.

    Args:
        key: the resource key.
        transitions: how many flips to return, 1..20. Optional, default 7.

    Returns:
        {"resourceKey", "configured", "days", "from", "to", "tz", "at", "atUtc",
        "state", "inWindow", "scheduledOff", "reason", "activeOverride", "transitions"}.
        state is one of four words: 'available' (in window, nothing overriding),
        'scheduled_off' (out of window, nothing overriding), 'override_on' (an override
        covering now whose mode is 'on'), 'override_off' (an override covering now whose
        mode is 'off').
        An active override names the state; without one the recurring window does.
        inWindow/scheduledOff are the window's own booleans and stay next to the
        dictionary; reason says what decided it — 'schedule', 'override' or
        'not_configured'.
        scheduledOff=true means DOWN BY PLAN. It is NOT 'offline': MR1 measures nothing,
        it computes from the schedule. A resource with no schedule is 'available' with
        reason='not_configured' — available around the clock, not unavailable.
        Each transition is {"at", "atUtc", "atLocal", "kind": open|close,
        "source": schedule|override, "note"}.
    """
    if key is None or not str(key).strip():
        raise MCPToolError("key is required. Call resource_list() to see the keys.", status_code=400)
    if transitions is not None:
        # Digits only: int(3.5) would silently become 3, and a caller who asked for
        # 3.5 transitions gets an answer they did not ask for. Same loud-refusal rule
        # as the backend's own 400 for this parameter.
        text = str(transitions).strip()
        if not text.isdigit():
            raise MCPToolError(
                f"transitions must be a whole number between 1 and 20, got {transitions!r}. "
                "The default is 7 — omit the parameter to take it.",
                status_code=400)
        count = int(text)
        if count < 1 or count > 20:
            raise MCPToolError(
                f"transitions must be between 1 and 20, got {count}. The default is 7.",
                status_code=400)
        transitions = count
    query = _query_string({"transitions": transitions})
    return _api_request("GET", f"/v1/resources/{_path_segment(key)}/schedule/next{query}")


# ─── Window actions and actor availability (WIKI4AI-251 MR2) ────────────────
#
# MR1 answered "when is this resource meant to be up". MR2 adds the two things that
# question makes useful: a declaration of what an operator wants done at each edge of
# that window, and the same schedule for an ACTOR. Neither half executes anything.
# `resource_actions_set` stores a payload — a MAC, a host and a command, a URL — and
# `resource_due_actions` publishes the edges that fall within the next two minutes.
# Wiki never sends a magic packet, never opens a shell, never posts to that URL: the
# adapter on the Mac mini and the keeper on .207 read this and act. That boundary is
# the reason the payload is validated per kind here (so a row cannot name an action
# nothing can perform) and the reason no tool in this file has a "run it now" sibling.
# For kind='command' the adapter's half of that boundary is an allowlist: on the host it
# may run only commands its own local allowlist names, never an arbitrary string read out
# of the database (review 2586 on !120).

def resource_actions_get(key: str) -> dict:
    """Read what an operator declared for a resource's window edges.

    Calls GET /api/v1/resources/{key}/actions.

    Read by any authenticated caller: the adapter that performs the actions is not an
    admin, and a declaration is operational information about a global thing, like the
    ledger.

    Error codes this tool can return:
    404 — no resource has this key. resource_list() shows the keys that do.
    400 — key is missing or blank. Refused by the MCP server before any HTTP request is
    sent.
    401 — no credential.

    Args:
        key: the resource key.

    Returns:
        {"resourceId", "resourceKey", "onStart", "onStop"} — each edge null or
        {"direction", "kind", "payload", "createdAt", "createdAtUtc", "updatedAt",
        "updatedAtUtc"}. kind is 'wol' | 'command' | 'webhook' and payload is the
        per-kind object: wol → {"mac": "AA:BB:CC:DD:EE:FF"}, command → {"host", "cmd"},
        webhook → {"url"}. A null edge means nothing is declared for it, which is a
        decision (wake on open, leave alone on close), not a gap.
    """
    if key is None or not str(key).strip():
        raise MCPToolError("key is required. Call resource_list() to see the keys.", status_code=400)
    return _api_request("GET", f"/v1/resources/{_path_segment(key)}/actions")


def resource_actions_set(key: str, on_start: Optional[dict] = None,
                         on_stop: Optional[dict] = None) -> dict:
    """Declare what should happen when this resource's window opens and when it closes.

    Calls PUT /api/v1/resources/{key}/actions. PUT replaces BOTH edges: an edge the
    body omits is removed, not left alone. That is deliberate — an adapter cannot tell
    "still wanted" from "forgotten", so a patch would leave a stale action firing at a
    boundary nobody means any more.

    WIKI NEVYKONÁVA AKCIE. This stores a declaration and publishes it; the thing that
    sends the magic packet, opens the shell or posts the webhook is an adapter outside
    wiki. Nothing here runs, and there is no tool that runs it.

    For kind='command' that boundary has a second half, and it belongs to the adapter,
    not to wiki: wiki only PUBLISHES the command. The adapter on the host may run only
    commands its OWN local allowlist names there — never an arbitrary string read out of
    the database. payload.cmd is an identifier the two sides agree on in advance, so a
    declaration made through this tool cannot become a remote shell on a host that does
    not allow that command.

    The payload is validated per kind, here and in the backend, because a row whose
    kind has no payload rule is a row that will do nothing when an adapter reads it:
    wol needs a MAC, command needs host and cmd, webhook needs an http(s) url. An
    unknown kind or an unknown payload key is a 400 that names it.

    Admin only: an ADMIN user, or a token carrying the 'admin' scope or its
    resource-family reduction 'admin:resources' (WIKI4AI-140) — the same authority
    that decides the ledger and the schedule, because this says what happens to the
    machine the schedule is about.

    Error codes this tool can return:
    400 — kind missing or not one of the three; payload missing, empty, holding a
        non-string value, holding a key the kind does not use, or missing a key the
        kind needs; a MAC that is not a MAC; a url with no scheme or a scheme that is
        not http(s). Checked here before any request, and again by the backend.
    403 — not an ADMIN user and neither 'admin' nor 'admin:resources' on the token.
    404 — no resource has this key.
    401 — no credential.

    Args:
        key: the resource key.
        on_start: {"kind": "wol", "payload": {"mac": "AA:BB:CC:DD:EE:FF"}} — what to do
            at the OPEN edge. Omit it (or pass null) to remove that edge. With
            kind='command' the payload is only published: the adapter on that host runs
            it only if its own local allowlist names it, never an arbitrary string from
            the database.
        on_stop: {"kind": "command", "payload": {"host": "night.local", "cmd":
            "poweroff"}} — what to do at the CLOSE edge. Same rule, and the same limit on
            a command payload: the adapter executes only commands its own allowlist on
            that host names, never an arbitrary string read out of the database.

    Returns:
        ResourceActionsDTO — see resource_actions_get. The MAC is stored upper-cased.
    """
    if key is None or not str(key).strip():
        raise MCPToolError("key is required. Call resource_list() to see the keys.", status_code=400)
    body: dict = {}
    for field, value, direction in (("onStart", on_start, "on_start"),
                                    ("onStop", on_stop, "on_stop")):
        if value is None or (isinstance(value, dict) and not value):
            continue
        if not isinstance(value, dict):
            raise MCPToolError(
                f"{direction} must be an object like "
                f'{{"kind": "wol", "payload": {{"mac": "AA:BB:CC:DD:EE:FF"}}}}, got '
                f"{value!r}. Omit the parameter to remove that edge.", status_code=400)
        kind = value.get("kind")
        if not kind or not str(kind).strip():
            raise MCPToolError(
                f"{direction} needs a kind — one of 'wol', 'command', 'webhook'.",
                status_code=400)
        normalised = str(kind).strip().lower()
        if normalised not in ("wol", "command", "webhook"):
            raise MCPToolError(
                f"{direction} kind '{kind}' is not a declared action kind — use 'wol' "
                "(wake-on-LAN, payload.mac), 'command' (payload.host + payload.cmd) or "
                "'webhook' (payload.url). A kind exists only together with the adapter "
                "rule that performs it, and wiki performs none.", status_code=400)
        payload = value.get("payload")
        if payload is None or (isinstance(payload, dict) and not payload):
            raise MCPToolError(
                f"{direction} kind '{normalised}' needs a payload: "
                f"{_payload_hint(normalised)}.", status_code=400)
        if not isinstance(payload, dict):
            raise MCPToolError(
                f"{direction}.payload must be an object, got {payload!r} — "
                f"{_payload_hint(normalised)}.", status_code=400)
        body[field] = {"kind": normalised, "payload": payload}
    if not body:
        raise MCPToolError(
            "nothing to write: pass on_start= and/or on_stop= as "
            '{"kind": "...", "payload": {...}}. PUT replaces both edges, so a call '
            "with neither removes every action this resource has — if that is what you "
            "want, say so by calling resource_actions_set with an explicit empty body "
            "through the REST API.", status_code=400)
    return _api_request("PUT", f"/v1/resources/{_path_segment(key)}/actions", body)


def _payload_hint(kind: str) -> str:
    """The payload shape of one kind, in the words an error message needs."""
    return {
        "wol": 'payload {"mac": "AA:BB:CC:DD:EE:FF"}',
        "command": 'payload {"host": "night.local", "cmd": "poweroff"}',
        "webhook": 'payload {"url": "https://keeper.local/night-off"}',
    }.get(kind, 'an object like {"key": "value"}')


def resource_due_actions(now: Optional[str] = None,
                         since: Optional[str] = None) -> dict:
    """Which declared actions are due now — the poll an adapter calls.

    Calls GET /api/v1/resources/due-actions. For every resource whose EFFECTIVE window
    boundary (open or close, after overrides) falls inside [now-2min, now+2min] and
    which has an action declared for that edge, one entry is returned.

    The band is ±2 minutes and it is closed at both ends. The past half is not a
    courtesy: an adapter polling every minute and a boundary landing between two polls
    is the ordinary case, so a boundary that already happened is reported with its own
    `at` and the adapter deduplicates on that instant.

    WIKI4AI-257: that band is four minutes wide, so a timer every five minutes leaves a
    gap and a boundary at 21:30 can be offered to nobody — the power-off simply never
    happens. Pass `since` with the instant of your own previous run (the adapter keeps it
    in state.json) and the lower bound moves back to it. The server clamps how far back
    that may reach (default 15 minutes) and answers `sinceCapped: true` when the clamp
    bit, so a stale state.json never pretends to have been swept. The answer also carries
    `windowStart` and `windowEnd` — the band actually swept, which is the only way a
    caller can tell "nothing was due" from "I was not shown it". Read them as
    `windowStartUtc` / `windowEndUtc`: the plain fields are UTC but carry no 'Z', and a
    band whose bounds the reader has to interpret is the same ambiguity the band exists
    to remove.

    Nothing here executes anything. This is a read of a declaration plus a computation
    of when the window turns; the adapter decides what to do about it.

    Read by any authenticated caller — the adapter is not an admin.

    Error codes this tool can return:
    400 — `now` or `since` is not an ISO 8601 instant, or `since` is later than `now`
        (a state.json timestamp in the future is a clock disagreement, not a band).
    401 — no credential.

    Args:
        now: the instant to answer for. Optional, default the server's clock. ISO 8601
            with 'Z' or an offset; a naive value is read as UTC, because this query
            spans resources whose windows live in different zones.
        since: WIKI4AI-257. The instant of this caller's previous run, same format as
            `now`. Moves the lower bound of the band back to it, capped by the server.
            Optional; without it the band is the symmetric ±window one.

    Returns:
        {"now", "nowUtc", "windowMinutes", "windowStart", "windowStartUtc", "windowEnd",
        "windowEndUtc", "sinceCapped", "actions"} where each action is
        {"resourceKey", "action": "on_start" | "on_stop", "kind", "payload", "at",
        "atUtc", "source": "schedule" | "override", "note"}. Sorted by `at`.
        `sinceCapped` is null when `since` was not given. A resource with no schedule
        contributes nothing (no window, so no edge), and a resource whose edge has no
        declared action contributes nothing either.
    """
    if now is not None and not str(now).strip():
        raise MCPToolError(
            "now must be an ISO 8601 instant like '2026-11-23T09:00:00Z', or omitted "
            "to take the server's clock.", status_code=400)
    if since is not None and not str(since).strip():
        raise MCPToolError(
            "since must be an ISO 8601 instant like '2026-11-23T21:28:00Z' — the "
            "instant of your previous run — or omitted. An empty value is not 'no "
            "lookback', it is a missing value.", status_code=400)
    query = _query_string({"now": now, "since": since})
    return _api_request("GET", f"/v1/resources/due-actions{query}")


def resource_action_result(key: str, action: str, kind: str, at: str, status: str,
                           detail: Optional[str] = None,
                           adapter: Optional[str] = None) -> dict:
    """Report what an adapter actually did with an action it was given by due-actions.

    Calls POST /api/v1/resources/{key}/action-results. WIKI4AI-251 part E: the second
    half of the loop. `resource_due_actions` asks the wiki what to run; this tool says
    what happened.

    WIKI STILL EXECUTES NOTHING. Accepting a report does not make wiki do anything —
    no code reads a status and acts on it. The row is a sentence received from a host,
    and it is the only way the wiki can ever know that a declaration had a consequence.

    The vocabulary is the one the due-actions row used, so a report joins to the
    instruction it answers without translation: `action` is 'on_start' or 'on_stop',
    `kind` is 'wol' | 'command' | 'webhook', `at` is the BOUNDARY from that row (not the
    moment of reporting — the boundary is the identity of the event and what the adapter
    deduplicates on).

    `status` has four values, each with a written meaning:
      ok                performed
      failed            attempted, the attempt failed
      skipped_allowlist  the adapter REFUSED: the command is not in its own local
                        allowlist on that host. This is the security model working, not
                        a defect — a string in the database is not a command a host
                        obeys, and the host decides what it runs.
      skipped_duplicate  this boundary was already handled (the adapter polls every
                        five minutes, the due-actions window is ±2 minutes, so one
                        boundary is legitimately seen twice)

    Any authenticated caller may report — deliberately NOT the admin rule of the
    declaration. The adapter holds an ordinary token, and a rule requiring admin to
    report would silence the only component that knows what happened on its host.
    Reporting does not let the caller declare anything.

    Error codes this tool can return:
    400 — action/kind/status outside the vocabulary (the message lists what exists);
        `at` missing or not an ISO 8601 date-time; `detail` longer than 500 characters
        (send one sentence, truncate it — a log line nobody reads says nothing).
        Checked here before any request, and again by the backend.
    404 — no resource has this key.
    401 — no credential.

    Args:
        key: the resource key.
        action: 'on_start' or 'on_stop' — the edge this report answers.
        kind: 'wol', 'command' or 'webhook'.
        at: the boundary from the due-actions row, ISO 8601 ('2026-11-23T07:00:00Z');
            a naive value is read as UTC.
        status: 'ok' | 'failed' | 'skipped_allowlist' | 'skipped_duplicate'.
        detail: optional one sentence for an operator, at most 500 characters.
        adapter: optional id of the reporting adapter (two hosts can run one per
            resource; without it a log cannot say which one spoke).

    Returns:
        The stored row: {"id", "resourceId", "resourceKey", "action", "kind", "at",
        "atUtc", "status", "detail", "adapter", "createdAt", "createdAtUtc"}.
    """
    if key is None or not str(key).strip():
        raise MCPToolError("key is required. Call resource_list() to see the keys.",
                           status_code=400)
    if not at or not str(at).strip():
        raise MCPToolError(
            "at is required — the boundary from the due-actions row, like "
            "'2026-11-23T07:00:00Z'. It is the identity of the event; the time you "
            "report at is stamped by the server separately.", status_code=400)
    if detail is not None and len(str(detail)) > 500:
        raise MCPToolError(
            f"detail is {len(str(detail))} characters; at most 500. Send one sentence "
            "and truncate it — the backend refuses the longer one with the same 400.",
            status_code=400)
    body = {"action": action, "kind": kind, "at": at, "status": status}
    if detail is not None:
        body["detail"] = detail
    if adapter is not None:
        body["adapter"] = adapter
    return _api_request("POST", f"/v1/resources/{_path_segment(key)}/action-results", body)


def resource_action_results(key: str, limit: Optional[int] = None) -> dict:
    """The newest action reports of one resource — what an adapter said it did.

    Calls GET /api/v1/resources/{key}/action-results. For the UI and for debugging:
    the operator's question is not "what did wiki declare" (that is
    resource_actions_get) but "did anything actually happen", and only this log answers it.

    One boundary can appear twice — 'ok' then 'skipped_duplicate'. That is the adapter's
    deduplication being visible, not a duplicate row, and there is deliberately no
    unique key that would force the adapter to stop writing that evidence.

    Read by any authenticated caller.

    Error codes this tool can return:
    400 — key missing or blank, or limit outside 1..100 (this table grows by one row
        per boundary per resource per day; "give me everything" is not supported).
    404 — no resource has this key.
    401 — no credential.

    Args:
        key: the resource key.
        limit: how many newest reports to return, 1..100. Optional, default 20.

    Returns:
        Dict {"items": [...]} of the same objects resource_action_result returns,
        newest first. An empty list is a valid answer: nothing has ever been
        reported for this resource, which usually means no adapter runs on that
        host. WIKI4AI-265: the MCP protocol requires structured content to be an
        object, so the list travels under `items`.
    """
    if key is None or not str(key).strip():
        raise MCPToolError("key is required. Call resource_list() to see the keys.",
                           status_code=400)
    if limit is not None and not (1 <= int(limit) <= 100):
        raise MCPToolError("limit must be between 1 and 100.", status_code=400)
    query = _query_string({"limit": limit})
    return {"items": _api_request("GET", f"/v1/resources/{_path_segment(key)}/action-results{query}")}


def vault_read_audit(actor_id: Optional[int] = None, entry_id: Optional[int] = None,
                     granted: Optional[bool] = None, operation: Optional[str] = None,
                     page: Optional[int] = None, size: Optional[int] = None) -> dict:
    """The admin overview of the vault read audit (WIKI4AI-148, table V50).

    Calls GET /api/v1/vault-read-audit. WIKI4AI-264 made every vault read by a w4a_
    token write a row — served or refused; this is the door that reads those rows back:
    which agent read which entry, when, and whether the contents were delivered
    (granted=true) or a probe was refused (granted=false).

    Access is the ADMIN rule and nothing else: a signed-in ADMIN session, or a token
    carrying the full 'admin' scope, belonging to an administrator. A read+write token
    is refused even when its owner is an administrator (WIKI4AI-141: a token acts
    within its own scopes), and a token carrying a vault grant (vault:read, vault:group)
    is refused too — that grant buys entry contents, not the log of who read them. The
    audit is evidence about agents; the agents it describes may not read it. Agent-bound
    tokens cannot be granted 'admin' at all, so through this MCP server the passing
    credential is an operator's unbound admin-scope token.

    The path is deliberately NOT under /api/v1/vault/** — the vault matcher admits
    vault-granted tokens there, and first-match-wins would hand them this read.

    Error codes this tool can return:
    400 — actor_id or entry_id is not a positive integer (refused here, before any
        HTTP request); from the backend, 'granted' is not 'true'/'false' or 'operation'
        is outside detail|list|search|export.
    403 — the caller is not an ADMIN acting through a human session or a full
        'admin'-scope token. The body carries no machine-readable code: this is the
        service gate, not the vault gate.
    401 — no credential.

    Args:
        actor_id: optional filter — reads made while acting as this actor.
        entry_id: optional filter — reads that served or probed this vault entry.
        granted: optional tri-state — True for served reads, False for refused probes.
        operation: optional filter from the closed vocabulary
            (detail | list | search | export).
        page: 0-indexed page; default 0.
        size: page size, clamped to 1..100; default 50.

    Returns:
        A page of audit rows, newest first: id, actorId, tokenId, userId, entryId,
        operation, granted, sensitive, createdAt, createdAtUtc. Metadata only — the
        DTO carries no secret material. Nullable ids mean the actor/token/entry was
        deleted since (ON DELETE SET NULL).
    """
    actor_id = _validate_positive_id(actor_id, field="actor_id")
    entry_id = _validate_positive_id(entry_id, field="entry_id")
    query = _query_string({"actorId": actor_id, "entryId": entry_id,
                           "granted": granted, "operation": operation,
                           "page": page, "size": size})
    return _api_request("GET", f"/v1/vault-read-audit{query}")


def actor_availability_get(actor_id: str) -> dict:
    """Read an actor's recurring working window.

    Calls GET /api/v1/actors/{actor_id}/availability. The actor half of WIKI4AI-251
    MR2: the same schedule shape the resources got in MR1, because the same question
    ("when is this meant to be up") is asked about an agent, and the same calculator
    answers it.

    Read by any authenticated caller — a schedule is operational information, and an
    agent deciding whether to hand off needs to read somebody else's window.

    Error codes this tool can return:
    404 — no actor has this id. actors_list() shows the ids that do.
    400 — actor_id is missing or blank. Refused by the MCP server before any HTTP
    request is sent.
    401 — no credential.

    Args:
        actor_id: numeric actor id.

    Returns:
        {"actorId", "actorHandle", "configured", "days", "from", "to", "tz",
        "createdAt", "createdAtUtc", "updatedAt", "updatedAtUtc"}. configured=false
        with null days/from/to/tz is 200, not 404, and it means the actor works around
        the clock — which also means the window-closing gate never fires for it.
    """
    if actor_id is None or not str(actor_id).strip():
        raise MCPToolError("actor_id is required. Call actors_list() to see the ids.", status_code=400)
    return _api_request("GET", f"/v1/actors/{_path_segment(actor_id)}/availability")


def actor_availability_set(actor_id: str, days: str, from_time: str, to_time: str,
                           tz: Optional[str] = None) -> dict:
    """Replace an actor's recurring working window.

    Calls PUT /api/v1/actors/{actor_id}/availability. PUT is a whole replacement: a
    schedule with a missing field is not a schedule, so days, from and to are all
    required on every call.

    The access rule is the ACTOR rule, not the resource rule: the actor's owner, an
    ADMIN user, or a token with the 'admin' scope. An agent that works nights
    configures itself — that is the point of the feature — and a stranger still cannot.

    Error codes this tool can return:
    400 — an unknown day name, a time that is not HH:mm/HH:mm:ss, an unknown zone id,
        or from_time == to_time. The message names the field and quotes the value sent.
    403 — not the owner, not an ADMIN user, and no 'admin' scope on the token.
    404 — no actor has this id.
    401 — no credential.

    Args:
        actor_id: numeric actor id.
        days: 'Mon-Fri', 'Mon,Wed,Fri', 'Sat,Sun', 'Fri-Mon' (wraps); case-insensitive.
        from_time: wall-clock open, HH:mm or HH:mm:ss. Named from_time because 'from'
            is a Python keyword; the JSON body key is 'from'.
        to_time: wall-clock close, exclusive. Earlier than from_time = the window
            crosses midnight (22:00-06:00 is a night shift). Equal is refused.
        tz: IANA zone id, e.g. 'Europe/Bratislava'. Optional, default 'UTC'.

    Returns:
        ActorAvailabilityDTO — see actor_availability_get.
    """
    if actor_id is None or not str(actor_id).strip():
        raise MCPToolError("actor_id is required. Call actors_list() to see the ids.", status_code=400)
    if not days or not str(days).strip():
        raise MCPToolError("days is required — e.g. 'Mon-Fri', 'Mon,Wed,Fri' or 'Sat,Sun'.",
                           status_code=400)
    if not from_time or not str(from_time).strip() or not to_time or not str(to_time).strip():
        raise MCPToolError(
            "from_time and to_time are required — times of day like '07:00' and '21:30'. "
            "to_time earlier than from_time is a window that crosses midnight.",
            status_code=400)
    body = {"days": days, "from": from_time, "to": to_time}
    if tz is not None:
        body["tz"] = tz
    return _api_request("PUT", f"/v1/actors/{_path_segment(actor_id)}/availability", body)


def actor_override_add(actor_id: str, mode: str, to: Optional[str] = None,
                       until: Optional[str] = None,
                       from_time: Optional[str] = None,
                       note: Optional[str] = None) -> dict:
    """A temporary exception to an actor's window — 'dnes do 23:00', 'porucha'.

    Calls POST /api/v1/actors/{actor_id}/override. The window is absolute and expires
    on its own; there is no job to clean it up and nothing to undo later.

    `mode` is required and has no default: 'on' makes the actor available for the
    window (even outside the recurring one), 'off' takes it away. An exception that
    does not state its direction is not an instruction.

    This is also the lever the window-closing gate answers to. An actor about to be
    refused a claim with 409 WINDOW_CLOSING can extend its own window here, and the
    next claim is judged on the extended schedule — the same computation the inbox
    warning 'window_closing' is built from.

    Access: the actor's owner, an ADMIN user, or a token with the 'admin' scope.

    Error codes this tool can return:
    400 — mode missing or not 'on'/'off' (checked here), no end given ('to' or 'until'
        is required), 'to' and 'until' given with different values, an unparseable
        date-time, or to <= from_time.
    403 — not the owner, not an ADMIN user, and no 'admin' scope.
    404 — no actor has this id.
    401 — no credential.

    Args:
        actor_id: numeric actor id.
        mode: 'on' or 'off'. Required, no default. Case-insensitive.
        to: end of the window. ISO 8601 with an offset or 'Z' is an instant; a naive
            date-time is read as wall clock in the actor's availability zone — UTC if
            it has none.
        until: alias of `to`. Both with different values is a 400, not a precedence.
        from_time: start of the window. Optional, default now.
        note: free text, at most 255 characters.

    Returns:
        {"id", "actorId", "actorHandle", "fromAt", "fromAtUtc", "toAt", "toAtUtc",
        "mode", "status", "note", "active", "createdAt", "createdAtUtc"} — 201 Created.
    """
    if actor_id is None or not str(actor_id).strip():
        raise MCPToolError("actor_id is required. Call actors_list() to see the ids.", status_code=400)
    if mode is None or not str(mode).strip():
        raise MCPToolError(
            "mode is required — 'on' makes the actor available for the window, 'off' "
            "takes it away. There is no default: an exception that does not state its "
            "direction is not an instruction.", status_code=400)
    normalised = str(mode).strip().lower()
    if normalised not in ("on", "off"):
        raise MCPToolError(
            f"mode '{mode}' is not an override mode — use 'on' (available for the "
            f"window) or 'off' (not available).", status_code=400)
    if not to and not until:
        raise MCPToolError(
            "an override needs an end: pass to= (or until=), e.g. "
            "'2026-11-25T23:00:00+01:00'. A naive '2026-11-25T23:00:00' is read in the "
            "actor's availability zone.", status_code=400)
    if to and until and str(to).strip() != str(until).strip():
        raise MCPToolError(
            f"to and until are the same field and were given different values "
            f"('{to}' vs '{until}'). Pass one.", status_code=400)
    body = {"mode": normalised, "to": to if to else until}
    if from_time is not None:
        body["from"] = from_time
    if note is not None:
        body["note"] = note
    return _api_request("POST", f"/v1/actors/{_path_segment(actor_id)}/override", body)


def actor_schedule_next(actor_id: str, transitions: Optional[int] = None) -> dict:
    """Is this actor working now, and when does that change?

    Calls GET /api/v1/actors/{actor_id}/schedule/next. The same computation as the
    resource schedule, on the actor's own window and overrides — one calculator, two
    kinds of subject.

    Read by any authenticated caller.

    Error codes this tool can return:
    400 — transitions outside 1..20 (default 7).
    404 — no actor has this id.
    401 — no credential.

    Args:
        actor_id: numeric actor id.
        transitions: how many flips to return, 1..20. Optional, default 7.

    Returns:
        {"actorId", "actorHandle", "configured", "days", "from", "to", "tz", "at",
        "atUtc", "state", "inWindow", "scheduledOff", "reason", "activeOverride",
        "transitions"}. The state dictionary is the resource one — 'available',
        'scheduled_off', 'override_on', 'override_off' — and it is a plan's verdict,
        never a measurement: an actor with no schedule is 'available' with
        reason='not_configured', which is not the same as 'online'.
    """
    if actor_id is None or not str(actor_id).strip():
        raise MCPToolError("actor_id is required. Call actors_list() to see the ids.", status_code=400)
    if transitions is not None:
        text = str(transitions).strip()
        if not text.isdigit():
            raise MCPToolError(
                f"transitions must be a whole number between 1 and 20, got {transitions!r}. "
                "The default is 7 — omit the parameter to take it.",
                status_code=400)
        count = int(text)
        if count < 1 or count > 20:
            raise MCPToolError(
                f"transitions must be between 1 and 20, got {count}. The default is 7.",
                status_code=400)
        transitions = count
    query = _query_string({"transitions": transitions})
    return _api_request("GET", f"/v1/actors/{_path_segment(actor_id)}/schedule/next{query}")


# ─── MCP Server Setup ──────────────────────────────────────────────────────

def workitem_change_register(work_item_id: int, provider: str, project_ref: str, iid: int,
                             url: Optional[str] = None, branch: Optional[str] = None,
                             target_branch: Optional[str] = None,
                             depends_on_change_id: Optional[int] = None) -> dict:
    """Register one external change (a merge request or pull request) against a work item.

    Calls POST /api/v1/work-items/{work_item_id}/changes.

    This is the entry point of the adapter: the change lives in GitLab or GitHub, this
    system only keeps a mirror of it. The row is keyed by the natural key
    (provider, project_ref, iid), and registering it again is NOT a conflict — the
    natural key names one change in the external system, so a poller that reports the
    same change twice is behaving normally and gets the existing row back. A 409 here
    would force a "ask first, then insert" sequence, which over an external system is
    a race, not a safety measure.

    Vocabulary is the backend's, not this server's: provider is 'gitlab' or 'github',
    and an unknown value is a 400 that lists what is allowed. This tool deliberately
    does not keep its own copy of those lists — a rule stated twice is a rule that
    drifts, and the backend already names the allowed values in its error.

    Error codes this tool can return:
    400 — work_item_id or iid is not a positive integer, or provider/project_ref is
      missing (refused here, before any HTTP request); an unknown provider value comes
      from the backend with the allowed set.
    404 — the work item does not exist, or it sits in someone else's private project:
      its existence is not revealed.
    403 — the work item is in a public project the caller has no part in. Reading an
      item is open to anyone; registering a change against it is a write, and the 403
      body names the action that was attempted.
    400 — depends_on_change_id names a change that is not registered on this item.

    Args:
        work_item_id: the item this change belongs to.
        provider: 'gitlab' or 'github' — which external system the change lives in.
        project_ref: the project inside that provider, as the provider identifies it
            (a GitLab path like 'services/wiki4ai', a GitHub 'owner/repo').
        iid: the provider's own number for the change. Unique per project, not across
            projects — two providers on one item interleave their numbers, which is why
            ordering uses internal ids and never iid.
        url: optional link to the change.
        branch: the source branch, as the provider reports it.
        target_branch: the branch the change merges into.
        depends_on_change_id: id of another registered change this one must wait for.

    Returns:
        The change row: id, workItemId, provider, projectRef, iid, url, branch,
        targetBranch, state, ciStatus, hasConflicts, behindMain, dependsOnChangeId,
        naturalKey, blocksChangeIds, createdAt and the read-only createdAtUtc /
        updatedAt twins.
    """
    work_item_id = _validate_positive_id(work_item_id, field="work_item_id")
    if work_item_id is None:
        raise MCPToolError("work_item_id is required. Rejected by the MCP server before "
                           "any HTTP request was sent.", status_code=400)
    iid = _validate_positive_id(iid, field="iid")
    if iid is None:
        raise MCPToolError("iid is required: it is the provider's own number for the change. "
                           "Rejected by the MCP server before any HTTP request was sent.",
                           status_code=400)
    if depends_on_change_id is not None:
        depends_on_change_id = _validate_positive_id(depends_on_change_id,
                                                     field="depends_on_change_id")
    body = {
        "provider": provider,
        "projectRef": project_ref,
        "iid": iid,
        "url": url,
        "branch": branch,
        "targetBranch": target_branch,
        "dependsOnChangeId": depends_on_change_id,
    }
    return _api_request("POST", f"/v1/work-items/{work_item_id}/changes", body)


def workitem_change_list(work_item_id: int) -> dict:
    """List the changes registered on a work item, with the stack edges between them.

    Calls GET /api/v1/work-items/{work_item_id}/changes.

    Each row carries dependsOnChangeId (the change it waits for) and blocksChangeIds
    (the changes waiting for it). Both are computed from one query, not one query per
    row, so the stack of a work item is readable in a single call — which matters
    because the question an agent asks is never "what is this change" but "what can I
    merge now".

    Error codes this tool can return:
    400 — work_item_id is not a positive integer (refused here, before any HTTP).
    404 — the work item does not exist, or it is in someone else's private project.
    403 — the work item is in a public project the caller has no part in: a change list
      names branches and external urls, so it follows the same rule as the timeline.

    Args:
        work_item_id: the item whose changes to list.

    Returns:
        Dict {"items": [...]} of change rows in the same shape as
        workitem_change_register. WIKI4AI-265: the MCP protocol requires
        structured content to be an object, so the list travels under `items`.
    """
    work_item_id = _validate_positive_id(work_item_id, field="work_item_id")
    if work_item_id is None:
        raise MCPToolError("work_item_id is required. Rejected by the MCP server before "
                           "any HTTP request was sent.", status_code=400)
    return {"items": _api_request("GET", f"/v1/work-items/{work_item_id}/changes")}


def workitem_change_mirror(work_item_id: int, change_id: int, state: Optional[str] = None,
                           ci_status: Optional[str] = None, has_conflicts: Optional[bool] = None,
                           behind_main: Optional[int] = None) -> dict:
    """Report what the provider says now about one registered change.

    Calls POST /api/v1/work-items/{work_item_id}/changes/{change_id}/mirror.

    Only the four mirrored fields move, and an omitted field means "unchanged", so a
    poller sends only what actually moved. Everything the system decided for itself —
    which review verdicts cleared the change, what it depends on — is not writable
    through this surface: the adapter translates the provider's answer, it does not
    judge it.

    change_id is looked up nested under work_item_id, so a change id belonging to a
    different work item is a 404 and not a 403: the existence of someone else's change
    is not revealed by an error code.

    What the adapter must translate (this is the whole GitHub/GitLab difference, and it
    is why the vocabulary here is deliberately narrow):
      GitLab merge request  -> GitHub pull request
      'opened'              -> 'open'            -> state 'opened'
      'merged'              -> 'merged'          -> state 'merged'
      'closed'              -> 'closed'          -> state 'closed'
      pipeline status       -> check suite / status context -> ciStatus
    ciStatus is 'unknown' | 'running' | 'success' | 'failed'; a GitHub PR whose checks
    have not started yet is 'unknown', not 'success' — reporting an unchecked change as
    green is exactly the fiction this table exists to prevent. behind_main is how many
    commits the source is behind its target; a negative value is a 400 naming the field.

    Error codes this tool can return:
    400 — work_item_id or change_id is not a positive integer, or every mirrored field
      is omitted (a mirror that reports nothing is a bug, not a no-op). Unknown state or
      ci_status values come from the backend with the allowed set; a negative
      behind_main is refused before the entity can turn it into a 500.
    404 — the work item is not visible, or change_id is not a change of that item.
    403 — the work item is in a public project the caller has no part in.

    Args:
        work_item_id: the item the change belongs to.
        change_id: the internal id of the change (not the provider's iid).
        state: 'opened', 'merged' or 'closed' as the provider reports it now.
        ci_status: 'unknown', 'running', 'success' or 'failed'.
        has_conflicts: whether the provider says the change conflicts with its target.
        behind_main: commits behind the target branch, zero or more.

    Returns:
        The updated change row, including blocksChangeIds.
    """
    work_item_id = _validate_positive_id(work_item_id, field="work_item_id")
    change_id = _validate_positive_id(change_id, field="change_id")
    if work_item_id is None or change_id is None:
        raise MCPToolError("work_item_id and change_id are both required. Rejected by the "
                           "MCP server before any HTTP request was sent.", status_code=400)
    if state is None and ci_status is None and has_conflicts is None and behind_main is None:
        raise MCPToolError("mirror needs at least one of state, ci_status, has_conflicts, "
                           "behind_main. A mirror call that reports nothing is a bug, not a "
                           "no-op. Rejected by the MCP server before any HTTP request was sent.",
                           status_code=400)
    body = {
        "state": state,
        "ciStatus": ci_status,
        "hasConflicts": has_conflicts,
        "behindMain": behind_main,
    }
    return _api_request("POST",
                        f"/v1/work-items/{work_item_id}/changes/{change_id}/mirror", body)


def project_agent_brief(project_slug: str, actor: str = "", rules: str = "",
                        plan: str = "", decisions: str = "") -> dict:
    """The opening package for an agent working in a project (WIKI4AI-227).

    One call returns the hard project rules, the current plan, the work items the
    actor holds with their leases, the newest binding decisions and the actors of
    the project with the rule of where a question belongs — as one Markdown
    document. It is the replacement for the hand-written start prompt: the rules
    are read from the wiki each time, so a rule corrected in a document is in the
    next brief without anyone editing a prompt.

    Args:
        project_slug: slug of the project (not its id, not its title).
        actor: handle whose work items and lease to list. Omit it and the brief
            says the section was skipped instead of guessing who you are.
        rules: slug of the rules document. Optional — without it the brief looks
            for a document titled like "pravidlá"/"rules" and, if it finds
            nothing, lists the candidates rather than rendering an empty section.
        plan: same convention for the plan document.
        decisions: same convention for the decision registry; the brief quotes
            only the newest entries, because an agent handed the whole registry
            spends the context it needed for the work on its history.

    Returns:
        {"markdown": str, "project": slug} — the document as the backend wrote it.

    Refused before any HTTP request: an empty project slug.
    """
    if not project_slug or not project_slug.strip():
        raise MCPToolError(
            "project_slug is required: the brief is composed per project.",
            status_code=400,
        )

    def _optional(value: str):
        return value.strip() if value and value.strip() else None

    query = _query_string({
        "actor": _optional(actor),
        "rules": _optional(rules),
        "plan": _optional(plan),
        "decisions": _optional(decisions),
    })
    markdown = _api_request_text(
        "GET", f"/v1/projects/{_path_segment(project_slug.strip())}/agent-brief{query}")
    return {"markdown": markdown, "project": project_slug.strip()}

# ─── Project role aliases and escalation policy (WIKI4AI-228, D-97) ────────
#
# D-97 rejected the tempting design: a "director" role that carries authority.
# Aliases are additive NAMES on the ceiling that already exists (observer→viewer,
# reviewer→worker, manager→planner, owner/director→admin); the escalation policy
# answers a different question — who decides when a question is reserved. The MCP
# surface keeps those two apart, and the tools below say so where an agent reads
# it: in the docstring that becomes the tool description.

PROJECT_ROLE_ALIASES = ("owner", "director", "manager", "worker", "reviewer", "observer")


def _require_positive_id(value, *, field: str) -> int:
    """_validate_positive_id allows None (optional ids); these three tools need real ones."""
    validated = _validate_positive_id(value, field=field)
    if validated is None:
        raise MCPToolError(
            f"{field} is required and must be a positive integer. Rejected by the MCP server "
            "before any HTTP request was sent.",
            status_code=400,
        )
    return validated


def project_actor_set_alias(project_id: int, actor_id: int,
                            role_alias: Optional[str] = None) -> dict:
    """Name an actor's project role — a name, never a capability (WIKI4AI-228, D-97).

    Calls PUT /api/v1/projects/{projectId}/actors/{actorId}/alias.

    D-97 is the whole point of this tool, which is why the docstring is long: an
    alias does not change what an actor may do. The backend answers with the
    ORIGINAL role in 'role' and adds the alias in 'roleAlias'. Setting an alias
    raises nothing; removing one lowers nothing. If more capability is needed,
    that is a role change (PUT …/actors/{actorId}); if a different DECISION right
    is needed, that is the escalation policy — not a role.

    'director' is special in exactly one way: it also rewrites the director mirror
    in the project's escalation policy, in the same backend call. That is why there
    is no separate tool for designating a director.

    Error codes this tool can return:
    400 — role_alias is not one of the six names (refused by the MCP server before
        any HTTP request is sent, and the message lists the allowed values), or an
        id is missing or not a positive integer.
    403 — the caller may not manage the project's actors.
    404 — the project (or a private one the caller cannot see), or no such
        assignment.
    409 — another actor already holds that alias in this project. The message names
        the current holder, so it can be removed deliberately instead of guessed at.

    Args:
        project_id: positive integer.
        actor_id: positive integer.
        role_alias: owner | director | manager | worker | reviewer | observer,
            case-insensitive. None or an empty string CLEARS the alias — moving an
            alias is a two-step operation and clearing is its first half.

    Returns:
        ProjectActorDTO: id, projectId, actorId, role (unchanged), roleAlias (the
        new name or absent), createdAt, createdAtUtc.
    """
    project_id = _require_positive_id(project_id, field="project_id")
    actor_id = _require_positive_id(actor_id, field="actor_id")

    if role_alias is None or not str(role_alias).strip():
        normalized = None
    else:
        normalized = str(role_alias).strip().lower()
        if normalized not in PROJECT_ROLE_ALIASES:
            raise MCPToolError(
                f"Invalid role_alias {role_alias!r}. Allowed values: "
                + ", ".join(PROJECT_ROLE_ALIASES)
                + ". Pass None (or an empty string) to clear the alias. Rejected by the MCP "
                "server before any HTTP request was sent.",
                status_code=400,
            )

    return _api_request(
        "PUT",
        f"/v1/projects/{project_id}/actors/{actor_id}/alias",
        {"roleAlias": normalized},
    )


def project_escalation_policy_get(project_id: int) -> dict:
    """Who decides for the owner here, and which categories are reserved (WIKI4AI-228).

    Calls GET /api/v1/projects/{projectId}/escalation-policy.

    A project without a director still HAS a policy: the answer arrives with
    directorActorId absent and the seeded default categories. Reading writes
    nothing, so looking is free.

    Error codes this tool can return:
    400 — project_id missing or not a positive integer (refused here, before any
        request).
    404 — the project does not exist, or it is private to somebody else.

    Args:
        project_id: positive integer.

    Returns:
        {"projectId", "directorActorId" (absent when there is no director),
         "reservedCategories" (list of strings), "mandate", "autoApprovalPolicy"
         (absent when the project automates no approvals — WIKI4AI-238),
         "updatedAt", "updatedAtUtc"}.
    """
    project_id = _require_positive_id(project_id, field="project_id")
    return _api_request("GET", f"/v1/projects/{project_id}/escalation-policy")


def project_escalation_policy_update(project_id: int,
                                     reserved_categories: Optional[list] = None,
                                     mandate: Optional[str] = None,
                                     auto_approval_policy: Optional[str] = None) -> dict:
    """Change the reserved categories, the mandate and the auto approval policy.

    Calls PUT /api/v1/projects/{projectId}/escalation-policy.

    There is deliberately NO director argument here. D-97 made the director a
    designation — the 'director' alias on an actor assignment — and the policy row
    only mirrors it, written by that same backend call. A tool that wrote the
    mirror directly would let alias and mirror disagree, and the disagreement is
    what an agent would act on when it routes a reserved question. Designate with
    project_actor_set_alias instead.

    auto_approval_policy (WIKI4AI-238) is the project's standing yes/no for host
    changes: comma-separated rules, each 'allow:<glob>' or 'deny:<glob>', matched
    case-sensitively against the command of an approval_request, FIRST match wins.
    'allow:escalate sandbox*' is the card's "sandbox vždy povoliť"; put 'deny:'
    exceptions BEFORE the broad 'allow:*'. A matching request is decided by the
    project's director without a human and the decision comment says so
    (auto_resolved, policy_rule). No policy — the default — means every request
    waits for a person, exactly as before. A malformed rule is refused with 400
    at this door; a policy that silently matches nothing is not a policy.

    Error codes this tool can return:
    400 — all arguments omitted (an empty change), or the backend refuses a blank,
        duplicate or over-long category, more than 50 categories, a mandate over
        2000 characters, or an auto_approval_policy over 255 characters or with a
        rule that is not 'allow:<glob>' / 'deny:<glob>'.
    403 — the caller is not an admin of the project.
    404 — the project does not exist, or it is private to somebody else.

    Args:
        project_id: positive integer.
        reserved_categories: list of category names. An empty list clears them;
            omitting the argument leaves them as they are.
        mandate: free text, at most 2000 characters; omit to leave unchanged.
        auto_approval_policy: the rule list above; an empty string clears it back
            to human-only, omitting the argument leaves it as it is.

    Returns:
        The updated policy — same shape as project_escalation_policy_get.
    """
    project_id = _require_positive_id(project_id, field="project_id")
    if reserved_categories is None and mandate is None and auto_approval_policy is None:
        raise MCPToolError(
            "Nothing to change: pass reserved_categories, mandate and/or "
            "auto_approval_policy. The director is not "
            "settable here — designate with project_actor_set_alias using the 'director' "
            "alias. Rejected by the MCP server before any HTTP request was sent.",
            status_code=400,
        )

    body: dict = {}
    if reserved_categories is not None:
        body["reservedCategories"] = list(reserved_categories)
    if mandate is not None:
        body["mandate"] = mandate
    if auto_approval_policy is not None:
        body["autoApprovalPolicy"] = auto_approval_policy
    return _api_request("PUT", f"/v1/projects/{project_id}/escalation-policy", body)


# ─── Native dependencies and campaigns (WIKI4AI-236) ─────────────────────────

def workitem_dependencies_add(work_item_id: int, depends_on: list) -> dict:
    """Add native 'dependsOn' edges to a work item (WIKI4AI-236).

    Calls POST /api/v1/work-items/{id}/dependencies with body
    {"dependsOn": [<workItemId>, ...]}. While any depended-on item is neither
    'done' nor 'cancelled', the backend refuses to move this item to 'ready'
    and refuses to claim it (409 DEPENDENCY_BLOCKED listing the blockers) —
    the gate is enforced by the backend, not by this tool. Idempotent: an
    existing pair changes nothing. A dependency on itself is 400; a cycle is
    409 DEPENDENCY_CYCLE. Campaign gates (campaign B waits for campaign A)
    block the same way and are visible through workitem_dependencies_get.

    Error codes this tool can return:
    400 — work_item_id is not a positive integer, depends_on is empty, or the
        item would depend on itself.
    403 — the caller is not the project owner, an ADMIN user, or an actor with
        at least the 'planner' role in the item's project.
    404 — the item or a dependency target does not exist (or lives in a
        private project the caller cannot see).
    409 — the new edge would close a cycle (DEPENDENCY_CYCLE).

    EPIC ADVISORY (WIKI4AI-263): when a target looks like an epic — an 'epic' label,
    child items via parent_id, or three or more items now depending on it — the edge
    is still created and the response carries an additive 'warnings' list with the
    token EPIC_DEPENDENCY. It recommends the soft 'after:<ref>' queue label
    (WIKI4AI-244), which orders the stack without ever blocking ready/claim, and
    notes that an ADMIN can close a finished epic in one call (workitem_update
    status=done from 'ready', WIKI4AI-263) to unlock every dependent. The warning
    refuses nothing; it names the trap of arming a gate whose release condition is
    an epic finishing.

    Args:
        work_item_id: positive integer.
        depends_on: list of work item ids this item must wait for.

    Returns:
        The item's dependencies after the add: dependsOn[] with status and
        satisfied flags, campaignIds[], campaignBlockers[], and — only when an
        epic advisory fired — warnings[] (WIKI4AI-263).
    """
    work_item_id = _require_positive_id(work_item_id, field="work_item_id")
    if not depends_on:
        raise MCPToolError(
            "depends_on must be a non-empty list of work item ids. Rejected by the "
            "MCP server before any HTTP request was sent.",
            status_code=400,
        )
    targets = [_require_positive_id(v, field="depends_on[]") for v in depends_on]
    return _api_request("POST", f"/v1/work-items/{work_item_id}/dependencies",
                        {"dependsOn": targets})


def workitem_dependencies_get(work_item_id: int) -> dict:
    """Read the native dependency view of a work item (WIKI4AI-236).

    Calls GET /api/v1/work-items/{id}/dependencies. Returns dependsOn[] (each
    with status and whether the gate sees it satisfied), campaignIds[] the item
    belongs to, and campaignBlockers[] — the campaign gates that currently
    prevent 'ready'/claim. Empty lists mean the item is ungated and behaves
    exactly as an item without this feature.

    Error codes this tool can return:
    400 — work_item_id is not a positive integer.
    403 — the caller is not authenticated.
    404 — the item does not exist, or it lives in a private project the caller
        cannot see.

    Args:
        work_item_id: positive integer.

    Returns:
        {"workItemId": ..., "dependsOn": [...], "campaignIds": [...],
         "campaignBlockers": [...]}
    """
    work_item_id = _require_positive_id(work_item_id, field="work_item_id")
    return _api_request("GET", f"/v1/work-items/{work_item_id}/dependencies")


def workitem_dependencies_remove(work_item_id: int, depends_on_id: int) -> dict:
    """Remove one native dependsOn edge (WIKI4AI-268).

    Calls DELETE /api/v1/work-items/{id}/dependencies/{dependsOnId}. WIKI4AI-236
    gave no door back out of a dependency: an edge could only ever open by its
    target finishing, and a wrongly armed edge deadlocked a real stack (a slice
    depending on its own epic, the epic waiting on its slices — the incident this
    card ends). This is the removal half: one edge at a time, and the ready gate
    reopens on the next read — an item whose last unmet edge was just removed
    moves backlog → ready by an ordinary workitem_update and is claimable.

    Access is the rule of workitem_dependencies_add, unchanged: the project owner,
    an ADMIN user, or an actor with at least the 'planner' role — whoever may arm
    the gate may disarm it.

    Error codes this tool can return:
    400 — work_item_id or depends_on_id is not a positive integer (refused here,
        before any HTTP request).
    403 — the caller has no queue-edit role in the item's project.
    404 — the item does not exist (or lives in a private project the caller cannot
        see), or the edge does not exist. A missing edge is 404, not a silent 204
        — the coordination API's convention for an addressed resource that is not
        there (reservation_release, comment retract, change mirror answer the same).

    The removal is recorded on the item's timeline as a 'dependency_removed' event
    (work_item_events; visible through project_events). No cycle check runs:
    removing an edge cannot create a cycle.

    Args:
        work_item_id: positive integer — the item that carries the edge.
        depends_on_id: positive integer — the target of the edge to remove.

    Returns:
        {} on success (the endpoint answers 204 No Content).
    """
    work_item_id = _require_positive_id(work_item_id, field="work_item_id")
    depends_on_id = _require_positive_id(depends_on_id, field="depends_on_id")
    return _api_request("DELETE",
                        f"/v1/work-items/{work_item_id}/dependencies/{depends_on_id}")


def actor_wake_set(handle: str, adapter: str, url: str, window_minutes: int = 10,
                   secret: str = "", policy_kinds: str = "", params: str = "") -> dict:
    """Configure how an idle agent gets woken when its inbox gets something it cares about.

    WIKI4AI-218. The wake does not fire where a comment is written; it reads the same
    inbox the agent reads, from its own cursor, and asks what is new. That is why the
    policy is expressed in inbox happenings and not in code paths.

    Args:
        handle: the actor's handle (e.g. 'dsh207-manager'), not its numeric id.
        adapter: 'webhook' for any HTTP endpoint (the body is signed with HMAC when a
            secret is set), or 'dsh' for a DeepSeek Harness session.
        url: where to deliver. For 'dsh' it may contain '{sessionId}', filled from params.
        window_minutes: at most one wake per this many minutes per actor. Entries that
            arrive inside the window are not lost — the cursor stays, and the next pass
            delivers them together.
        secret: write-only. For 'webhook' it is the HMAC key; for 'dsh' it is the bearer
            token. It is never returned, so reading the config back shows 'secretSet'.
        policy_kinds: comma-separated subset of mention, handoff, decision, blocker,
            lease_reaped, events, item. Empty means the card's default:
            mention, decision, blocker, handoff, lease_reaped.
        params: adapter parameters as a JSON object, e.g. {"sessionId": "abc"}.
            Never put a secret here — this value is shown in the UI.

    Returns the stored configuration (without the secret).
    """
    if not handle or not handle.strip():
        raise MCPToolError("handle is required", status_code=400)
    body = {"adapterType": adapter, "urlTemplate": url, "windowMinutes": window_minutes}
    if secret:
        body["secret"] = secret
    if policy_kinds:
        body["policyKinds"] = policy_kinds
    if params:
        body["params"] = params
    return _api_request("PUT", f"/v1/actors/{_path_segment(handle.strip())}/wake", body)


def actor_wake_get(handle: str) -> dict:
    """Read an actor's wake configuration: adapter, URL, window, policy, cursor.

    WIKI4AI-218. The secret is never included — 'secretSet' says whether one exists.
    """
    if not handle or not handle.strip():
        raise MCPToolError("handle is required", status_code=400)
    return _api_request("GET", f"/v1/actors/{_path_segment(handle.strip())}/wake")


def wake_log(handle: str, limit: int = 20) -> dict:
    """The wake log of an actor: what was sent, what was coalesced and why.

    WIKI4AI-218. Rows with outcome 'coalesced' answer "why did my agent get one prompt
    for five comments" — the log records decisions not to send as well as sends, which
    is the only way that question can be answered after the fact.

    Returns:
        Dict {"items": [...]} of wake rows, newest first. WIKI4AI-265: the MCP
        protocol requires structured content to be an object, so the list
        travels under `items`.
    """
    if not handle or not handle.strip():
        raise MCPToolError("handle is required", status_code=400)
    path = f"/v1/actors/{_path_segment(handle.strip())}/wake/log" + _query_string(
        {"size": limit} if limit else {})
    return {"items": _api_request("GET", path)}


# ─── Session checkpoint (WIKI4AI-226) ────────────────────────────────────────

def _checkpoint_actor_identity() -> dict:
    """Who this credential is, for defaults that must not be guessed."""
    who = actor_whoami()
    return who if isinstance(who, dict) else {}


def checkpoint_save(work_item_id: int, goal: str, done: list, remaining: list,
                    next_step: str, in_progress: Optional[list] = None,
                    open_decisions: Optional[list] = None,
                    binding_rules: Optional[list] = None,
                    doc_links: Optional[list] = None,
                    to_handle: Optional[str] = None,
                    context: Optional[str] = None) -> dict:
    """Save the state of your session as a structured checkpoint (WIKI4AI-226).

    A checkpoint is a handoff that is an OBJECT, not prose: the goal, what is done, what
    remains, where to go next — plus the optional structure the card names (in-progress
    work with branches/MRs, open decisions, binding rules, doc links). Save it as you go
    (every N turns, or when the context fills up); a new session in ANY harness resumes
    from `checkpoint_resume` with no manual assembly.

    Where it is stored, and why there: the checkpoint is an append-only `handoff` comment
    on the work item whose payload carries a typed `checkpoint` block. That is deliberate
    — the nine comment kinds are locked and a new table would mean a migration (D-105),
    while a handoff comment is already read by `GET /work-items/{id}/comments` and lands
    in the target actor's inbox. So the checkpoint is visible through every read that
    already exists, its versions are its comment ids (each save is a new immutable row),
    and handoffs without the block behave exactly as they did before.

    The handoff contract still applies: `to_handle` must name an existing ACTIVE actor
    who is a member of the item's project. Leave `to_handle` out and it defaults to the
    actor of this credential — a checkpoint is a handoff to your own next session.

    Secrets: the WIKI4AI-234 guard scans every string of the checkpoint before it is
    stored. A checkpoint carrying a vault value or a token-shaped string is refused (422)
    and the value is never echoed. Reference credentials out-of-band ("vault entry 74").

    Error codes this tool can return:
    400 — work_item_id is not a positive integer; refused here, before any request.
    403 — this credential names no actor and no to_handle was given, or you have no role
        in the item's project.
    404 — the item does not exist or is in a private project you cannot see.
    422 — the checkpoint block is incomplete or mistyped: the message names every
        missing field ('checkpoint.remaining', 'checkpoint.next', ...), and the comment
        is not stored. Also 422 from the secret guard when a value looks like a secret.

    Args:
        work_item_id: the item this session's work belongs to.
        goal: the target of the session (non-empty text).
        done: list of what was finished.
        remaining: list of what is still to do — required, because the incident this
            card ends is a handoff that lost "what was still to do" in prose.
        next_step: where to go next (non-empty text; the payload key is 'next').
        in_progress: optional list — work in flight, with branches and MRs.
        open_decisions: optional list of decisions not yet made.
        binding_rules: optional list of rules the next session must respect.
        doc_links: optional list of docs / URLs / comment ids worth reading first.
        to_handle: handoff target; defaults to the actor of this credential.
        context: optional handoff context text; defaults to the goal.

    Returns:
        The created comment (id, workItemId, kind 'handoff', body, payload, createdAt).
        Its payload.checkpoint is the block exactly as you sent it.
    """
    work_item_id = _validate_positive_id(work_item_id, field="work_item_id")

    missing = []
    if not isinstance(goal, str) or not goal.strip():
        missing.append("checkpoint.goal")
    if not isinstance(done, list):
        missing.append("checkpoint.done")
    if not isinstance(remaining, list):
        missing.append("checkpoint.remaining")
    if not isinstance(next_step, str) or not next_step.strip():
        missing.append("checkpoint.next")
    if missing:
        raise MCPToolError(
            "422 — the checkpoint block is incomplete: " + ", ".join(missing)
            + ". goal/next are non-empty text, done/remaining are lists. Nothing was sent.",
            status_code=422,
        )

    handle = (to_handle or "").strip()
    if not handle:
        who = _checkpoint_actor_identity()
        handle = who.get("handle") or ""
        if not handle:
            raise MCPToolError(
                "checkpoint_save needs a to_handle, and this credential names no actor. "
                "Pass to_handle explicitly, or use a w4a_ token bound to an actor.",
                status_code=403,
            )

    block = {"goal": goal.strip(), "done": done, "remaining": remaining,
             "next": next_step.strip()}
    for key, value in (("in_progress", in_progress), ("open_decisions", open_decisions),
                       ("binding_rules", binding_rules), ("doc_links", doc_links)):
        if value is not None:
            if not isinstance(value, list):
                raise MCPToolError(f"422 — 'checkpoint.{key}' must be a list.", status_code=422)
            block[key] = value

    payload = {
        "to_handle": handle,
        "context": (context or goal).strip(),
        "checkpoint": block,
    }
    body_text = f"checkpoint: {block['goal']}"
    try:
        return _api_request("POST", f"/v1/work-items/{work_item_id}/comments",
                            {"kind": "handoff", "body": body_text, "payload": payload})
    except MCPToolError as err:
        if err.status_code == 422:
            raise MCPToolError(
                "422 — the checkpoint block breaks its contract (goal, done[], remaining[], "
                f"next required). Backend said: {err.message}. Nothing was stored.",
                status_code=422,
                details=err.details,
            ) from None
        raise


def checkpoint_resume(actor_id: Optional[int] = None,
                      work_item_id: Optional[int] = None) -> dict:
    """The newest checkpoint of an actor, plus text ready to paste as the first prompt.

    WIKI4AI-226. This is the resume door: a new session in any harness continues from its
    output with no manual work. It returns both halves — `checkpoint`, the structured
    object exactly as saved (round-trip: 'remaining' is never lost), and `resumeText`,
    the same state rendered as an opening prompt.

    Calls GET /api/v1/actors/{id}/checkpoint-resume. Access is the inbox rule: your own
    actor, or an ADMIN. The read is bounded (it scans the newest handoffs, newest first)
    and never follows references inside a checkpoint, so cycles in checkpoint data cannot
    hang it. GET — it never advances a cursor and never moves a seen-marker.

    Error codes this tool can return:
    400 — actor_id / work_item_id is not a positive integer.
    403 — the checkpoint belongs to another actor, or this credential names no actor and
        no actor_id was given.
    404 — the actor has no checkpoint handoff (yet), or none on the given work item.

    Args:
        actor_id: whose checkpoint to read; defaults to the actor of this credential.
        work_item_id: optional — restrict to one work item.

    Returns:
        Dict with actorHandle, workItemId, commentId (the version), savedAtUtc,
        checkpoint (the object), resumeText (the prompt).
    """
    resolved_actor = actor_id
    if resolved_actor is None:
        who = _checkpoint_actor_identity()
        resolved_actor = who.get("actorId")
        if resolved_actor is None:
            raise MCPToolError(
                "checkpoint_resume needs an actor_id, and this credential names no actor. "
                "Pass actor_id explicitly, or use a w4a_ token bound to an actor.",
                status_code=403,
            )
    resolved_actor = _validate_positive_id(resolved_actor, field="actor_id")
    if work_item_id is not None:
        resolved_item = _validate_positive_id(work_item_id, field="work_item_id")
        path = (f"/v1/actors/{resolved_actor}/checkpoint-resume"
                + _query_string({"workItemId": resolved_item}))
    else:
        path = f"/v1/actors/{resolved_actor}/checkpoint-resume"
    return _api_request("GET", path)


def actor_event_report(actor_id: int, event_type: str, pct: Optional[int] = None,
                       detail: Optional[str] = None,
                       session_ref: Optional[str] = None) -> dict:
    """Report one health event of an agent's own harness session (WIKI4AI-232).

    The adapter of a harness sees its session dying minutes before it does: a failed
    compaction is in its own logs long before the crash. Until this tool those logs were
    the only witness, and a watchdog had to read them out of the container — facts it
    could not act on anywhere else. This tool posts what the adapter already knows; the
    backend stores it and its rules decide whether it is an alert.

    Calls POST /api/v1/actors/{id}/events. `event_type` is a closed vocabulary —
    `turn_error`, `context_usage`, `compaction_failed`, `subagent_failed`, `stuck` — and
    an unknown value comes back as a 400 that names the values that do exist, because a
    silently dropped report is the exact failure this story removes. `context_usage`
    requires `pct`, the percent of the context window in use (0..100).

    Error codes this tool can return:
    400 — event_type missing or unknown, context_usage without pct, pct outside 0..100.
    403 — the actor belongs to somebody else; only its owner or an ADMIN may report.
    404 — the actor does not exist.

    Args:
        actor_id: whose session the report is about.
        event_type: one of the five values above.
        pct: percent of the context window in use; required for context_usage.
        detail: optional free text for the reader, max 512 characters.
        session_ref: optional harness session this report belongs to.

    Returns:
        Dict with id, actorId, eventType, pct, detail, sessionRef, createdAt,
        createdAtUtc — the stored row, so the caller can see what was recorded.
    """
    resolved = _validate_positive_id(actor_id, field="actor_id")
    body: dict = {"eventType": event_type}
    if pct is not None:
        body["pct"] = pct
    if detail is not None:
        body["detail"] = detail
    if session_ref is not None:
        body["sessionRef"] = session_ref
    return _api_request("POST", f"/v1/actors/{resolved}/events", body)


def actor_events(actor_id: int, page: Optional[int] = None,
                 size: Optional[int] = None) -> dict:
    """The health-event log of an actor, newest first (WIKI4AI-232).

    This is the read half of the health story: a watchdog used to reconstruct these
    facts by reading harness logs out of a container (`docker exec … cat
    session.jsonl.zstd`). Here they are rows, ordered, with the percent of the context
    window in use on the row that carried it.

    Calls GET /api/v1/actors/{id}/events. Read is open to any authenticated caller,
    like the actor registry: the watchdog is not the actor's owner, and requiring it to
    be would defeat the point. GET — it advances nothing and stores nothing.

    Error codes this tool can return:
    400 — actor_id is not a positive integer.
    404 — the actor does not exist.

    Args:
        actor_id: whose log to read.
        page: 0-based page; default 0.
        size: page size, capped at 100; default 50.

    Returns:
        Dict {"items": [...]} — the page of events: id, actorId, eventType, pct,
        detail, sessionRef, createdAt, createdAtUtc — newest first. WIKI4AI-265:
        the backend answers a JSON array; the MCP protocol requires structured
        content to be an object, so the list travels under `items`.
    """
    resolved = _validate_positive_id(actor_id, field="actor_id")
    path = f"/v1/actors/{resolved}/events" + _query_string(
        {"page": page, "size": size})
    return {"items": _api_request("GET", path)}


def actor_alerts(actor_id: int, page: Optional[int] = None,
                 size: Optional[int] = None) -> dict:
    """Health alerts raised for an actor by the backend's own rules (WIKI4AI-232).

    A fact is not a decision. The rules turn reports into alerts — context over the
    threshold, compaction failing twice in a window — and each alert carries in `detail`
    the recommendation verbatim ("ulož checkpoint a začni novú reláciu"), so the reader
    does not have to derive advice from a rule key. One open alert per (actor, rule):
    an alert per report stops being an alert.

    Calls GET /api/v1/actors/{id}/alerts. Read is open to any authenticated caller;
    `resolved` is a flag, not a workflow — nobody claims an alert.

    Error codes this tool can return:
    400 — actor_id is not a positive integer.
    404 — the actor does not exist.

    Args:
        actor_id: whose alerts to read.
        page: 0-based page; default 0.
        size: page size, capped at 100; default 50.

    Returns:
        Dict {"items": [...]} — the page of alerts: id, actorId, ruleKey, detail,
        resolved, createdAt, createdAtUtc — newest first. WIKI4AI-265: the
        backend answers a JSON array; the MCP protocol requires structured
        content to be an object, so the list travels under `items`.
    """
    resolved = _validate_positive_id(actor_id, field="actor_id")
    path = f"/v1/actors/{resolved}/alerts" + _query_string(
        {"page": page, "size": size})
    return {"items": _api_request("GET", path)}


def create_mcp_server() -> FastMCP:
    """Create and configure the Wiki4AI MCP server with all tools.

    Returns the module-level mcp instance that already has resources registered
    via @mcp.resource decorators. Tools are added here for explicit registration.
    """
    # Use the existing module-level mcp instance (resources auto-registered)
    global mcp

    # Register tools using add_tool() for clean tool names (e.g., list_projects instead of tool_list_projects_post)
    mcp.add_tool(health_check)
    mcp.add_tool(list_projects)
    mcp.add_tool(get_project)
    mcp.add_tool(create_project)
    mcp.add_tool(update_project)
    mcp.add_tool(delete_project)
    mcp.add_tool(list_documents)
    mcp.add_tool(create_document)
    mcp.add_tool(batch_create_documents)
    mcp.add_tool(get_document)
    mcp.add_tool(update_document)
    mcp.add_tool(delete_document)
    mcp.add_tool(get_document_content)
    mcp.add_tool(add_link)
    mcp.add_tool(remove_link)
    mcp.add_tool(get_links)
    mcp.add_tool(get_backlinks)
    mcp.add_tool(search_documents)
    mcp.add_tool(search_documents_global)
    mcp.add_tool(upload_image)
    mcp.add_tool(import_document)
    mcp.add_tool(move_document)
    mcp.add_tool(copy_document)
    mcp.add_tool(get_mermaid_guide)
    mcp.add_tool(get_plantuml_guide)
    mcp.add_tool(calendar_create_event)
    mcp.add_tool(calendar_list_events)
    mcp.add_tool(calendar_update_event)
    mcp.add_tool(calendar_delete_event)
    mcp.add_tool(calendar_list_event_types)
    mcp.add_tool(calendar_create_event_type)
    mcp.add_tool(vault_status)
    mcp.add_tool(vault_list_entries)
    mcp.add_tool(vault_search_entries)
    mcp.add_tool(vault_get_entry)
    mcp.add_tool(vault_create_entry)
    mcp.add_tool(vault_update_entry)
    mcp.add_tool(vault_delete_entry)
    mcp.add_tool(vault_scan_notes_secrets)

    # Coordination layer (WIKI4AI-158, WIKI4AI-159): actors, work items, inbox,
    # capacity ledger. Registered here so they appear in the MCP tools list.
    mcp.add_tool(actor_whoami)
    mcp.add_tool(workitem_list)
    mcp.add_tool(project_questions)
    mcp.add_tool(project_approvals)
    # WIKI4AI-233: notifikačné kanály — read routing + notify(kind, text).
    mcp.add_tool(project_notification_channels)
    mcp.add_tool(project_notify)
    mcp.add_tool(workitem_get)
    mcp.add_tool(workitem_create)
    mcp.add_tool(workitem_claim)
    mcp.add_tool(workitem_renew)
    mcp.add_tool(workitem_release)
    mcp.add_tool(workitem_next)
    mcp.add_tool(workitem_queue_get)
    mcp.add_tool(workitem_queue_set)
    mcp.add_tool(queue_next)
    mcp.add_tool(queue_view)
    mcp.add_tool(queue_move)
    mcp.add_tool(queue_cancel)
    mcp.add_tool(queue_add)
    mcp.add_tool(queue_update)
    mcp.add_tool(workitem_external_create)
    mcp.add_tool(workitem_update)
    mcp.add_tool(workitem_comment)
    mcp.add_tool(workitem_comment_get)
    mcp.add_tool(comment_get)
    mcp.add_tool(workitem_comment_supersede)
    mcp.add_tool(workitem_comment_retract)
    mcp.add_tool(workitem_decision)
    mcp.add_tool(workitem_decisions)
    mcp.add_tool(inbox_poll)
    mcp.add_tool(inbox_mark_seen)
    mcp.add_tool(project_events)
    mcp.add_tool(project_throughput)
    # WIKI4AI-270: metriky toku — aditivný nástroj vedľa throughput, endpoint
    # throughput ani jeho čísla sa nemenia. Parita REST = MCP je aditivná.
    mcp.add_tool(project_flow_metrics)
    mcp.add_tool(resource_list)
    mcp.add_tool(resource_get)
    mcp.add_tool(reservation_list)
    mcp.add_tool(reservation_create)
    mcp.add_tool(reservation_release)
    # WIKI4AI-251 MR1: dostupnost zdroja — plán, dočasná výnimka a vypočítaná
    # budúcnosť. Parita REST = MCP = CLI = klient je záväzná: operácia bez
    # nástroja by znamenala, že agent nevie, kedy zdroj má byť hore.
    mcp.add_tool(resource_availability_get)
    mcp.add_tool(resource_availability_set)
    mcp.add_tool(resource_override_add)
    mcp.add_tool(resource_schedule)
    # WIKI4AI-251 MR2: akcie pri hranici okna + planovaci gating. Parita
    # REST = MCP = CLI = klient je zavazna: agent, ktory sa pita na okno
    # zdroja, sa pozerá aj na okno vlastne — a oboje musi mat rovnaky tvar.
    mcp.add_tool(resource_actions_get)
    mcp.add_tool(resource_actions_set)
    mcp.add_tool(resource_due_actions)
    # WIKI4AI-251 časť E: druhá polovica okruhu — adaptér hlási, čo vykonal, a log
    # výsledkov sa dá čítať. Parita REST = MCP = CLI = klient; bez nástroja by agent
    # nemal ako povedať, že WoL bol odoslaný ale stroj je dolu.
    mcp.add_tool(resource_action_result)
    mcp.add_tool(resource_action_results)
    # WIKI4AI-148: admin nahľad do auditu čítania trezora (tabela V50 z WIKI4AI-264).
    # Parita REST = MCP = CLI = python klient = TS klient je záväzná (D-100). Cesta je
    # mimo /api/v1/vault/** — vault matcher púšťa tokeny s vault-grantom, a audit je
    # dôkaz práve o tom, čo také tokeny čítali; nástroj preto prináleží operátorovi
    # s admin-scope tokenom, nie agentovi.
    mcp.add_tool(vault_read_audit)
    mcp.add_tool(actor_availability_get)
    mcp.add_tool(actor_availability_set)
    mcp.add_tool(actor_override_add)
    mcp.add_tool(actor_schedule_next)
    mcp.add_tool(workitem_change_register)
    mcp.add_tool(workitem_change_list)
    mcp.add_tool(workitem_change_mirror)
    mcp.add_tool(project_agent_brief)
    mcp.add_tool(actor_wake_set)
    mcp.add_tool(actor_wake_get)
    mcp.add_tool(wake_log)
    mcp.add_tool(project_actor_set_alias)
    mcp.add_tool(project_escalation_policy_get)
    mcp.add_tool(project_escalation_policy_update)
    mcp.add_tool(workitem_dependencies_add)
    mcp.add_tool(workitem_dependencies_get)
    # WIKI4AI-268: the removal door of the same gate — parity with the DELETE path.
    mcp.add_tool(workitem_dependencies_remove)
    # WIKI4AI-226: odovzdávka ako objekt — checkpoint_save píše handoff s typovanym
    # checkpoint blokom, checkpoint_resume číta najnovší + renderuje resume prompt.
    mcp.add_tool(checkpoint_save)
    mcp.add_tool(checkpoint_resume)

    # WIKI4AI-232: adaptér harnessu hlási zdravie vlastnej relácie. Parita
    # trojuholník (klient + nástroj + CLI) je zámerná: operácia bez nástroja by
    # znamenala, že agent o svojom vyčerpanom kontexte nevie nič.
    mcp.add_tool(actor_event_report)
    mcp.add_tool(actor_events)
    mcp.add_tool(actor_alerts)

    # Offline fronta (WIKI4AI-241): náhľad do lokálnej úschovy zápisov, ktoré
    # sa pre výpadok backendu nedostali k API. Nástroj nerobí žiadne HTTP
    # volanie — funguje aj pri nedostupnom serveri.
    mcp.add_tool(offline_queue_list)

    # Replay (WIKI4AI-241 vrstva 2): explicitné spustenie prehrania fronty po
    # obnovení servera. Nikdy automaticky — zápis sa nesmie opakovať v momente,
    # ktorý agent nečaká. Metóda aj cesta replayovaného zápisu prichádzajú z
    # dát fronty (riadené dátami zámerne), preto ich AST parita nedokáže
    # rozložiť — uzamknuté v KNOWN_UNRESOLVED_CALLS testu parity.
    mcp.add_tool(offline_queue_replay)

    # MCP Resources are auto-registered by FastMCP via @mcp.resource decorators above.
    # No need for explicit add_resource() calls — the decorated functions are already registered.
    return mcp


# ─── HTTP transport assembly (WIKI4AI-256) ───────────────────────────────────

HTTP_ENDPOINT_PATH = "/mcp"
"""Path of the Streamable HTTP endpoint added by WIKI4AI-256.

Why this endpoint exists, in the words of the bug it closes. The SSE transport
the server has always had mints a session id when the client opens
`GET /sse`, and that id lives only in the memory of the running process; every
later `POST /messages?session_id=<id>` is checked against it. A container
restart therefore invalidates every connected client at once, and `mcp-remote`
does not recover from that: it keeps POSTing the dead id and answers
`-32001 … Could not find session` until the whole DSH container is restarted —
which is a bigger hammer than the deploy that caused it.

Measured, not assumed: the same long-lived `mcp-remote` process against a
server that is killed and started again. Over SSE it dies with exactly the
production error. Over Streamable HTTP it answers the next request correctly.

Streamable HTTP (MCP spec 2025-03-26) in stateless mode carries the whole
exchange in one POST and mints no session, so there is nothing for a restart
to invalidate. `both` keeps `/sse` and `/messages` alive for clients that have
not moved yet, so adding this endpoint is not a breaking change.
"""


class JwtTokenMiddleware:
    """Starlette middleware that extracts the backend identity JWT from HTTP requests.

     Moved out of `main()` by WIKI4AI-256 so the SSE app and the Streamable
     HTTP app are wrapped by the same stack; its behaviour is unchanged.

     Priority order (highest to lowest), see select_jwt_token():
       1. X-Wiki4AI-JWT header — dedicated identity channel for gated
          instances where MCP_JWT_TOKEN is set: the Authorization header must
          carry the shared access credential to pass BearerAuthMiddleware, so
          the client's identity JWT travels in this header instead (WIKI4AI-61)
       2. Authorization header (Bearer <token>) — used when it carries a real
          identity JWT (open instances without an access credential)
       3. Query parameter (?token=<token>) — last-resort fallback

     The shared access credential is never forwarded as an identity. This allows
     clients to dynamically provide their own JWT tokens without requiring
     server-side configuration.

     Under Streamable HTTP this is also more correct than under SSE: the
     identity is read on the request that actually carries the tool call,
     instead of once at the moment the SSE stream was opened.
     """

    def __init__(self, app):
        self.app = app

    async def __call__(self, scope, receive, send):
        if scope["type"] == "http":
            # Extract JWT token from Authorization header (highest priority)
            auth_header = ""
            for key, value in scope.get("headers", []):
                if key == b"authorization":
                    auth_header = value.decode("utf-8")
                    break

            # Read the dedicated identity header (X-Wiki4AI-JWT) for gated
            # instances where Authorization carries the access credential.
            identity_header = None
            for key, value in scope.get("headers", []):
                if key == b"x-wiki4ai-jwt":
                    identity_header = value.decode("utf-8")
                    break

            # Select the backend identity JWT (identity header > auth header
            # > query; access-credential guard — see select_jwt_token).
            query_string = scope.get("query_string", b"").decode("utf-8")
            token_to_use = select_jwt_token(auth_header, query_string, identity_header)

            token_var = None  # Initialize for cleanup
            if token_to_use:
                token_var = jwt_token_context.set(token_to_use)

            try:
                await self.app(scope, receive, send)
            finally:
                if token_var is not None:
                    jwt_token_context.reset(token_var)
        else:
            await self.app(scope, receive, send)


def _http_middlewares() -> list:
    """ASGI middleware stack shared by every HTTP transport mode.

    Order matters: BearerAuthMiddleware gates access to the endpoint (it runs
    outermost), JwtTokenMiddleware then resolves the backend identity. The new
    `/mcp` endpoint gets the same stack on purpose — a second endpoint that
    skipped the access credential would be a hole in the instance, not a
    feature, and the compose file publishes this port to the host.
    """
    from starlette.middleware import Middleware

    return [
        Middleware(BearerAuthMiddleware),  # endpoint access control runs first (outermost)
        Middleware(JwtTokenMiddleware),    # JWT extraction for backend API calls
    ]


def build_asgi_app(mcp_server, mode: str = "sse"):
    """Build the ASGI app FastMCP serves over HTTP, for mode 'sse', 'http',
    'streamable-http' or 'both'.

    'sse'   — the transport as it always was: `/sse` + `/messages?session_id=`.
              Kept exactly as-is so existing clients are untouched.
    'http'  — Streamable HTTP at HTTP_ENDPOINT_PATH, stateless and with JSON
              responses: no session id is minted, so a server restart cannot
              strand a client (WIKI4AI-256).
    'streamable-http' — the name of this same mode from the card WIKI4AI-154
              and from the MCP spec (fastmcp's own transport literal is
              'streamable-http'). An alias of 'http', not a third app: one
              endpoint, one code path, so the two names can never drift.
    'both'  — both on one port. The routes of two independently built apps are
              merged at the root (`/sse`, `/messages`, `/mcp`) and both apps'
              lifespans are entered, because a Starlette Mount does not start
              the lifespan of what it mounts — without the combined lifespan
              the Streamable session manager never runs and every request to
              `/mcp` hangs instead of failing.

    Where the middleware goes, because this is easy to get wrong: in 'sse' and
    'http' the stack is attached to the single app. In 'both' it is attached to
    the **parent**, and the two sub-apps are built without it. Merging
    `sub_app.routes` copies the routes only — the middleware a sub-app carries
    is applied when that app is *called*, so a parent made of bare routes serves
    every endpoint unauthenticated. Measured during development: with the stack
    on the sub-apps, an unauthenticated POST to `/mcp` answered 200. The stack
    therefore sits exactly one level above every route, in every mode.
    """
    if mode == "sse":
        return mcp_server.http_app(transport="sse", middleware=_http_middlewares())

    if mode in ("http", "streamable-http"):
        # 'streamable-http' is the WIKI4AI-154 name for this exact mode; both
        # names build one app through one call, so they cannot drift apart.
        return mcp_server.http_app(
            transport="http",
            path=HTTP_ENDPOINT_PATH,
            stateless_http=True,
            json_response=True,
            middleware=_http_middlewares(),
        )

    if mode != "both":
        raise ValueError(
            f"neznámy HTTP transport režim {mode!r} — čakal som 'sse', 'http', "
            f"'streamable-http' alebo 'both'"
        )

    from contextlib import asynccontextmanager

    from starlette.applications import Starlette

    sse_app = mcp_server.http_app(transport="sse")
    http_app = mcp_server.http_app(
        transport="http",
        path=HTTP_ENDPOINT_PATH,
        stateless_http=True,
        json_response=True,
    )

    @asynccontextmanager
    async def _combined_lifespan(_parent):
        async with http_app.router.lifespan_context(http_app):
            async with sse_app.router.lifespan_context(sse_app):
                yield

    return Starlette(
        routes=list(sse_app.routes) + list(http_app.routes),
        lifespan=_combined_lifespan,
        middleware=_http_middlewares(),
    )


# ─── Main Entry Point ────────────────────────────────────────────────────────

def build_arg_parser() -> argparse.ArgumentParser:
    """The CLI parser, split out of main() so a test can assert the transport
    modes the deployment files actually pass (`--transport=both` in compose and
    in both Dockerfiles) are modes this server accepts. A typo there is a
    container that restarts forever, and CI would not see it."""
    parser = argparse.ArgumentParser(description="Wiki4AI MCP Server")
    parser.add_argument(
        "--base-url",
        default=DEFAULT_BASE_URL,
        help=f"Base URL of the Wiki4AI backend API (default: {DEFAULT_BASE_URL})",
    )
    parser.add_argument(
        "--token",
        default=None,
        help="JWT Bearer token used as backend identity for Wiki4AI API calls (in HTTP modes a client-provided Authorization header takes priority).",
    )
    parser.add_argument(
        "--transport",
        choices=["stdio", "sse", "http", "streamable-http", "both"],
        default="stdio",
        help=(
            "Transport mode: stdio (default), sse (legacy, session-bound), "
            "http (Streamable HTTP at /mcp, stateless — survives a server restart), "
            "streamable-http (the same mode under its MCP-spec name, WIKI4AI-154) "
            "or both (sse and http on one port). WIKI4AI-256."
        ),
    )
    parser.add_argument(
        "--port",
        type=int,
        default=8090,
        help="Port for the HTTP transports (default: 8090)",
    )
    return parser


def main():
    args = build_arg_parser().parse_args()
    set_base_url(args.base_url)

    # Set backend identity JWT token from the CLI argument only.
    # NOTE: MCP_JWT_TOKEN is deliberately NOT used here — it is the access
    # credential for the HTTP endpoint (validated by BearerAuthMiddleware),
    # not a backend identity token. Forwarding it to the Wiki4AI backend
    # would break every API call: the backend rejects any Bearer value that
    # is not a valid app-signed JWT with HTTP 401, even on public endpoints.
    if args.token:
        set_jwt_token(args.token)

    mcp = create_mcp_server()

    if args.transport == "stdio":
        print("Starting Wiki4AI MCP server (stdio mode)...")
        mcp.run()
        return

    print(f"Starting Wiki4AI MCP server on port {args.port} ({args.transport} mode)...")

    try:
        import asyncio

        import uvicorn

        app = build_asgi_app(create_mcp_server(), args.transport)
        config = uvicorn.Config(
            app,
            host="0.0.0.0",
            port=args.port,
            log_level="info",
        )
        asyncio.run(uvicorn.Server(config=config).serve())

    except ImportError:
        print("Warning: Starlette/uvicorn not available. Using default SSE transport.")
        mcp.run(transport="sse", host="0.0.0.0", port=args.port)
    except Exception as e:
        # WIKI4AI-256: downgrading to SSE is only ever a fallback for the mode
        # that already was SSE. Someone who asked for 'http' or 'both' and gets
        # a bare SSE server has just been handed back the transport that strands
        # clients on restart — so here the failure is loud, not survivable.
        if args.transport != "sse":
            print(f"ERROR: {args.transport} transport failed to start: {e}")
            raise
        print(f"Warning: SSE transport with JWT failed ({e}). Using default SSE transport.")
        mcp.run(transport="sse", host="0.0.0.0", port=args.port)


if __name__ == "__main__":
    main()
