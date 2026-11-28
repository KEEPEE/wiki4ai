"""
Tests for the Wiki4AI MCP actor inbox tools (WIKI4AI-158).

What these tests are for
------------------------
The inbox has exactly one reader (inbox_poll) and one writer (inbox_mark_seen),
and the split is the point of the story:

- a GET never moves the seen-marker. That is a backend property, and the MCP
  layer must not work around it — so inbox_poll sends no body and no marker call,
  and the tests assert the method and the path.
- limit outside 1..50 is refused by the MCP layer BEFORE any request is sent
  (_api_request called zero times, asserted on the mock, never on real HTTP).
- an empty cursor is the first page, not an error.

WIKI4AI-245 adds two things to that contract and both are additive:

- inbox_mark_seen accepts `before` — an ISO 8601 instant or an inbox cursor — and the
  MCP layer forwards it verbatim without judging its format. Which of `eventId` and
  `before` wins is the SERVER's rule (eventId), so the tests assert that the MCP layer
  sends both and decides neither.
- inbox_poll may answer with 'expiredCount' / 'supersededCount'. They must pass through
  untouched, and must NOT be invented as null when the backend said nothing — the REST
  side pins the same thing (WorkItemCommentRetractIntegrationTest#inboxResponseShapeIsUnchanged).

Every test mocks the HTTP layer: mcp_server._api_request, or mcp_server.urlopen where
the point is the request that actually goes out. No test opens a socket.
"""

import asyncio
import inspect
import json
import os
import re
import sys
from unittest.mock import patch

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..'))

import mcp_server
from mcp_server import (
    MCPToolError,
    create_mcp_server,
    inbox_mark_seen,
    inbox_poll,
    set_base_url,
    set_jwt_token,
)


NEW_TOOLS = ["inbox_poll", "inbox_mark_seen"]


# ─── Fixtures ────────────────────────────────────────────────────────────────

@pytest.fixture(autouse=True)
def reset_connection_state():
    set_base_url("http://localhost:8080/api")
    set_jwt_token(None)
    yield


@pytest.fixture
def api():
    """Patch _api_request so no test can reach a real server."""
    with patch("mcp_server._api_request") as mock:
        yield mock


def _backend_error(code: int, message: str) -> MCPToolError:
    return MCPToolError(f"API Error {code}: {message}", status_code=code,
                        details={"status": code, "message": message})


SAMPLE_INBOX = {
    "items": [
        {"stream": "assigned", "id": 4, "workItemId": 11, "kind": None,
         "title": "MCP work item tools", "body": None, "payload": None,
         "createdAt": "2026-10-10T12:00:00"},
        {"stream": "mentions", "id": 9, "workItemId": 12, "kind": "handoff",
         "title": None, "body": "please continue", "payload": {"to_handle": "ci-runner"},
         "createdAt": "2026-10-10T12:05:00"},
    ],
    "nextCursor": "eyJhc3NpZ25lZCI6NCwibWVudGlvbnMiOjl9",
    "limit": 50,
    "totalElements": 2,
}

# WIKI4AI-245: the same page, but one that left rows out and therefore says so.
INBOX_PAGE_WITH_COUNTERS = {**SAMPLE_INBOX, "expiredCount": 1, "supersededCount": 3}

INBOX_KEYS = {"items", "nextCursor", "limit", "totalElements"}


def _fake_urlopen(response_body: bytes, captured: dict):
    """Stand in for urllib.request.urlopen: record the Request, answer without a socket.

    Used where the point is the request that actually leaves this process — the body as
    serialized for the wire — not only the dict the tool handed to _api_request.
    """
    class _Response:
        def read(self) -> bytes:
            return response_body

        def __enter__(self):
            return self

        def __exit__(self, *exc):
            return False

    def fake_urlopen(req, timeout=None):
        captured["method"] = req.get_method()
        captured["url"] = req.full_url
        captured["body"] = req.data
        return _Response()

    return fake_urlopen


def _body_sent(call) -> object:
    """The body a call handed _api_request, or None when it sent no body at all."""
    return call.args[2] if len(call.args) > 2 else None


# ─── inbox_poll: the read path ───────────────────────────────────────────────

