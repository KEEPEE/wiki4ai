"""Tests for the WIKI4AI-243 comment-safety surface of the MCP layer and the CLI.

What is under test
------------------
1. workitem_comment keeps its OLD behavior when the new parameters are absent:
   same request body, same placeholder logic, same error mapping. (Backward
   compatibility, D-85 — the existing tests in test_workitem_tools.py are the
   second half of this proof.)
2. body / body_file (new, optional): the text reaches the backend verbatim —
   backticks and all — because the shell is not in the path. A body_file that
   cannot be read is refused BEFORE any HTTP request.
3. workitem_comment_supersede (new tool): it POSTs an ordinary note comment whose
   payload carries supersedes_comment_id; it never calls any other verb.
4. wiki4ai_cli.py --body-file: the file content is POSTed byte-for-byte, the
   --supersedes flag lands in the payload, and a missing token is a usage error
   that sends nothing.

Every MCP test mocks mcp_server._api_request; every CLI test mocks urlopen.
No test opens a socket.
"""

import asyncio
import inspect
import json
import os
import sys
from io import BytesIO
from unittest.mock import patch

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..'))

import mcp_server
import wiki4ai_cli
from mcp_server import (
    MCPToolError,
    create_mcp_server,
    set_base_url,
    set_jwt_token,
    workitem_comment,
    workitem_comment_supersede,
    workitem_comment_retract,
)


@pytest.fixture(autouse=True)
def reset_connection_state():
    set_base_url("http://localhost:8080/api")
    set_jwt_token(None)
    yield


@pytest.fixture
def api():
    with patch("mcp_server._api_request") as mock:
        yield mock


INCIDENT_TEXT = "Použil `git status` a `mvn test` a pomohlo."


# ─── workitem_comment: the old path is untouched ─────────────────────────────

def test_cli_and_mcp_offer_the_same_comment_kinds():
    """WIKI4AI-230: the kinds have three homes; the two Python ones may not drift.

    The backend contract is the authority and its own Java test guards it. Here the two
    Python copies must agree: an agent offered a kind the backend rejects gets a 400 it
    had no way to avoid, and an agent NOT offered a kind the backend accepts simply
    cannot do the work. 'review' is exactly that bug — it was raised in review of !11,
    and !11 merged without it, so the guard is what was actually missing.
    """
    assert set(wiki4ai_cli.KINDS) == set(mcp_server.WORK_ITEM_COMMENT_KINDS)
    assert "review" in wiki4ai_cli.KINDS


def test_comment_without_new_params_sends_the_old_request_body(api):
    """Same verb, same path, same body shape as before WIKI4AI-243."""
    workitem_comment(54, "note", {"body": "text"})
    api.assert_called_once_with(
        "POST", "/v1/work-items/54/comments",
        {"kind": "note", "body": "text", "payload": {"body": "text"}},
    )


def test_comment_placeholder_unchanged_when_no_text_anywhere(api):
    workitem_comment(54, "status")
    verb, path, body = api.call_args.args
    assert body["body"] == "[status] comment written by the MCP tool workitem_comment"


# ─── body / body_file: the shell never sees the text ─────────────────────────

def test_body_parameter_is_posted_verbatim(api):
    workitem_comment(54, "note", None, body=INCIDENT_TEXT)
    _, _, body = api.call_args.args
    assert body["body"] == INCIDENT_TEXT  # backticks intact


def test_body_file_is_read_and_posted_verbatim(api, tmp_path):
    note = tmp_path / "note.md"
    note.write_text(INCIDENT_TEXT + "\n", encoding="utf-8")
    workitem_comment(54, "note", None, body_file=str(note))
    _, _, body = api.call_args.args
    assert body["body"] == INCIDENT_TEXT


def test_body_file_wins_over_body(api, tmp_path):
    note = tmp_path / "note.md"
    note.write_text("zo súboru `x`", encoding="utf-8")
    workitem_comment(54, "note", None, body="z argumentu", body_file=str(note))
    _, _, body = api.call_args.args
    assert body["body"] == "zo súboru `x`"


def test_unreadable_body_file_is_400_and_no_request_is_sent(api):
    with pytest.raises(MCPToolError) as err:
        workitem_comment(54, "note", None, body_file="/nonexistent/note.md")
    assert err.value.status_code == 400
    api.assert_not_called()


# ─── workitem_comment_supersede ──────────────────────────────────────────────

