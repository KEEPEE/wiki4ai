"""Tests for the MCP tool and CLI command of WIKI4AI-227 (the agent brief).

What is being protected here
----------------------------
The brief exists to replace a hand-written start prompt. Its value is not that a tool
exists, it is that the rules arrive **from the wiki, live**, every call. So the tests
below are chosen around the three ways that value is quietly lost:

1. **The output gets parsed.** The backend answers Markdown. If the MCP layer parses
   it into JSON or rewrites it, consumers start depending on a structure the feature
   deliberately does not have. The tool must hand over the document as it arrived.
2. **A missing section becomes silence.** An empty section is how an agent ends up
   running without its rules and nobody notices. The tool refuses an empty slug
   before any request, and the docstring tells the agent what the optional
   parameters are for.
3. **Someone copies the rules into the tool.** A default rules text in Python is a
   second source of truth and it drifts the first week. The docstring is asserted,
   so removing the sentence that says where the rules come from is a deliberate
   edit to a test that explains why it is wrong.

Every test mocks the HTTP helper. No test opens a socket.
"""

import asyncio
import inspect
import io
import os
import sys
from unittest.mock import patch

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

import mcp_server
import wiki4ai_cli
from mcp_server import MCPToolError, create_mcp_server, project_agent_brief, set_base_url, set_jwt_token

MARKDOWN = "# Agent brief — MyHood\n\n## 1. Tvrdé pravidlá a zákazy\n\n- na produkciu .4 nesiahaš\n"


@pytest.fixture(autouse=True)
def _configured():
    set_base_url("http://backend.test/api/")
    set_jwt_token("w4a_testtoken")
    yield


def _run(result):
    """Tools are plain functions here; the name keeps the call sites readable."""
    return result


# ── the tool ────────────────────────────────────────────────────────────────────


def test_brief_is_handed_over_as_a_document_not_parsed():
    with patch.object(mcp_server, "_api_request_text", return_value=MARKDOWN) as request:
        out = _run(project_agent_brief("my-project"))

    assert out["markdown"] == MARKDOWN
    assert out["project"] == "my-project"
    # Jedna priamočiara cesta: text, kto napísal backend, nie niečo medzi tým.
    assert request.call_args.args[0] == "GET"


def test_path_names_the_project_and_the_brief():
    with patch.object(mcp_server, "_api_request_text", return_value=MARKDOWN) as request:
        _run(project_agent_brief("my-project"))

    assert request.call_args.args[1] == "/v1/projects/my-project/agent-brief"


def test_optional_parameters_travel_only_when_given():
    with patch.object(mcp_server, "_api_request_text", return_value=MARKDOWN) as request:
        _run(project_agent_brief("my-project"))
    assert "?" not in request.call_args.args[1]

    with patch.object(mcp_server, "_api_request_text", return_value=MARKDOWN) as request:
        _run(project_agent_brief("my-project", actor="dsh207-manager", decisions="adr"))
    path = request.call_args.args[1]
    assert "actor=dsh207-manager" in path
    assert "decisions=adr" in path
    # Prázdny parameter nie je parameter — volanie s --rules "" by poslalo
    # `rules=` a backend by odpovedal 400 na dokument s prádnym slugom.
    assert "rules=" not in path


def test_slug_cannot_forge_a_path():
    with patch.object(mcp_server, "_api_request_text", return_value=MARKDOWN) as request:
        _run(project_agent_brief("two/segments"))
    assert "/v1/projects/two%2Fsegments/agent-brief" in request.call_args.args[1]


def test_empty_slug_is_refused_before_any_request():
    def _never(*_args, **_kwargs):
        raise AssertionError("a request was sent for an empty project slug")

    with patch.object(mcp_server, "_api_request_text", side_effect=_never):
        for blank in ("", "   "):
            with pytest.raises(MCPToolError) as exc:
                _run(project_agent_brief(blank))
            assert exc.value.status_code == 400


def test_backend_error_keeps_its_shape():
    """A 404 must stay a 404 — an empty brief is worse than a failed one."""
    with patch.object(mcp_server, "_api_request_text",
                      side_effect=MCPToolError("API Error 404: Project not found", status_code=404)):
        with pytest.raises(MCPToolError) as exc:
            _run(project_agent_brief("secret-project"))
    assert exc.value.status_code == 404


def test_tool_is_registered_on_the_server():
    names = {t.name for t in asyncio.run(create_mcp_server().list_tools())}
    assert "project_agent_brief" in names


def test_docstring_says_where_the_rules_come_from():
    """The sentence is the feature: rules are read live, not copied into Python."""
    doc = inspect.getdoc(project_agent_brief) or ""
    assert "next brief" in doc
    assert "without anyone editing a prompt" in doc


def test_no_rules_text_is_hardcoded_in_python():
    """Druhý zdroj pravdy by sa rozšiel s wiki v prvý týždeň."""
    source = inspect.getsource(mcp_server.project_agent_brief)
    assert "nesiahaš" not in source
    assert "Pravidlá" not in source


# ── the CLI ─────────────────────────────────────────────────────────────────────


class _FakeResponse:
    def __init__(self, text):
        self._text = text

    def read(self):
        return self._text.encode("utf-8")

    def __enter__(self):
        return self

    def __exit__(self, *_exc):
        return False


def test_cli_prints_the_markdown_verbatim(capsys):
    calls = []

    def fake_urlopen(request, timeout=None):
        calls.append(request.full_url)
        return _FakeResponse(MARKDOWN)

    with patch.object(wiki4ai_cli.urllib.request, "urlopen", side_effect=fake_urlopen):
        code = wiki4ai_cli.main([
            "--base-url", "http://backend.test/api",
            "--token", "w4a_testtoken",
            "agent-brief", "--project", "my-project", "--actor", "dsh207-manager",
        ])

    assert code == 0
    out = capsys.readouterr().out
    assert "na produkciu .4 nesiahaš" in out
    # WIKI4AI-235 follow-up: kontroler je pod /api/v1 — táto assert-driven cesta
    # bola kedys 404 bez `/v1` (uzamknuté v CLI_KNOWN_BROKEN_CALLS, teraz opravené
    # a vymazané). Zámok: cesta musí zostať snapshotová operácia.
    assert calls == ["http://backend.test/api/v1/projects/my-project/agent-brief?actor=dsh207-manager"]


def test_cli_reports_http_error_as_exit_one(capsys):
    import urllib.error

    def fake_urlopen(request, timeout=None):
        raise urllib.error.HTTPError(request.full_url, 404, "Not Found", {}, io.BytesIO(b"no project"))

    with patch.object(wiki4ai_cli.urllib.request, "urlopen", side_effect=fake_urlopen):
        code = wiki4ai_cli.main([
            "--base-url", "http://backend.test/api",
            "--token", "w4a_testtoken",
            "agent-brief", "--project", "secret",
        ])

    assert code == 1
    assert "HTTP 404" in capsys.readouterr().err
