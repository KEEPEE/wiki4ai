"""
Tests for the actor work queue MCP tools (WIKI4AI-244).

Two layers of proof, same shape as test_workitem_tools.py:

1. In the MCP layer BEFORE any HTTP is sent: bad ids, a non-list items[], a null
   entry and duplicate ids are refused locally (mcp_server._api_request is called
   ZERO times — asserted on the mock, never real HTTP).

2. Through the MCP layer to the backend contract: the 204 empty queue becomes the
   envelope {"next": null, "queueEmpty": true}; claim=true chains GET next to the
   SAME atomic POST /work-items/{id}/claim as workitem_claim (never a status
   write); a lost claim race keeps 409 and says to call workitem_next again; a
   credential with no actor gets the ACTOR_CREDENTIAL_HINT, not bare "403".

Every test mocks mcp_server._api_request. No socket is opened.
"""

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
    workitem_next,
    workitem_queue_get,
    workitem_queue_set,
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


NEXT_RESULT = {
    "projectId": 7,
    "actorId": 3,
    "position": 2,
    "queueSize": 4,
    "skipped": [{"position": 1, "itemId": 40, "title": "Taken", "status": "claimed",
                 "claimable": False, "reason": "status=claimed"}],
    "item": {"id": 41, "projectId": 7, "title": "Next up", "status": "ready"},
}

_ACTOR_LESS = MCPToolError(
    "Claiming a work item requires an actor identity; this credential names no actor",
    status_code=403,
)


# ─── workitem_next ───────────────────────────────────────────────────────────

def test_next_returns_backend_shape_verbatim(api):
    api.return_value = NEXT_RESULT
    assert workitem_next(7) == NEXT_RESULT
    api.assert_called_once_with("GET", "/v1/projects/7/actors/me/next")


def test_next_empty_queue_is_the_queue_empty_envelope(api):
    # The backend's 204 arrives through _api_request as an empty dict.
    api.return_value = {}
    result = workitem_next(7)
    assert result["next"] is None
    assert result["queueEmpty"] is True
    assert "workitem_queue_set" in result["note"]


def test_next_claim_true_chains_the_atomic_claim(api):
    api.side_effect = [NEXT_RESULT, {"id": 41, "status": "claimed", "claimToken": "t"}]
    result = workitem_next(7, claim=True)
    assert api.call_args_list[0] == (("GET", "/v1/projects/7/actors/me/next"),)
    assert api.call_args_list[1] == (("POST", "/v1/work-items/41/claim"),)
    assert result["claim"]["status"] == "claimed"


def test_next_claim_race_keeps_409_and_says_retry(api):
    api.side_effect = [
        NEXT_RESULT,
        MCPToolError("Work item 41 could not be claimed: it is not in status 'ready'",
                     status_code=409),
    ]
    with pytest.raises(MCPToolError) as exc:
        workitem_next(7, claim=True)
    assert exc.value.status_code == 409
    assert "workitem_next again" in exc.value.message


def test_next_without_actor_gets_the_credential_hint(api):
    api.side_effect = _ACTOR_LESS
    with pytest.raises(MCPToolError) as exc:
        workitem_next(7)
    assert exc.value.status_code == 403
    assert "w4a_" in exc.value.message


def test_next_refuses_bad_project_id_before_any_http(api):
    for bad in (0, -5, "abc"):
        with pytest.raises(MCPToolError):
            workitem_next(bad)
    api.assert_not_called()


# ─── workitem_queue_get / workitem_queue_set ─────────────────────────────────

def test_queue_get_paths_and_validates(api):
    api.return_value = {"projectId": 7, "actorId": 3, "entries": []}
    workitem_queue_get(7, 3)
    api.assert_called_once_with("GET", "/v1/projects/7/actors/3/queue")
    with pytest.raises(MCPToolError):
        workitem_queue_get(7, 0)
    assert api.call_count == 1  # the bad actor_id never reached the API


def test_queue_set_posts_the_whole_order(api):
    api.return_value = {"projectId": 7, "actorId": 3, "entries": []}
    workitem_queue_set(7, 3, [11, 12, 13])
    api.assert_called_once_with("POST", "/v1/projects/7/actors/3/queue",
                                {"itemIds": [11, 12, 13]})


def test_queue_set_empty_list_clears(api):
    api.return_value = {"projectId": 7, "actorId": 3, "entries": []}
    workitem_queue_set(7, 3, [])
    api.assert_called_once_with("POST", "/v1/projects/7/actors/3/queue", {"itemIds": []})


def test_queue_set_refuses_bad_lists_before_any_http(api):
    with pytest.raises(MCPToolError):
        workitem_queue_set(7, 3, "11,12")          # not a list
    with pytest.raises(MCPToolError):
        workitem_queue_set(7, 3, [11, None])       # null entry
    with pytest.raises(MCPToolError):
        workitem_queue_set(7, 3, [11, -2])         # non-positive id
    with pytest.raises(MCPToolError):
        workitem_queue_set(7, 3, [11, 11])         # duplicate
    api.assert_not_called()


# ─── registration ────────────────────────────────────────────────────────────

def test_queue_tools_are_registered():
    import asyncio
    server = create_mcp_server()
    names = {tool.name for tool in asyncio.run(server.list_tools())}
    assert {"workitem_next", "workitem_queue_get", "workitem_queue_set"} <= names


def test_queue_tools_have_docstrings():
    """FastMCP uses the docstring as the tool description an agent reads."""
    import inspect
    for name in ("workitem_next", "workitem_queue_get", "workitem_queue_set"):
        docstring = inspect.getdoc(getattr(mcp_server, name))
        assert docstring and docstring.strip(), f"{name} has no docstring"