def test_inbox_poll_first_page_without_cursor(api):
    """An empty cursor is the first page and must not be an error."""
    api.return_value = SAMPLE_INBOX

    result = inbox_poll(7)

    method, path = api.call_args.args
    assert method == "GET"
    assert path == "/v1/actors/7/inbox?limit=50"
    assert "cursor" not in path
    assert result["totalElements"] == 2


def test_inbox_poll_empty_string_cursor_is_first_page(api):
    api.return_value = SAMPLE_INBOX

    inbox_poll(7, cursor="")

    path = api.call_args.args[1]
    assert "cursor" not in path


def test_inbox_poll_returns_next_cursor_unchanged(api):
    api.return_value = SAMPLE_INBOX

    result = inbox_poll(7)

    assert result["nextCursor"] == SAMPLE_INBOX["nextCursor"]


def test_inbox_poll_sends_the_cursor_it_was_given(api):
    """The cursor is opaque: the tool stores and returns it, it never builds one."""
    api.return_value = SAMPLE_INBOX
    cursor = SAMPLE_INBOX["nextCursor"]

    inbox_poll(7, cursor=cursor, limit=10)

    path = api.call_args.args[1]
    assert "limit=10" in path
    # The cursor is URL-encoded on the way out and must decode back to the same string.
    from urllib.parse import unquote
    assert unquote(path.split("cursor=")[1].split("&")[0]) == cursor


def test_inbox_poll_is_a_get_with_no_body(api):
    """A GET never advances the marker: no body, no POST, no mark-seen call."""
    api.return_value = SAMPLE_INBOX

    inbox_poll(7)

    assert api.call_args.args[0] == "GET"
    assert len(api.call_args.args) == 2  # method + path, no body
    assert api.call_args.kwargs == {}


@pytest.mark.parametrize("bad_limit", [0, -1, 51, 1000])
def test_inbox_poll_rejects_limit_outside_range_with_zero_http_calls(api, bad_limit):
    with pytest.raises(MCPToolError) as exc:
        inbox_poll(7, limit=bad_limit)

    assert "limit" in exc.value.message
    assert "1" in exc.value.message and "50" in exc.value.message
    assert api.call_count == 0


def test_inbox_poll_rejects_non_integer_limit_with_zero_http_calls(api):
    with pytest.raises(MCPToolError) as exc:
        inbox_poll(7, limit="many")

    assert "limit" in exc.value.message
    assert api.call_count == 0


def test_inbox_poll_accepts_the_whole_valid_range(api):
    api.return_value = SAMPLE_INBOX

    for limit in (1, 25, 50):
        inbox_poll(7, limit=limit)

    assert api.call_count == 3


def test_inbox_poll_rejects_bad_actor_id_before_any_request(api):
    with pytest.raises(MCPToolError) as exc:
        inbox_poll(0)

    assert "actor_id" in exc.value.message
    assert api.call_count == 0


def test_inbox_poll_propagates_400_from_backend(api):
    api.side_effect = _backend_error(400, "Invalid value for parameter 'limit'")

    with pytest.raises(MCPToolError) as exc:
        inbox_poll(7, limit="42")  # numeric string passes the MCP check, backend rejects it

    # '42' is a valid integer for the MCP layer; the backend's 400 is preserved.
    assert exc.value.status_code == 400


def test_inbox_poll_propagates_403_foreign_inbox(api):
    api.side_effect = _backend_error(403, "You can only read the inbox of your own actor")

    with pytest.raises(MCPToolError) as exc:
        inbox_poll(7)

    assert exc.value.status_code == 403
    # A role problem is not a credential problem: no agent-token lecture.
    assert "w4a_" not in exc.value.message


def test_inbox_poll_403_without_actor_names_the_fix(api):
    """The real backend text for a legacy credential, wrapped with the credential hint."""
    api.side_effect = _backend_error(
        403,
        "An inbox belongs to an actor, and this credential names no actor; read it with a "
        "token bound to the actor",
    )

    with pytest.raises(MCPToolError) as exc:
        inbox_poll(7)

    message = exc.value.message
    assert exc.value.status_code == 403
    assert "actor" in message.lower()
    assert "w4a_" in message
    assert "Backend said:" in message


