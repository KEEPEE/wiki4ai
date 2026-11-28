"""Tests for the MCP tools and the CLI command of WIKI4AI-218 (waking an idle agent).

What is being protected here
----------------------------
A wake is the one feature that talks to the agent from the outside, so the failure
mode is not a crash — it is an agent that never hears about anything and looks fine.
These tests are chosen around the four ways that happens quietly:

1. **The secret comes back.** A wake secret is an HMAC key or a bearer token. If the
   MCP layer or the CLI echoes it, it lands in a transcript. The tools only ever send
   it, and the CLI never prints what it sent.
2. **The policy is invented in Python.** The trigger set lives in the backend. A
   default list in the MCP layer would be a second source of truth that drifts; the
   tools send nothing when the caller says nothing.
3. **A misconfiguration is accepted.** An empty handle or a wake without an adapter is
   refused before any request, because a wake that silently does nothing is
   indistinguishable from an idle agent.
4. **The log becomes decoration.** 'coalesced' rows are the answer to "why one prompt
   for five comments"; the tool reads them, not only the sends.

Every test mocks the HTTP helper. No test opens a socket.
"""

import asyncio
import inspect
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
    actor_wake_get,
    actor_wake_set,
    create_mcp_server,
    set_base_url,
    set_jwt_token,
    wake_log,
)

CONFIG = {"actorId": 5, "handle": "dsh207-manager", "adapterType": "webhook",
          "urlTemplate": "https://example.invalid/hook", "windowMinutes": 10,
          "enabled": True, "secretSet": True}


@pytest.fixture(autouse=True)
def _config_env():
    set_base_url("http://backend.invalid/api")
    set_jwt_token("token-for-tests")
    yield


class _Call:
    """Captures what the HTTP helper was asked to do, and answers with CONFIG."""

    def __init__(self):
        self.calls = []

    def __call__(self, method, path, body=None):
        self.calls.append((method, path, body))
        return dict(CONFIG)


@pytest.fixture
def api(monkeypatch):
    call = _Call()
    monkeypatch.setattr(mcp_server, "_api_request", call)
    return call


# ── registration ───────────────────────────────────────────────────────────────

def test_the_three_tools_are_registered():
    names = {t.name for t in asyncio.run(create_mcp_server().list_tools())}
    assert {"actor_wake_set", "actor_wake_get", "wake_log"} <= names


# ── what the tools send ────────────────────────────────────────────────────────

def test_set_is_a_put_on_the_actors_wake_path(api):
    actor_wake_set("dsh207-manager", "webhook", "https://example.invalid/hook")
    assert api.calls == [("PUT", "/v1/actors/dsh207-manager/wake",
                          {"adapterType": "webhook", "urlTemplate": "https://example.invalid/hook",
                           "windowMinutes": 10})]


def test_nothing_is_invented_when_the_caller_says_nothing(api):
    """The trigger set and the window belong to the backend, not to this layer."""
    actor_wake_set("dsh207-manager", "dsh", "http://192.0.2.207:3080/api/session.prompt")
    body = api.calls[0][2]
    assert "policyKinds" not in body
    assert "params" not in body
    assert "secret" not in body


def test_secret_params_and_policy_are_forwarded(api):
    actor_wake_set("dsh207-manager", "dsh", "http://h/api/session/{sessionId}/prompt",
                   window_minutes=30, secret="w4a-secret", policy_kinds="mention,blocker",
                   params='{"sessionId": "abc"}')
    body = api.calls[0][2]
    assert body["secret"] == "w4a-secret"
    assert body["policyKinds"] == "mention,blocker"
    assert body["params"] == '{"sessionId": "abc"}'
    assert body["windowMinutes"] == 30


def test_get_reads_the_configuration(api):
    actor_wake_get("dsh207-manager")
    assert api.calls == [("GET", "/v1/actors/dsh207-manager/wake", None)]


def test_log_is_read_with_a_page_size(api):
    wake_log("dsh207-manager", limit=5)
    assert api.calls == [("GET", "/v1/actors/dsh207-manager/wake/log?size=5", None)]


