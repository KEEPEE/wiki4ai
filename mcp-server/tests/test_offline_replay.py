"""WIKI4AI-241 vrstva 2: explicitný replay offline fronty po obnovení servera.

Testy striktne bez siete: `mcp_server.urlopen` je patchnutý, fronta smerovaná
do `tmp_path`. Povinné pokrytie akceptácií vrstvy 2:

1. replay drží PORADIE (append order fronty);
2. Idempotency-Key odovzdaný backendu a rovnaký zápis sa aplikuje RAZ
   (dedup z vrstvy 1 + jeden pending entry);
3. 409 → status "conflict", nahlásený agentovi, replay STOP a druhý replay
   entry znova nepošle (žiadne donekonečné opakovanie);
4. výpadok uprostred replayu nenechá frontu v polovici — aplikovaná prefixová
   časť uložená, zvyšok pending, žiadna entry stratená;
5. GET sa nikdy nefrontuje (regresia brány z vrstvy 1);
6. replay je EXPLICITNÝ — žiadne bežné volanie frontu nespustí;
7. pred-replay kontrola duplicity: neistý výpadok + nedetekovateľná duplicita
   → "needs_review" (neposlať), komentár už existujúci → "already-applied";
8. obnova lease ide pred replayom, 409 lease sa len nahlási (cudzí lease sa
   neobnovuje nasilu).
"""

import io
import json
import os
import sys
from unittest.mock import patch
from urllib.error import HTTPError, URLError

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..'))

import mcp_server
from mcp_server import (
    MCPToolError,
    _api_request,
    offline_queue_path,
    offline_queue_replay,
    set_base_url,
    set_jwt_token,
)

BASE = "http://backend.invalid/api"


@pytest.fixture(autouse=True)
def isolated_state(tmp_path):
    """Žiadny test nesiaha na ~/.wiki4ai ani na sieť."""
    set_base_url(BASE)
    set_jwt_token(None)
    os.environ["WIKI4AI_OFFLINE_QUEUE_PATH"] = str(tmp_path / "offline_queue.jsonl")
    yield
    os.environ.pop("WIKI4AI_OFFLINE_QUEUE_PATH", None)


class _FakeResp:
    def __init__(self, payload):
        self._payload = json.dumps(payload).encode("utf-8")

    def read(self):
        return self._payload

    def __enter__(self):
        return self

    def __exit__(self, *args):
        return False


def _refused(*args, **kwargs):
    raise URLError(ConnectionRefusedError("Connection refused"))


def _timed_out(*args, **kwargs):
    # zlyhanie, ktoré mohlo nastať AŽ PO doručení requestu — backend
    # mohol zápis aplikovať a odpoveď sa stratila
    raise URLError(TimeoutError("The read operation timed out"))


def _ok(recorder=None, payload=None):
    def _call(req, *args, **kwargs):
        if recorder is not None:
            recorder.append((req.get_method(), req.full_url,
                             {k.lower(): v for k, v in req.header_items()}))
        return _FakeResp(payload if payload is not None else {"ok": True})
    return _call


def _http_error(code: int, recorder=None):
    def _call(req, *args, **kwargs):
        if recorder is not None:
            recorder.append((req.get_method(), req.full_url, {}))
        raise HTTPError(url=req.full_url, code=code, msg="err", hdrs={},
                        fp=io.BytesIO(json.dumps({"message": "err"}).encode()))
    return _call


def _enqueue(path, body, method="POST", fail=_refused):
    """Zápis, ktorý pri výpadku zlyhá a fronta ho uschová (vrstva 1)."""
    with patch("mcp_server.urlopen", side_effect=fail):
        with pytest.raises(MCPToolError):
            _api_request(method, path, body)


def _queue_entries():
    path = offline_queue_path()
    if not os.path.exists(path):
        return []
    with open(path, encoding="utf-8") as fh:
        return [json.loads(line) for line in fh if line.strip()]


# ─── 1: poradie ───────────────────────────────────────────────────────────────

def test_replay_preserves_order():
    _enqueue("/v1/work-items/6/comments", {"kind": "note", "body": "a"})
    _enqueue("/v1/projects", {"name": "B"})
    _enqueue("/v1/work-items/6/comments", {"kind": "decision", "body": "d"})
    rec = []
    with patch("mcp_server.urlopen", side_effect=_ok(rec)):
        out = offline_queue_replay()
    sent = [(m, u[len(BASE):]) for m, u, _ in rec]
    queued = [(e["method"], e["path"]) for e in _queue_entries()]
    assert sent == queued, "replay musí ísť v append poradí fronty"
    assert out["stopped"] is None
    assert out["pendingRemaining"] == 0
    assert all(e["status"] == "replayed" for e in _queue_entries())


