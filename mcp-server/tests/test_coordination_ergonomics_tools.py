"""Tests for the WIKI4AI-263 coordination-ergonomics surface of the MCP layer.

What is under test
------------------
1. workitem_decision gains the additive answers_question_id parameter: it lands in
   the payload as 'answers_question_id' — the key the backend already understands
   (it closes the question and the open-question list drops it). Validation is
   local and BEFORE any HTTP request, like every other id here; a bad id never
   reaches the wire.
2. comment_get (new tool): the flat read GET /v1/comments/{id} — comment ids are
   global, and the nested endpoint forces the caller to already know the work item.
   The tool validates the id locally and calls exactly that path, nothing else.
3. workitem_dependencies_add passes the backend's additive 'warnings' list through
   untouched — the epic advisory (EPIC_DEPENDENCY) is the backend's judgement and
   the MCP layer must not swallow it.
4. workitem_comment passes the backend's advisory 'warnings' through untouched
   (question default policy, cited open question).
5. Registration: comment_get is registered next to workitem_comment_get; the
   decision docstring names the new parameter and its 422.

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
    comment_get,
    create_mcp_server,
    set_base_url,
    set_jwt_token,
    workitem_comment,
    workitem_decision,
    workitem_dependencies_add,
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


# ─── workitem_decision: answers_question_id ──────────────────────────────────

def test_answers_question_key_lands_in_the_payload(api):
    workitem_decision(7, what="merge myself", why="green pipeline",
                      applies_to="MR !150", answers_question_id=531)
    _, path, body = api.call_args.args
    assert path == "/v1/work-items/7/comments"
    assert body["kind"] == "decision"
    assert body["payload"]["answers_question_id"] == 531


def test_answers_question_key_absent_when_not_given(api):
    workitem_decision(7, what="a", why="b", applies_to="c")
    _, _, body = api.call_args.args
    assert "answers_question_id" not in body["payload"]


def test_answers_question_coexists_with_supersedes(api):
    workitem_decision(7, what="a", why="b", applies_to="c",
                      supersedes_decision_id=9, answers_question_id=531)
    _, _, body = api.call_args.args
    assert body["payload"]["supersedes_decision_id"] == 9
    assert body["payload"]["answers_question_id"] == 531


@pytest.mark.parametrize("bad", [0, -3, "531x"])
def test_answers_question_validated_locally_before_any_request(api, bad):
    with pytest.raises(MCPToolError) as exc:
        workitem_decision(7, what="a", why="b", applies_to="c", answers_question_id=bad)
    assert exc.value.status_code == 400
    api.assert_not_called()


def test_answers_question_int_like_string_is_coerced(api):
    # the shared positive-id validator coerces '531' to 531 — same behaviour as
    # every other id parameter in this server
    workitem_decision(7, what="a", why="b", applies_to="c", answers_question_id="531")
    _, _, body = api.call_args.args
    assert body["payload"]["answers_question_id"] == 531


def test_decision_docstring_names_the_new_parameter_and_its_422():
    doc = inspect.getdoc(workitem_decision)
    assert "answers_question_id" in doc
    assert "422" in doc


# ─── comment_get: the flat read ──────────────────────────────────────────────

def test_comment_get_calls_the_flat_path_only(api):
    comment_get(531)
    api.assert_called_once_with("GET", "/v1/comments/531")


@pytest.mark.parametrize("bad", [0, -1, "x"])
def test_comment_get_validates_locally_before_any_request(api, bad):
    with pytest.raises(MCPToolError) as exc:
        comment_get(bad)
    assert exc.value.status_code == 400
    api.assert_not_called()


def test_comment_get_is_registered():
    server = create_mcp_server()
    names = {tool.name for tool in asyncio.run(server.list_tools())}
    assert "comment_get" in names
    assert "workitem_comment_get" in names


def test_comment_get_docstring_names_the_access_rule():
    doc = inspect.getdoc(comment_get)
    assert "404" in doc and "403" in doc
    assert "/api/v1/comments/{commentId}" in doc


# ─── warnings pass-through: dependencies and comments ────────────────────────

def test_dependencies_add_passes_epic_warnings_through(api):
    api.return_value = {
        "workItemId": 7,
        "dependsOn": [{"itemId": 12, "status": "ready", "satisfied": False}],
        "campaignIds": [], "campaignBlockers": [],
        "warnings": ["EPIC_DEPENDENCY: item 12 looks like an epic — use after:<ref>"],
    }
    out = workitem_dependencies_add(7, [12])
    assert any(w.startswith("EPIC_DEPENDENCY:") for w in out["warnings"])


def test_dependencies_add_without_warnings_stays_unchanged(api):
    api.return_value = {"workItemId": 7, "dependsOn": [], "campaignIds": [],
                        "campaignBlockers": []}
    out = workitem_dependencies_add(7, [12])
    assert "warnings" not in out


def test_comment_passes_advisory_warnings_through(api):
    api.return_value = {
        "id": 88, "kind": "question",
        "warnings": ["QUESTION_DEFAULT_PRIVILEGED: default_if_no_answer would merge"],
        "defaultRequiresPolicy": True,
    }
    out = workitem_comment(7, "question", payload={
        "blocking": True, "deadline": "2026-11-25",
        "default_if_no_answer": "zlúčím MR sám"})
    assert out["defaultRequiresPolicy"] is True
    assert any(w.startswith("QUESTION_DEFAULT_PRIVILEGED:") for w in out["warnings"])