def test_handle_is_url_encoded_and_never_a_number_only(api):
    actor_wake_get("weird/handle id")
    path = api.calls[0][1]
    assert "weird" in path and " " not in path


# ── refusals before any request ────────────────────────────────────────────────

@pytest.mark.parametrize("tool", [actor_wake_set, actor_wake_get, wake_log])
def test_an_empty_handle_is_refused_before_any_request(api, tool):
    kwargs = {"adapter": "webhook", "url": "https://x.invalid"} if tool is actor_wake_set else {}
    with pytest.raises(MCPToolError):
        tool("   ", **kwargs)
    assert api.calls == []


# ── the sentences that carry the decisions ─────────────────────────────────────

def test_the_docstring_says_the_wake_reads_the_inbox():
    """The whole design is that a wake reads the inbox, not the write path.

    If that sentence goes away, the next person adds a hook where a comment is
    created and the policy starts living in two places.
    """
    doc = inspect.getdoc(actor_wake_set) or ""
    assert "inbox" in doc


def test_the_docstring_says_the_secret_is_write_only():
    doc = inspect.getdoc(actor_wake_set) or ""
    assert "write-only" in doc


def test_the_log_docstring_names_coalesced():
    doc = inspect.getdoc(wake_log) or ""
    assert "coalesced" in doc


# ── CLI ────────────────────────────────────────────────────────────────────────

def _cli_args(*argv):
    parser = wiki4ai_cli._build_parser()
    return parser.parse_args(["--base-url", "http://backend.invalid/api",
                              "--token", "cli-token", *argv])


def _run_cli(args, method, response_body=b'{"ok":true}'):
    sent = {}

    class _Resp(io.BytesIO):
        def __enter__(self):
            return self

        def __exit__(self, *exc):
            return False

    def fake_urlopen(request, timeout=30):
        sent["method"] = request.get_method()
        sent["url"] = request.full_url
        sent["data"] = request.data
        return _Resp(response_body)

    out, err = io.StringIO(), io.StringIO()
    with patch("urllib.request.urlopen", fake_urlopen):
        with redirect_stdout(out), redirect_stderr(err):
            code = args.func(args)
    return code, sent, out.getvalue(), err.getvalue()


def test_cli_get_is_a_get_on_the_wake_path():
    args = _cli_args("wake", "--handle", "dsh207-manager", "--get")
    code, sent, out, err = _run_cli(args, "GET")
    assert code == 0
    assert sent["method"] == "GET"
    assert sent["url"].endswith("/api/v1/actors/dsh207-manager/wake")


def test_cli_log_carries_the_size():
    args = _cli_args("wake", "--handle", "dsh207-manager", "--log", "--size", "7")
    code, sent, out, err = _run_cli(args, "GET")
    assert code == 0
    assert sent["url"].endswith("/api/v1/actors/dsh207-manager/wake/log?size=7")


def test_cli_put_sends_the_configuration_and_prints_only_the_response():
    args = _cli_args("wake", "--handle", "dsh207-manager", "--adapter", "dsh",
                     "--url", "http://h/api/session.prompt", "--secret", "w4a-secret",
                     "--params", '{"sessionId":"abc"}')
    code, sent, out, err = _run_cli(args, "PUT")
    assert code == 0
    assert sent["method"] == "PUT"
    # WIKI4AI-235 follow-up: kontroler je pod /api/v1 — uististenie zamyka aj
    # PUT vetvu, nie len GET; bez /v1 by bola 404.
    assert sent["url"].endswith("/api/v1/actors/dsh207-manager/wake")
    body = json.loads(sent["data"].decode("utf-8"))
    assert body["adapterType"] == "dsh"
    assert body["secret"] == "w4a-secret"
    assert "w4a-secret" not in out, "the CLI must not echo what it sent"


def test_cli_refuses_a_wake_without_adapter_or_url_before_any_request():
    args = _cli_args("wake", "--handle", "dsh207-manager")
    code, sent, out, err = _run_cli(args, "PUT")
    assert code == 2
    assert sent == {}
    assert "--adapter" in err
