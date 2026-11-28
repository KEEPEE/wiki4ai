"""Tests for the WIKI4AI-229 decision-register surface of the MCP layer.

What is under test
------------------
1. workitem_decision (new tool): it POSTs an ordinary kind=decision comment whose
   payload carries the WIKI4AI-149 contract (what/why/applies_to) and, when asked,
   the additive supersedes_decision_id key — the same append-only convention as
   supersedes_comment_id (WIKI4AI-243) and retracts_comment_id (WIKI4AI-217). It
   never PUTs, PATCHes or DELETEs anything.
2. Required-field validation happens in the MCP layer BEFORE any HTTP request, so
   an agent gets the contract error without a round trip.
3. body_file text reaches the backend verbatim (backticks and all) — the WIKI4AI-243
   safety carries over to decisions.
4. workitem_decisions (new read tool): it GETs the new /decisions endpoint with the
   current/page/size query, and nothing else.
5. Both tools are registered and their docstrings name the error codes.

Every test mocks mcp_server._api_request. No test opens a socket.
"""

import asyncio
import inspect
import os
import sys
from unittest.mock import patch

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..'))

import mcp_server
from mcp_server import (
    MCPToolError,
    create_mcp_server,
    set_base_url,
    set_jwt_token,
    workitem_decision,
    workitem_decisions,
)


@pytest.fixture(autouse=True)
def reset_connection_state():
    set_base_url("http://localhost:8080/api")
    set_jwt_token(None)
    yield


@pytest.fixture
def api():
    with patch("mcp_server._api_request") as mock:
        mock.return_value = {"id": 42}
        yield mock


# ─── workitem_decision: the write door ───────────────────────────────────────

def test_decision_posts_an_ordinary_decision_comment_with_the_contract(api):
    workitem_decision(7, what="CI runs on runner X", why="the Y runner is shared",
                      applies_to="the wiki4ai CI")
    api.assert_called_once_with(
        "POST", "/v1/work-items/7/comments",
        {
            "kind": "decision",
            "body": "CI runs on runner X",
            "payload": {
                "what": "CI runs on runner X",
                "why": "the Y runner is shared",
                "applies_to": "the wiki4ai CI",
            },
        },
    )


def test_supersede_key_lands_in_the_payload(api):
    workitem_decision(7, what="dockge, not compose", why="simpler deploys",
                      applies_to="deploy tooling", supersedes_decision_id=577)
    _, path, body = api.call_args.args
    assert path == "/v1/work-items/7/comments"
    assert body["kind"] == "decision"
    assert body["payload"]["supersedes_decision_id"] == 577


def test_missing_contract_fields_are_400_before_any_request(api):
    for kwargs in (
        {"why": "w", "applies_to": "a"},
        {"what": "x", "applies_to": "a"},
        {"what": "x", "why": "w"},
        {"what": "  ", "why": "w", "applies_to": "a"},
    ):
        with pytest.raises(MCPToolError) as exc:
            workitem_decision(7, **kwargs)
        assert exc.value.status_code == 400
    api.assert_not_called()


def test_bad_ids_are_refused_before_any_request(api):
    for bad in (0, -3, "seven"):
        with pytest.raises(MCPToolError) as exc:
            workitem_decision(7, what="x", why="w", applies_to="a",
                              supersedes_decision_id=bad)
        assert exc.value.status_code == 400
        with pytest.raises(MCPToolError):
            workitem_decisions(bad)
    api.assert_not_called()


def test_body_file_text_is_posted_verbatim(api, tmp_path):
    f = tmp_path / "decision.md"
    f.write_text("Použil `git status` a `mvn test` a pomohlo.", encoding="utf-8")
    workitem_decision(7, what="fix via git status", why="w", applies_to="a",
                      body_file=str(f))
    _, _, body = api.call_args.args
    assert body["body"] == "Použil `git status` a `mvn test` a pomohlo."


def test_explicit_body_wins_over_the_generated_one(api):
    workitem_decision(7, what="short what", why="w", applies_to="a",
                      body="the full decision text")
    _, _, body = api.call_args.args
    assert body["body"] == "the full decision text"


def test_actor_less_403_maps_to_the_actor_required_guidance(api):
    api.side_effect = MCPToolError(
        "403 Forbidden: A comment must be attributed to an actor.", status_code=403)
    with pytest.raises(MCPToolError) as exc:
        workitem_decision(7, what="x", why="w", applies_to="a")
    assert "actor" in str(exc.value).lower()


def test_foreign_author_403_passes_through_unchanged(api):
    api.side_effect = MCPToolError(
        "API Error 403: Only the author of decision 577 (actor 3) or an ADMIN user"
        " may supersede it", status_code=403)
    with pytest.raises(MCPToolError) as exc:
        workitem_decision(7, what="x", why="w", applies_to="a", supersedes_decision_id=577)
    assert exc.value.status_code == 403
    assert "ADMIN" in str(exc.value)


# ─── workitem_decisions: the read door ───────────────────────────────────────

def test_decisions_gets_the_new_endpoint_with_query(api):
    api.return_value = {"content": [], "totalElements": 0}
    workitem_decisions(7, current=True)
    api.assert_called_once_with("GET", "/v1/work-items/7/decisions?current=true&page=0&size=50")


def test_decisions_without_current_sends_no_current_param(api):
    api.return_value = {"content": [], "totalElements": 0}
    workitem_decisions(7)
    _, path = api.call_args.args
    assert "current" not in path
    assert path.startswith("/v1/work-items/7/decisions?")


def test_decisions_never_posts_or_deletes(api):
    api.return_value = {"content": [], "totalElements": 0}
    workitem_decisions(7, current=False, page=1, size=10)
    method, path = api.call_args.args
    assert method == "GET"
    assert "current=false" in path and "page=1" in path and "size=10" in path


# ─── Registration and documentation ──────────────────────────────────────────

def test_both_tools_are_registered():
    server = create_mcp_server()
    names = {tool.name for tool in asyncio.run(server.list_tools())}
    assert "workitem_decision" in names
    assert "workitem_decisions" in names


def test_docstrings_name_the_error_codes():
    doc = inspect.getdoc(workitem_decision) or ""
    for code in ("400", "403", "404", "422"):
        assert code in doc
    doc = inspect.getdoc(workitem_decisions) or ""
    for code in ("400", "403", "404"):
        assert code in doc