def test_inbox_poll_propagates_404_unknown_actor(api):
    api.side_effect = _backend_error(404, "Actor not found with id: 999")

    with pytest.raises(MCPToolError) as exc:
        inbox_poll(999)

    assert exc.value.status_code == 404
    assert "999" in exc.value.message


# ─── inbox_poll: the WIKI4AI-245 counters ────────────────────────────────────

def test_inbox_poll_passes_through_the_counters_the_backend_returned(api):
    """A page that skipped rows says so, and the MCP layer must not lose that."""
    api.return_value = INBOX_PAGE_WITH_COUNTERS

    result = inbox_poll(7)

    assert result["expiredCount"] == 1
    assert result["supersededCount"] == 3
    # Pass-through, not reconstruction: the rest of the page is untouched too.
    assert result["items"] == SAMPLE_INBOX["items"]
    assert result["nextCursor"] == SAMPLE_INBOX["nextCursor"]


def test_inbox_poll_adds_no_counter_keys_when_the_backend_returned_none(api):
    """The MCP mirror of the REST-side key-set assertion.

    WorkItemCommentRetractIntegrationTest#inboxResponseShapeIsUnchanged pins that a page
    which skipped nothing has exactly four keys. A tool that added
    'expiredCount': None would keep the key set growing on every page and teach agents
    that a null means 'nothing was skipped' — the backend says the same thing by
    leaving the key out.
    """
    api.return_value = SAMPLE_INBOX

    result = inbox_poll(7)

    assert set(result) == INBOX_KEYS
    assert "expiredCount" not in result
    assert "supersededCount" not in result


def test_inbox_poll_counters_survive_the_http_layer_and_null_is_not_added():
    """Same two claims, one level down: parsed from the backend's JSON, not from a mock dict."""
    captured = {}
    with patch("mcp_server.urlopen",
               _fake_urlopen(json.dumps(INBOX_PAGE_WITH_COUNTERS).encode("utf-8"), captured)):
        with_counters = inbox_poll(7)

    assert captured["method"] == "GET"
    assert captured["url"].endswith("/v1/actors/7/inbox?limit=50")
    assert (with_counters["expiredCount"], with_counters["supersededCount"]) == (1, 3)

    with patch("mcp_server.urlopen",
               _fake_urlopen(json.dumps(SAMPLE_INBOX).encode("utf-8"), captured)):
        plain = inbox_poll(7)

    assert set(plain) == INBOX_KEYS


# ─── inbox_mark_seen: the write path ─────────────────────────────────────────

def test_inbox_mark_seen_without_event_id_marks_everything(api):
    api.return_value = {}

    result = inbox_mark_seen(7)

    method, path, *rest = api.call_args.args
    assert method == "POST"
    assert path == "/v1/actors/7/inbox/mark-seen"
    # No eventId requested: the body is omitted, which the backend reads as "all of it".
    assert not rest or rest[0] is None
    assert result == {}


def test_inbox_mark_seen_sends_event_id(api):
    api.return_value = {}

    inbox_mark_seen(7, event_id=123)

    assert api.call_args.args[2] == {"eventId": 123}


def test_inbox_mark_seen_is_idempotent_call(api):
    """The backend answers 204 twice; the tool returns {} twice and does not invent an error."""
    api.return_value = {}

    assert inbox_mark_seen(7) == {}
    assert inbox_mark_seen(7) == {}
    assert api.call_count == 2


def test_inbox_mark_seen_rejects_non_numeric_event_id_with_zero_http_calls(api):
    with pytest.raises(MCPToolError) as exc:
        inbox_mark_seen(7, event_id="latest")

    assert "event_id" in exc.value.message
    assert api.call_count == 0


def test_inbox_mark_seen_rejects_negative_event_id_with_zero_http_calls(api):
    with pytest.raises(MCPToolError) as exc:
        inbox_mark_seen(7, event_id=-5)

    assert "event_id" in exc.value.message
    assert api.call_count == 0


def test_inbox_mark_seen_propagates_404_unknown_actor(api):
    api.side_effect = _backend_error(404, "Actor not found with id: 999")

    with pytest.raises(MCPToolError) as exc:
        inbox_mark_seen(999)

    assert exc.value.status_code == 404


