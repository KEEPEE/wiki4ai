"""Tests for the MCP tools and CLI commands of WIKI4AI-226 (session checkpoint).

What is being protected here
----------------------------
The card's promise is that a new session in ANY harness continues from the checkpoint
with no manual assembly. The failure modes that break that promise quietly:

1. **The checkpoint becomes prose.** The value of the object is its structure: the
   tool must send a `handoff` payload with the typed `checkpoint` block, not a text
   blob. The tests assert the exact payload shape.
2. **"What remains" is dropped.** `remaining` is required; an incomplete block is
   refused BEFORE any request, and a backend 422 is relayed naming the fields.
3. **The resume door invents identity.** `to_handle` and `actor_id` default to the
   actor of the credential via whoami — never to a guess, and a credential naming no
   actor is refused rather than silently addressed to someone.
4. **The parity triangle breaks.** save rides the existing POST comments operation;
   resume is the new GET. The CLI covers both, the client has the resume method —
   asserted here and by the parity/echo harnesses.

Every test mocks the HTTP helper. No test opens a socket.
"""

import asyncio
import io
import json
import os
import sys
from contextlib import redirect_stderr, redirect_stdout
from unittest.mock import patch

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

import mcp_server
import wiki4ai_cli
from mcp_server import (
    MCPToolError,
    checkpoint_resume,
    checkpoint_save,
    create_mcp_server,
    set_base_url,
    set_jwt_token,
)

WHOAMI = {"userId": 3, "username": "ckpt-owner", "actorId": 7,
          "handle": "ckpt-agent", "kind": "agent", "scopes": ["workitems"]}


@pytest.fixture(autouse=True)
def _config_env():
    set_base_url("http://backend.invalid/api")
    set_jwt_token("token-for-tests")
    yield


class _Call:
    """Captures what the HTTP helper was asked to do; answers whoami with WHOAMI."""

    def __init__(self):
        self.calls = []

    def __call__(self, method, path, body=None):
        self.calls.append((method, path, body))
        if path == "/v1/actors/whoami":
            return dict(WHOAMI)
        return {"id": 42, "kind": "handoff", "payload": (body or {}).get("payload")}


@pytest.fixture
def api(monkeypatch):
    call = _Call()
    monkeypatch.setattr(mcp_server, "_api_request", call)
    return call


# ── registration ───────────────────────────────────────────────────────────────

def test_the_two_tools_are_registered():
    names = {t.name for t in asyncio.run(create_mcp_server().list_tools())}
    assert {"checkpoint_save", "checkpoint_resume"} <= names


# ── checkpoint_save: the object, not prose ─────────────────────────────────────

def test_save_is_a_handoff_comment_with_the_typed_block(api):
    checkpoint_save(11, goal="ship 226", done=["contract"], remaining=["mcp tools"],
                    next_step="wire the CLI", to_handle="ckpt-agent")
    method, path, body = api.calls[0]
    assert (method, path) == ("POST", "/v1/work-items/11/comments")
    assert body["kind"] == "handoff"
    assert body["payload"]["to_handle"] == "ckpt-agent"
    block = body["payload"]["checkpoint"]
    assert block == {"goal": "ship 226", "done": ["contract"],
                     "remaining": ["mcp tools"], "next": "wire the CLI"}


def test_save_defaults_to_handle_to_the_credential_actor(api):
    checkpoint_save(11, goal="g", done=[], remaining=["r"], next_step="n")
    # whoami first, then the comment — the default is the actor of the token, not a guess.
    assert api.calls[0][:2] == ("GET", "/v1/actors/whoami")
    assert api.calls[1][2]["payload"]["to_handle"] == "ckpt-agent"


def test_save_carries_the_optional_structure(api):
    checkpoint_save(11, goal="g", done=["a"], remaining=["b"], next_step="n",
                    in_progress=["branch wiki4ai-226, MR !99"],
                    binding_rules=["D-85"], doc_links=["docs/coordination.md"],
                    open_decisions=["(b) vs (a)"], to_handle="ckpt-agent")
    block = api.calls[0][2]["payload"]["checkpoint"]
    assert block["in_progress"] == ["branch wiki4ai-226, MR !99"]
    assert block["binding_rules"] == ["D-85"]
    assert block["doc_links"] == ["docs/coordination.md"]
    assert block["open_decisions"] == ["(b) vs (a)"]