# ─── 2: idempotency key + aplikácia raz ───────────────────────────────────────

def test_idempotency_key_sent_and_same_write_applied_once():
    _enqueue("/v1/work-items/6/comments", {"kind": "note", "body": "x"})
    # rovnaký zápis počas výpadku sa nezdvojnásobí (dedup, vrstva 1)
    with patch("mcp_server.urlopen", side_effect=_refused):
        with pytest.raises(MCPToolError):
            _api_request("POST", "/v1/work-items/6/comments",
                         {"kind": "note", "body": "x"})
    assert len(_queue_entries()) == 1
    rec = []
    with patch("mcp_server.urlopen", side_effect=_ok(rec)):
        offline_queue_replay()
    assert len(rec) == 1, "jeden logický zápis sa musí aplikovať práve raz"
    entry_id = _queue_entries()[0]["id"]
    assert rec[0][2].get("idempotency-key") == entry_id


# ─── 3: 409 konflikt — nahlásiť, stop, donekonečna neopakovat ─────────────────

def test_409_reported_stops_and_is_never_retried():
    _enqueue("/v1/work-items/7", {"status": "done"}, method="PUT")
    _enqueue("/v1/work-items/8", {"status": "ready"}, method="PUT")
    with patch("mcp_server.urlopen", side_effect=_http_error(409)):
        out = offline_queue_replay()
    entries = _queue_entries()
    assert out["stopped"]["status"] == "conflict"
    assert out["stopped"]["id"] == entries[0]["id"]
    assert "hint" in out["stopped"]
    assert entries[0]["status"] == "conflict"
    assert entries[1]["status"] == "pending", "po konflikte sa v poradí nepokračuje"
    # druhý replay: conflict entry sa znova neposiela (žiadny donekonečný retry)
    rec = []
    with patch("mcp_server.urlopen", side_effect=_ok(rec)):
        out2 = offline_queue_replay()
    assert all("/work-items/7" not in u for _, u, _ in rec)
    assert any("/work-items/8" in u for _, u, _ in rec)
    assert out2["stopped"] is None and out2["pendingRemaining"] == 0


def test_resolve_ids_marks_conflict_resolved():
    _enqueue("/v1/work-items/7", {"status": "done"}, method="PUT")
    with patch("mcp_server.urlopen", side_effect=_http_error(409)):
        offline_queue_replay()
    conflict_id = _queue_entries()[0]["id"]
    out = offline_queue_replay(resolve_ids=[conflict_id])
    assert out["resolved"] == [conflict_id]
    assert _queue_entries()[0]["status"] == "resolved"


# ─── 4: výpadok uprostred replayu — žiadna strata entry ───────────────────────

def test_outage_mid_replay_keeps_every_entry():
    _enqueue("/v1/a", {"n": 1})
    _enqueue("/v1/b", {"n": 2})
    _enqueue("/v1/c", {"n": 3})
    calls = []

    def _flaky(req, *args, **kwargs):
        calls.append(req.full_url)
        if len(calls) == 2:
            raise URLError(ConnectionRefusedError("Connection refused"))
        return _FakeResp({"ok": True})

    with patch("mcp_server.urlopen", side_effect=_flaky):
        out = offline_queue_replay()
    entries = _queue_entries()
    assert len(entries) == 3, "žiadna entry nesmie zmiznúť ani sa zdvojnásobiť"
    assert [e["status"] for e in entries] == ["replayed", "pending", "pending"]
    assert out["stopped"]["stage"] == "replay"
    assert out["stopped"]["status"] == "pending"
    assert out["pendingRemaining"] == 2
    # aplikovaný prefix je uložený: ďalší replay pošle už len b, c
    rec = []
    with patch("mcp_server.urlopen", side_effect=_ok(rec)):
        offline_queue_replay()
    assert [u[len(BASE):] for _, u, _ in rec] == ["/v1/b", "/v1/c"]


# ─── 5: GET sa nikdy nefrontuje ───────────────────────────────────────────────

def test_get_never_queued():
    with patch("mcp_server.urlopen", side_effect=_refused):
        with pytest.raises(MCPToolError):
            _api_request("GET", "/v1/work-items")
    assert _queue_entries() == []


