"""WIKI4AI-241 vrstva 1: lokálna úschova fronty + čítanie pri nedostupnom serveri.

Testy striktne bez siete: pripájame sa na `mcp_server.urlopen` (nie na realitu)
a frontu smerujeme do `tmp_path` cez `WIKI4AI_OFFLINE_QUEUE_PATH`. Riešia presne
akceptáciu vrstvy 1:

1. zápis, ktorý sa pre zlyhanie spojenia nedostal na backend, nesmie zmiznúť —
   lands in the local JSONL queue and the agent is told so (vrátane id);
2. GET a HTTP error (4xx/5xx) sa nefrontujú — server je autorita a odpovedal;
3. rovnaký zápis pri výpadku sa nezdvojnásobí (deterministický idempotency key);
4. poradie v fronte = poradie zápisov (replay vo vrstve 2 sa naň viaže);
5. offline_queue_list je čisto lokálne čítanie — funguje bez servera;
6. pri dostupnom backendi sa správanie `_api_request` nemení vôbec (D-85).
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
    offline_queue_list,
    offline_queue_path,
    set_base_url,
    set_jwt_token,
)


@pytest.fixture(autouse=True)
def isolated_state(tmp_path):
    """Žiadny test nesiaha na ~/.wiki4ai ani na sieť."""
    set_base_url("http://backend.invalid/api")
    set_jwt_token(None)
    os.environ["WIKI4AI_OFFLINE_QUEUE_PATH"] = str(tmp_path / "offline_queue.jsonl")
    yield
    os.environ.pop("WIKI4AI_OFFLINE_QUEUE_PATH", None)


def _connection_refused(*args, **kwargs):
    raise URLError(ConnectionRefusedError("Connection refused"))


def _raw_http_error(code: int, payload: dict):
    def _raise(*args, **kwargs):
        raise HTTPError(
            url="http://backend.invalid/api/v1/x", code=code, msg="err",
            hdrs={}, fp=io.BytesIO(json.dumps(payload).encode("utf-8")),
        )
    return _raise


def _queue_entries():
    path = offline_queue_path()
    if not os.path.exists(path):
        return []
    with open(path, encoding="utf-8") as fh:
        return [json.loads(line) for line in fh if line.strip()]


# ─── 1: zápis pri výpadku sa uloží a agent sa to dozvie ──────────────────────

def test_write_on_connection_failure_is_queued():
    with patch("mcp_server.urlopen", side_effect=_connection_refused):
        with pytest.raises(MCPToolError) as exc:
            _api_request("POST", "/v1/work-items/6/comments",
                         {"kind": "decision", "payload": {"what": "x"}})
    assert "offline queue" in exc.value.message
    assert "do NOT resend" in exc.value.message
    entries = _queue_entries()
    assert len(entries) == 1
    entry = entries[0]
    assert entry["method"] == "POST"
    assert entry["path"] == "/v1/work-items/6/comments"
    assert entry["body"] == {"kind": "decision", "payload": {"what": "x"}}
    assert entry["status"] == "pending"
    assert entry["queuedAtUtc"].endswith("Z")
    assert entry["id"] in exc.value.message


def test_put_and_delete_are_queued_too():
    for method in ("PUT", "DELETE"):
        with patch("mcp_server.urlopen", side_effect=_connection_refused):
            with pytest.raises(MCPToolError):
                _api_request(method, "/v1/work-items/9", {"status": "done"})
    assert [e["method"] for e in _queue_entries()] == ["PUT", "DELETE"]


# ─── 2: GET a HTTP error sa nefrontujú ────────────────────────────────────────

def test_get_on_connection_failure_is_not_queued():
    with patch("mcp_server.urlopen", side_effect=_connection_refused):
        with pytest.raises(MCPToolError) as exc:
            _api_request("GET", "/v1/work-items")
    assert exc.value.message.startswith("Connection failed")
    assert _queue_entries() == []


def test_http_error_is_not_queued():
    """5xx znamená, že request dospel k backendu — výsledok je neznámy a
    opakovanie by mohlo zdvojnásobiť už aplikovaný zápis."""
    with patch("mcp_server.urlopen", side_effect=_raw_http_error(500, {"error": "boom"})):
        with pytest.raises(MCPToolError) as exc:
            _api_request("POST", "/v1/work-items", {"title": "x"})
    assert exc.value.status_code == 500
    assert _queue_entries() == []


# ─── 3: deduplikácia cez deterministický idempotency key ─────────────────────

def test_same_write_retried_during_outage_is_not_duplicated():
    body = {"kind": "status", "payload": {"note": "still here"}}
    ids = []
    for _ in range(3):
        with patch("mcp_server.urlopen", side_effect=_connection_refused):
            with pytest.raises(MCPToolError) as exc:
                _api_request("POST", "/v1/work-items/6/comments", body)
        ids.append(exc.value.message.split("id=")[1].split(")")[0])
    entries = _queue_entries()
    assert len(entries) == 1
    assert set(ids) == {entries[0]["id"]}


def test_different_bodies_are_separate_entries():
    with patch("mcp_server.urlopen", side_effect=_connection_refused):
        for note in ("a", "b"):
            with pytest.raises(MCPToolError):
                _api_request("POST", "/v1/work-items/6/comments",
                             {"kind": "note", "payload": {"note": note}})
    entries = _queue_entries()
    assert len(entries) == 2
    assert entries[0]["id"] != entries[1]["id"]


# ─── 4: poradie = poradie zápisov ────────────────────────────────────────────

def test_queue_preserves_original_order():
    with patch("mcp_server.urlopen", side_effect=_connection_refused):
        for i in range(1, 4):
            with pytest.raises(MCPToolError):
                _api_request("POST", f"/v1/work-items/{i}/claim")
    assert [e["path"] for e in _queue_entries()] == [
        "/v1/work-items/1/claim", "/v1/work-items/2/claim", "/v1/work-items/3/claim"]


# ─── 5: offline_queue_list číta lokálne, bez servera ─────────────────────────

def test_offline_queue_list_without_server_or_file():
    result = offline_queue_list()  # žiadny mock urlopen: keby volal sieť, test zlyhá
    assert result["count"] == 0
    assert result["entries"] == []
    assert result["queuePath"] == offline_queue_path()


def test_offline_queue_list_returns_entries_in_order():
    with patch("mcp_server.urlopen", side_effect=_connection_refused):
        for i in (1, 2):
            with pytest.raises(MCPToolError):
                _api_request("PUT", f"/v1/work-items/{i}", {"status": "review"})
    result = offline_queue_list()
    assert result["count"] == 2
    assert [e["path"] for e in result["entries"]] == [
        "/v1/work-items/1", "/v1/work-items/2"]


def test_corrupted_line_is_skipped_not_fatal():
    with patch("mcp_server.urlopen", side_effect=_connection_refused):
        with pytest.raises(MCPToolError):
            _api_request("POST", "/v1/work-items/1/claim")
    with open(offline_queue_path(), "a", encoding="utf-8") as fh:
        fh.write('{"half-written\n')
    result = offline_queue_list()
    assert result["count"] == 1
    assert result["entries"][0]["path"] == "/v1/work-items/1/claim"


# ─── 6: pri dostupnom serveri sa správanie nemení (D-85) ─────────────────────

def test_successful_write_does_not_touch_the_queue():
    payload = json.dumps({"id": 6, "status": "claimed"}).encode("utf-8")

    class _Resp(io.BytesIO):
        def __enter__(self):
            return self

        def __exit__(self, *exc):
            return False

    with patch("mcp_server.urlopen", return_value=_Resp(payload)):
        result = _api_request("POST", "/v1/work-items/6/claim")
    assert result["id"] == 6
    assert not os.path.exists(offline_queue_path())


# ─── hrany: rozbitný queue súbor nesmie maskovať pôvodnú chybu ───────────────

def test_unwritable_queue_falls_back_to_connection_error(tmp_path):
    blocker = tmp_path / "blocker"
    blocker.write_text("not a directory")
    os.environ["WIKI4AI_OFFLINE_QUEUE_PATH"] = str(blocker / "queue.jsonl")
    with patch("mcp_server.urlopen", side_effect=_connection_refused):
        with pytest.raises(MCPToolError) as exc:
            _api_request("POST", "/v1/work-items/6/claim")
    assert exc.value.message.startswith("Connection failed")


# ─── registrácia nástroja (D-85: iba pribúda) ────────────────────────────────

def test_offline_queue_tool_registered():
    """Rovnaká AST kontrola ako parity test: add_tool(offline_queue_list) musí
    byť v create_mcp_server — iný nástroj, iný FastMCP, tá istá istota."""
    import ast
    import inspect

    tree = ast.parse(inspect.getsource(mcp_server.create_mcp_server))
    registered = [
        node.args[0].id
        for node in ast.walk(tree)
        if isinstance(node, ast.Call) and isinstance(node.func, ast.Attribute)
        and node.func.attr == "add_tool" and node.args
        and isinstance(node.args[0], ast.Name)
    ]
    assert "offline_queue_list" in registered