def test_incomplete_block_is_refused_before_any_request(api):
    with pytest.raises(MCPToolError) as err:
        checkpoint_save(11, goal="  ", done="not-a-list", remaining=["ok"], next_step="")
    message = str(err.value)
    assert "checkpoint.goal" in message and "checkpoint.done" in message
    assert "checkpoint.next" in message
    assert api.calls == []


def test_backend_422_is_relayed_naming_the_contract(api, monkeypatch):
    def refusing(method, path, body=None):
        raise MCPToolError("payload violates the contract of kind 'handoff'",
                           status_code=422)
    monkeypatch.setattr(mcp_server, "_api_request", refusing)
    with pytest.raises(MCPToolError) as err:
        checkpoint_save(11, goal="g", done=[], remaining=["r"], next_step="n",
                        to_handle="ckpt-agent")
    assert "422" in str(err.value)


def test_no_actor_and_no_to_handle_is_refused(api, monkeypatch):
    monkeypatch.setattr(mcp_server, "actor_whoami",
                        lambda: {"actorId": None, "handle": None})
    with pytest.raises(MCPToolError):
        checkpoint_save(11, goal="g", done=[], remaining=["r"], next_step="n")
    # only the whoami probe was made; no comment was sent
    assert all(path != "/v1/work-items/11/comments" for _, path, _ in api.calls)


# ── checkpoint_resume: the resume door ─────────────────────────────────────────

def test_resume_is_a_get_on_the_actor_path(api):
    result = checkpoint_resume(actor_id=7)
    assert api.calls == [("GET", "/v1/actors/7/checkpoint-resume", None)]
    assert result["id"] == 42  # the mocked answer came back verbatim


def test_resume_can_be_narrowed_to_one_item(api):
    checkpoint_resume(actor_id=7, work_item_id=11)
    assert api.calls[0][:2] == ("GET", "/v1/actors/7/checkpoint-resume?workItemId=11")


def test_resume_defaults_the_actor_from_the_credential(api):
    checkpoint_resume()
    assert api.calls[0][:2] == ("GET", "/v1/actors/whoami")
    assert api.calls[1][:2] == ("GET", "/v1/actors/7/checkpoint-resume")


def test_resume_without_actor_and_without_id_is_refused(api, monkeypatch):
    monkeypatch.setattr(mcp_server, "actor_whoami",
                        lambda: {"actorId": None, "handle": None})
    with pytest.raises(MCPToolError):
        checkpoint_resume()
    # nothing was sent to the coordination API at all
    assert api.calls == []


# ── CLI parity ─────────────────────────────────────────────────────────────────

def _cli_args(*argv):
    parser = wiki4ai_cli._build_parser()
    return parser.parse_args(["--base-url", "http://backend.invalid/api",
                              "--token", "cli-token", *argv])


def _run_cli(args, response_body=b'{"id":42}'):
    sent = {}

    class _Resp(io.BytesIO):
        def __enter__(self):
            return self

        def __exit__(self, *exc):
            return False

    def fake_urlopen(request, timeout=30):
        sent.setdefault("calls", []).append(
            (request.get_method(), request.full_url, request.data))
        return _Resp(response_body)

    out, err = io.StringIO(), io.StringIO()
    with patch("urllib.request.urlopen", fake_urlopen):
        with redirect_stdout(out), redirect_stderr(err):
            code = args.func(args)
    return code, sent, out.getvalue(), err.getvalue()


def test_cli_checkpoint_save_posts_the_handoff_with_the_block():
    args = _cli_args("checkpoint-save", "--item", "11", "--goal", "g",
                     "--done", '["a"]', "--remaining", '["b"]', "--next", "n",
                     "--to-handle", "ckpt-agent")
    code, sent, out, err = _run_cli(args)
    assert code == 0
    method, url, data = sent["calls"][0]
    assert method == "POST" and url.endswith("/work-items/11/comments")
    body = json.loads(data)
    assert body["kind"] == "handoff"
    assert body["payload"]["checkpoint"]["remaining"] == ["b"]


def test_cli_checkpoint_resume_is_a_get_on_the_resume_path():
    args = _cli_args("checkpoint-resume", "--actor", "7")
    code, sent, out, err = _run_cli(args)
    assert code == 0
    method, url, _ = sent["calls"][0]
    assert method == "GET" and url.endswith("/actors/7/checkpoint-resume")


def test_cli_checkpoint_resume_narrows_to_an_item():
    args = _cli_args("checkpoint-resume", "--actor", "7", "--item", "11")
    code, sent, out, err = _run_cli(args)
    assert code == 0
    assert sent["calls"][0][1].endswith("/actors/7/checkpoint-resume?workItemId=11")