def test_inbox_mark_seen_propagates_403_foreign_inbox(api):
    api.side_effect = _backend_error(403, "You can only mark the inbox of the actor you are acting as")

    with pytest.raises(MCPToolError) as exc:
        inbox_mark_seen(7)

    assert exc.value.status_code == 403
    assert "w4a_" not in exc.value.message


def test_inbox_mark_seen_403_without_actor_names_the_fix(api):
    api.side_effect = _backend_error(
        403, "An inbox belongs to an actor, and this credential names no actor")

    with pytest.raises(MCPToolError) as exc:
        inbox_mark_seen(7)

    message = exc.value.message
    assert exc.value.status_code == 403
    assert "actor" in message.lower()
    assert "w4a_" in message


def test_inbox_mark_seen_never_reads_the_inbox(api):
    """The write half must not smuggle a read in: only the mark-seen path is called."""
    api.return_value = {}

    inbox_mark_seen(7, event_id=3)

    assert api.call_count == 1
    assert api.call_args.args[1].endswith("/inbox/mark-seen")
    assert "/inbox?" not in api.call_args.args[1]


# ─── inbox_mark_seen: the WIKI4AI-245 'before' ───────────────────────────────

def test_inbox_mark_seen_sends_before_in_the_body(api):
    """An ISO instant reaches the request body as {'before': ...}."""
    api.return_value = {}

    inbox_mark_seen(7, before="2026-10-10T12:00:00Z")

    method, path, body = api.call_args.args
    assert method == "POST"
    assert path == "/v1/actors/7/inbox/mark-seen"
    assert body == {"before": "2026-10-10T12:00:00Z"}


def test_inbox_mark_seen_forwards_an_inbox_cursor_as_before(api):
    """The cursor inbox_poll returned is the other accepted shape, sent back verbatim."""
    api.return_value = {}
    cursor = SAMPLE_INBOX["nextCursor"]

    inbox_mark_seen(7, before=cursor)

    assert api.call_args.args[2] == {"before": cursor}


def test_inbox_mark_seen_before_reaches_the_serialized_request_body():
    """Not just the dict the tool built — the bytes that go on the wire."""
    captured = {}
    cursor = SAMPLE_INBOX["nextCursor"]

    with patch("mcp_server.urlopen", _fake_urlopen(b"", captured)):
        result = inbox_mark_seen(7, before=cursor)

    assert result == {}
    assert captured["method"] == "POST"
    assert captured["url"].endswith("/v1/actors/7/inbox/mark-seen")
    assert json.loads(captured["body"]) == {"before": cursor}


def test_inbox_mark_seen_sends_both_fields_and_decides_neither(api):
    """Precedence is the server's rule. The MCP layer forwards both and picks no winner.

    A tool that dropped 'before' when 'event_id' was present would look equivalent on the
    happy path and would be lying about what the caller sent — and a tool that dropped
    'event_id' would silently change the marker of every existing caller.
    """
    api.return_value = {}

    inbox_mark_seen(7, event_id=123, before="2026-10-10T12:00:00Z")

    assert api.call_count == 1
    assert api.call_args.args[2] == {"eventId": 123, "before": "2026-10-10T12:00:00Z"}


def test_inbox_mark_seen_does_not_judge_the_format_of_before(api):
    """Thin layer: a value that is neither an instant nor a cursor still reaches the server."""
    api.side_effect = _backend_error(
        400, "Field 'before' must be an ISO 8601 timestamp or an inbox cursor returned by "
             "inbox_poll; got 'yesterday'")

    with pytest.raises(MCPToolError) as exc:
        inbox_mark_seen(7, before="yesterday")

    assert api.call_count == 1
    assert exc.value.status_code == 400
    assert "before" in exc.value.message


def test_inbox_mark_seen_event_id_behaviour_is_unchanged_by_before(api):
    """Additive only: every call shape that worked before still produces the same body."""
    api.return_value = {}

    inbox_mark_seen(7)
    assert _body_sent(api.call_args) is None

    inbox_mark_seen(7, 123)  # positional: 'before' did not steal the second slot
    assert _body_sent(api.call_args) == {"eventId": 123}

    inbox_mark_seen(7, event_id=123)
    assert _body_sent(api.call_args) == {"eventId": 123}

    assert api.call_count == 3