def test_supersede_posts_an_ordinary_note_comment_with_the_key(api):
    workitem_comment_supersede(54, 526, reason="vypadli názvy po substitúcii")
    verb, path, body = api.call_args.args
    assert verb == "POST"
    assert path == "/v1/work-items/54/comments"
    assert body["kind"] == "note"
    assert body["payload"]["supersedes_comment_id"] == 526
    assert body["payload"]["reason"] == "vypadli názvy po substitúcii"
    assert "526" in body["body"]


def test_supersede_can_take_the_corrected_text_from_a_file(api, tmp_path):
    note = tmp_path / "fixed.md"
    note.write_text("Opravený text s `git status`.", encoding="utf-8")
    workitem_comment_supersede(54, 526, body_file=str(note))
    _, _, body = api.call_args.args
    assert body["body"] == "Opravený text s `git status`."
    assert body["payload"]["supersedes_comment_id"] == 526


def test_supersede_rejects_bad_ids_before_any_request(api):
    for bad in (0, -1, "x"):
        with pytest.raises(MCPToolError):
            workitem_comment_supersede(54, bad)
    api.assert_not_called()


def test_supersede_is_registered_and_documents_its_error_codes():
    server = create_mcp_server()
    names = {tool.name for tool in asyncio.run(server.list_tools())}
    assert "workitem_comment_supersede" in names
    doc = inspect.getdoc(workitem_comment_supersede) or ""
    assert "403" in doc and "422" in doc


# ─── workitem_comment_retract (WIKI4AI-217) ──────────────────────────────────

def test_retract_posts_only_the_retract_verb_path_and_reason(api):
    """The tool touches exactly one route: POST .../comments/{id}/retract."""
    workitem_comment_retract(54, 526, reason="písané omylom")
    api.assert_called_once_with(
        "POST", "/v1/work-items/54/comments/526/retract", {"reason": "písané omylom"},
    )


def test_retract_never_calls_delete_or_put(api):
    """Audit kept: the tool has no path that could edit or erase the comment."""
    workitem_comment_retract(54, 526, reason="x")
    for call in api.call_args_list:
        assert call.args[0] == "POST"
        assert call.args[1].endswith("/retract")


def test_retract_requires_a_reason_before_any_request(api):
    for blank in (None, "", "   "):
        with pytest.raises(MCPToolError) as err:
            workitem_comment_retract(54, 526, reason=blank)
        assert err.value.status_code == 400
    api.assert_not_called()


def test_retract_rejects_bad_ids_before_any_request(api):
    for bad in (0, -1, "x"):
        with pytest.raises(MCPToolError):
            workitem_comment_retract(54, bad, reason="x")
    api.assert_not_called()


def test_retract_maps_an_actor_less_403_to_the_actor_required_guidance(api):
    def actor_less_403(verb, path, body=None):
        raise MCPToolError(
            "A comment must be attributed to an actor. Authenticate with a w4a_ API token",
            status_code=403,
        )

    api.side_effect = actor_less_403
    with pytest.raises(MCPToolError) as err:
        workitem_comment_retract(54, 526, reason="x")
    assert err.value.status_code == 403
    assert "AS AN ACTOR" in str(err.value)


def test_retract_passes_a_foreign_author_403_through_unchanged(api):
    def foreign_403(verb, path, body=None):
        raise MCPToolError(
            "Only the author of comment 526 (actor 7) or an ADMIN user may retract it",
            status_code=403,
        )

    api.side_effect = foreign_403
    with pytest.raises(MCPToolError) as err:
        workitem_comment_retract(54, 526, reason="x")
    assert err.value.status_code == 403
    assert "AS AN ACTOR" not in str(err.value)


def test_retract_is_registered_and_documents_its_error_codes():
    server = create_mcp_server()
    names = {tool.name for tool in asyncio.run(server.list_tools())}
    assert "workitem_comment_retract" in names
    doc = inspect.getdoc(workitem_comment_retract) or ""
    assert "403" in doc and "404" in doc and "400" in doc


# ─── wiki4ai_cli.py ──────────────────────────────────────────────────────────

class _FakeResponse:
    def __init__(self, payload):
        self._payload = payload

    def read(self):
        return json.dumps(self._payload).encode("utf-8")

    def __enter__(self):
        return self

    def __exit__(self, *args):
        return False