# ─── 6: replay je explicitný, nie automatický ─────────────────────────────────

def test_replay_is_never_automatic():
    _enqueue("/v1/work-items/6/comments", {"kind": "note", "body": "x"})
    rec = []
    with patch("mcp_server.urlopen", side_effect=_ok(rec)):
        # bežné volania pri dostupnom serveri frontu nesmú spustiť
        _api_request("GET", "/v1/work-items")
        _api_request("POST", "/v1/actors/1/inbox/mark-seen", {})
    assert len(rec) == 2, "žiadne replay volanie nebolo spustené samo"
    assert _queue_entries()[0]["status"] == "pending", "entry čaká na explicitný replay"


# ─── 7: pred-replay kontrola duplicity ────────────────────────────────────────

def test_ambiguous_outage_undetectable_post_becomes_needs_review():
    # POST vytvárajúci zdroj + timeout: backend mohol zdroj vytvoriť a
    # odpoveď sa stratila → duplicitu bezpečne nezistíme, nesmíme poslať
    _enqueue("/v1/projects", {"name": "smoke-dup-risk"}, fail=_timed_out)
    rec = []
    with patch("mcp_server.urlopen", side_effect=_ok(rec)):
        out = offline_queue_replay()
    assert rec == [], "needs_review entry sa nesmie odoslať"
    assert out["skipped"][0]["reason"] == "needs_review"
    assert _queue_entries()[0]["status"] == "needs_review"
    # druhý replay ju znova nepošle (nie je pending)
    rec2 = []
    with patch("mcp_server.urlopen", side_effect=_ok(rec2)):
        offline_queue_replay()
    assert rec2 == []


def test_comment_probe_detects_already_applied_write():
    _enqueue("/v1/work-items/6/comments",
             {"kind": "note", "body": "hello", "payload": {"k": "v"}},
             fail=_timed_out)
    page = {"content": [{"id": 1, "kind": "note", "body": "hello",
                         "payload": {"k": "v"}}], "totalPages": 1}
    rec = []
    with patch("mcp_server.urlopen", side_effect=_ok(rec, payload=page)):
        out = offline_queue_replay()
    methods = [m for m, _, _ in rec]
    assert methods == ["GET"], "existujúci komentár sa nesmie poslať znova"
    assert out["skipped"][0]["reason"] == "already-applied"
    assert _queue_entries()[0]["status"] == "already-applied"


def test_comment_probe_allows_replay_when_absent():
    _enqueue("/v1/work-items/6/comments",
             {"kind": "note", "body": "hello", "payload": {"k": "v"}},
             fail=_timed_out)
    page = {"content": [{"id": 1, "kind": "status", "body": "other",
                         "payload": {}}], "totalPages": 1}
    rec = []
    with patch("mcp_server.urlopen", side_effect=_ok(rec, payload=page)):
        out = offline_queue_replay()
    assert [m for m, _, _ in rec] == ["GET", "POST"]
    assert _queue_entries()[0]["status"] == "replayed"


# ─── 8: obnova lease ako prvý krok ────────────────────────────────────────────

def test_lease_renewed_before_replay_and_claim_ids_auto_detected():
    _enqueue("/v1/work-items/9/claim", None)
    rec = []
    with patch("mcp_server.urlopen", side_effect=_ok(rec)):
        out = offline_queue_replay(renew_lease_for=[6])
    urls = [u[len(BASE):] for _, u, _ in rec]
    assert urls == ["/v1/work-items/6/lease", "/v1/work-items/9/lease",
                    "/v1/work-items/9/claim"], \
        "lease (explicitné id + id claimu z fronty) musí predchádzať replay"
    assert {r["workItemId"] for r in out["renewed"]} == {6, 9}
    assert all(r["result"] == "renewed" for r in out["renewed"])


def test_lease_409_reported_not_forced():
    def _not_held(req, *args, **kwargs):
        if req.full_url.endswith("/lease"):
            raise HTTPError(url=req.full_url, code=409, msg="no lease", hdrs={},
                            fp=io.BytesIO(b'{"message":"no lease"}'))
        return _FakeResp({"ok": True})

    with patch("mcp_server.urlopen", side_effect=_not_held):
        out = offline_queue_replay(renew_lease_for=[6])
    assert out["renewed"][0]["result"].startswith("not-held")
    assert out["stopped"] is None, "cudzí/neexistujúci lease sa len nahlási"