def test_inbox_mark_seen_signature_keeps_event_id_first():
    """The MCP surface is a contract (D-85/3): a new parameter is appended and optional."""
    params = list(inspect.signature(inbox_mark_seen).parameters.values())

    assert [p.name for p in params] == ["actor_id", "event_id", "before"]
    assert all(p.default is None for p in params[1:])


def test_inbox_mark_seen_exposes_before_as_an_optional_string_in_its_schema():
    """What an agent actually reads is the tool schema, not the Python signature."""
    server = create_mcp_server()
    tools = {tool.name: tool for tool in asyncio.run(server.list_tools())}
    schema = tools["inbox_mark_seen"].parameters

    assert "before" in schema["properties"]
    assert {"type": "string"} in schema["properties"]["before"]["anyOf"]
    assert schema["properties"]["before"]["default"] is None
    assert schema.get("required") == ["actor_id"]


# ─── Registration and docstrings ─────────────────────────────────────────────

def test_inbox_tools_are_registered_in_tools_list():
    server = create_mcp_server()
    names = {tool.name for tool in asyncio.run(server.list_tools())}

    for name in NEW_TOOLS:
        assert name in names, f"{name} is missing from the MCP tools list"


def test_inbox_tools_have_docstrings():
    for name in NEW_TOOLS:
        docstring = inspect.getdoc(getattr(mcp_server, name))
        assert docstring and docstring.strip(), f"{name} has no docstring"


@pytest.mark.parametrize("tool_name", NEW_TOOLS)
def test_inbox_tools_document_their_error_codes(tool_name):
    docstring = inspect.getdoc(getattr(mcp_server, tool_name)) or ""
    assert any(code in docstring for code in ("400", "403", "404")), (
        f"{tool_name} documents none of 400/403/404"
    )


def _backend_streams() -> set:
    """Prudy, ktore tvrdi backend — generovany popis `InboxItemDTO.stream` v snapshote.

    Snapshot `docs/openapi/coordination-api.json` je byte-shodny s vykreslenim anotaci
    (CoordinationContractSnapshotTest) a Java strana ho stavia z konstant
    `InboxItemDTO.STREAM_*` (InboxStreamTextGuardTest). Pravda ma teda jedno miesto a
    tento test sa pozerava odtial — nie z hardcodovaneho zoznamu, ktory by si niesol
    vlastnu pravdu v sebe.
    """
    snapshot = os.path.join(os.path.dirname(__file__),
                            '..', '..', 'docs', 'openapi', 'coordination-api.json')
    with open(snapshot, encoding="utf-8") as handle:
        document = json.load(handle)
    description = (document["components"]["schemas"]["InboxItemDTO"]
                   ["properties"]["stream"]["description"])
    streams = {token.strip() for token in description.split("|") if token.strip()}
    assert streams, "snapshot nevymenova ziaden prud — straz prisla o pravdu"
    return streams


def _docstring_stream_values(docstring: str) -> set:
    """Hodnoty pola 'stream', ktore vymenuvava veta v docstringi."""
    match = re.search(r"carries 'stream' with one of:\s*([a-z_,\s]+)\.", docstring)
    assert match, ("docstring inbox_poll uz neobsahuje vetu, ktora vymenuvava hodnoty "
                   "'stream' — straz ju cita zamerne, pridaj ju spat")
    return {token.strip() for token in match.group(1).split(",") if token.strip()}


NUMBER_WORDS = {
    0: "Zero", 1: "One", 2: "Two", 3: "Three", 4: "Four", 5: "Five", 6: "Six",
    7: "Seven", 8: "Eight", 9: "Nine", 10: "Ten", 11: "Eleven", 12: "Twelve",
}