def _run_cli(monkeypatch, argv, token="w4a_secret"):
    captured = {}

    def fake_urlopen(request, timeout=None):
        captured["url"] = request.full_url
        captured["auth"] = request.get_header("Authorization")
        captured["json"] = json.loads(request.data.decode("utf-8"))
        return _FakeResponse({"id": 999})

    monkeypatch.setattr(wiki4ai_cli.urllib.request, "urlopen", fake_urlopen)
    if token:
        monkeypatch.setenv("WIKI4AI_TOKEN", token)
    else:
        monkeypatch.delenv("WIKI4AI_TOKEN", raising=False)
    code = wiki4ai_cli.main(argv)
    return code, captured


def test_cli_body_file_posts_file_bytes_verbatim(monkeypatch, tmp_path):
    note = tmp_path / "note.md"
    note.write_text(INCIDENT_TEXT, encoding="utf-8")
    code, sent = _run_cli(monkeypatch, [
        "--base-url", "http://localhost:8080/api",
        "comment", "--item", "54", "--kind", "note", "--body-file", str(note),
    ])
    assert code == 0
    assert sent["json"]["body"] == INCIDENT_TEXT  # backticks survived the CLI
    assert sent["url"] == "http://localhost:8080/api/v1/work-items/54/comments"
    assert sent["auth"] == "Bearer w4a_secret"


def test_cli_supersedes_lands_in_the_payload(monkeypatch, tmp_path):
    note = tmp_path / "fixed.md"
    note.write_text("oprava", encoding="utf-8")
    code, sent = _run_cli(monkeypatch, [
        "--base-url", "http://localhost:8080/api",
        "comment", "--item", "54", "--kind", "note", "--body-file", str(note),
        "--supersedes", "526",
    ])
    assert code == 0
    assert sent["json"]["payload"]["supersedes_comment_id"] == 526


def test_cli_merges_payload_json_with_supersedes(monkeypatch, tmp_path):
    note = tmp_path / "b.md"
    note.write_text("text", encoding="utf-8")
    code, sent = _run_cli(monkeypatch, [
        "--base-url", "http://localhost:8080/api",
        "comment", "--item", "54", "--kind", "blocker", "--body-file", str(note),
        "--supersedes", "7",
        "--payload-json", '{"blocking": "x", "needs_human": true}',
    ])
    assert code == 0
    payload = sent["json"]["payload"]
    assert payload["needs_human"] is True
    assert payload["supersedes_comment_id"] == 7


def test_cli_without_token_exits_2_and_sends_nothing(monkeypatch):
    def fail_urlopen(*args, **kwargs):
        raise AssertionError("no request may be sent without a token")

    monkeypatch.setattr(wiki4ai_cli.urllib.request, "urlopen", fail_urlopen)
    with pytest.raises(SystemExit) as exit_info:
        _run_cli(monkeypatch, [
            "--base-url", "http://localhost:8080/api",
            "comment", "--item", "54", "--kind", "note", "--body", "x",
        ], token=None)
    assert exit_info.value.code == 2


def test_cli_missing_body_file_exits_2(monkeypatch, tmp_path):
    with pytest.raises(SystemExit) as exit_info:
        _run_cli(monkeypatch, [
            "--base-url", "http://localhost:8080/api",
            "comment", "--item", "54", "--kind", "note",
            "--body-file", str(tmp_path / "absent.md"),
        ])
    assert exit_info.value.code == 2


# ─── wiki4ai_cli.py retract (WIKI4AI-217) ────────────────────────────────────

def test_cli_retract_posts_the_reason_to_the_retract_route(monkeypatch):
    code, sent = _run_cli(monkeypatch, [
        "--base-url", "http://localhost:8080/api",
        "retract", "--item", "54", "--comment", "526", "--reason", "písané omylom",
    ])
    assert code == 0
    assert sent["url"] == "http://localhost:8080/api/v1/work-items/54/comments/526/retract"
    assert sent["json"] == {"reason": "písané omylom"}
    assert sent["auth"] == "Bearer w4a_secret"


def test_cli_retract_blank_reason_exits_2_and_sends_nothing(monkeypatch):
    def fail_urlopen(*args, **kwargs):
        raise AssertionError("no request may be sent with a blank reason")

    monkeypatch.setattr(wiki4ai_cli.urllib.request, "urlopen", fail_urlopen)
    with pytest.raises(SystemExit) as exit_info:
        _run_cli(monkeypatch, [
            "--base-url", "http://localhost:8080/api",
            "retract", "--item", "54", "--comment", "526", "--reason", "   ",
        ])
    assert exit_info.value.code == 2