def test_inbox_poll_docstring_names_every_stream_the_backend_emits():
    """WIKI4AI-230: the docstring IS the contract an agent reads.

    An MCP contract that names fewer streams than the backend emits tells an agent to
    ignore rows it is actually receiving — the failure is silent, because the extra rows
    look like noise rather than like a missing feature. And a contract that names a stream
    the backend does not emit sends the reader after something that never arrives.

    **What was wrong with this very test.** Until WIKI4AI-251 MR2 it hardcoded six stream
    names and the literal `"Six streams"`. So when the seventh stream (`window_closing`)
    was added, the test stayed green — it *demanded* the stale word. A guard that carries
    its own truth inside itself cannot catch growth, only shrinkage, and this one actively
    pinned the drift: the docstring had to keep saying six to stay green. The list and the
    count word are therefore now **derived from the snapshot**, so the only way to change
    them is to change the backend vocabulary.

    Both directions are asserted as sets: every backend stream must be named, and the
    enumeration must name nothing the backend does not emit.
    """
    docstring = inspect.getdoc(mcp_server.inbox_poll) or ""
    streams = _backend_streams()

    for stream in streams:
        assert stream in docstring, f"prud '{stream}' nie v kontrakty inbox_poll"

    listed = _docstring_stream_values(docstring)
    assert listed == streams, (
        f"docstring vymenuvava {sorted(listed)}, backend emituje {sorted(streams)}; "
        f"chýba: {sorted(streams - listed)}, navyše: {sorted(listed - streams)}")

    # Pocet slovom sa odvozuje od poctu, nie hardcoduje — presne toto miesto minule
    # zamrzlo, lebo hardcodovane 'Six streams' bolo pozadovana, nie povolená hodnota.
    expected_word = NUMBER_WORDS[len(streams)]
    assert f"{expected_word} streams" in docstring, (
        f"docstring by mal povedať '{expected_word} streams' (backend má "
        f"{len(streams)}), ale hľadaný reťazec tam nie je")
    for number, word in NUMBER_WORDS.items():
        if number != len(streams):
            assert f"{word} streams" not in docstring, (
                f"doktryna tvrdí {len(streams)} prúdov, no v texte prežil starší "
                f"počet '{word} streams' — agent potom zoznamu prestane veriť")


def test_inbox_poll_docstring_explains_every_stream_not_just_lists_it():
    """Kazdy prud sa v proze aspon raz vysvetli, nie je len vycteny.

    Vymenovany zoznam agentovi nepovie, co s tym ktorym prudom ma robit. Prave takto
    zmizol vyznam `released` — proza ho opisovala, ale jeho meno vôbec nevyslovila,
    a tento test to chytil.
    """
    docstring = inspect.getdoc(mcp_server.inbox_poll) or ""

    for stream in _backend_streams():
        assert docstring.count(stream) >= 2, (
            f"prud {stream!r} sa v docstringi len vymenúva — kto preskočí zoznam, "
            f"o ňom sa nedozvie nič")


def test_inbox_poll_docstring_promises_cursor_backwards_compatibility():
    """Agent sa musí správať k starému kurzoru rovnako ako backend."""
    docstring = inspect.getdoc(mcp_server.inbox_poll) or ""

    assert "still accepted" in docstring


def test_inbox_poll_docstring_says_a_get_does_not_move_the_marker():
    """The property an agent must not have to discover by experiment."""
    docstring = inspect.getdoc(mcp_server.inbox_poll) or ""
    assert "marker" in docstring
    assert "inbox_mark_seen" in docstring


def test_inbox_mark_seen_docstring_names_before_and_the_precedence_that_applies():
    """An agent decides what to send from this docstring alone.

    Two things it must not have to discover by experiment: that 'before' exists, and
    which field wins when both are sent. A docstring that offers both without naming the
    winner leaves the agent guessing at the state of its own marker.
    """
    docstring = inspect.getdoc(mcp_server.inbox_mark_seen) or ""

    assert "before" in docstring
    assert "precedence" in docstring.lower()
    assert "ignored" in docstring
    # The layer's own limit: it forwards, it does not resolve.
    assert "verbatim" in docstring
    # And the error an invalid value produces is named by the field the agent sent.
    assert "'before'" in docstring


def test_inbox_poll_docstring_documents_the_optional_counters():
    """Keys that appear only sometimes must be documented, or they read as noise."""
    docstring = inspect.getdoc(mcp_server.inbox_poll) or ""

    for key in ("expiredCount", "supersededCount"):
        assert key in docstring, f"{key} nie v kontrakty inbox_poll"
    # Absent, not null — the difference is what keeps the key set stable (D-85).
    assert "absent" in docstring
