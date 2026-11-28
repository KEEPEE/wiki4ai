"""MCP tests for WIKI4AI-268: removing a native dependency edge.

What is under test
------------------
1. workitem_dependencies_remove calls EXACTLY the DELETE path of the coordination
   snapshot — DELETE /v1/work-items/{id}/dependencies/{dependsOnId} — and nothing
   else. The parity ratchet of WIKI4AI-235 pairs that path with this tool; a tool
   that drifted to another verb or path would pass a naive test and fail the ratchet.
2. Both ids are validated locally, BEFORE any HTTP request — the rule of every id in
   this server: a bad id never reaches the wire.
3. A 204 from the backend reaches the caller as {} (the empty-body convention of
   _api_request), so the tool has no invented payload.
4. Registration: the tool sits next to workitem_dependencies_add/_get — the three
   doors of one gate are discoverable together.
5. The docstring names the answer codes an agent acts on (403, 404 for a missing
   edge) and the audit event the removal leaves behind.
6. The WIKI4AI-268 parent advisory (PARENT_DEPENDENCY) rides the same 'warnings'
   channel as the WIKI4AI-263 epic advisory and the MCP layer passes it through
   untouched — the backend judges, the tool relays.

Every test mocks mcp_server._api_request. No test opens a socket.
"""

import asyncio
import inspect
import os
import sys
from unittest.mock import patch

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..'))

from mcp_server import (
    MCPToolError,
    create_mcp_server,
    set_base_url,
    set_jwt_token,
    workitem_dependencies_add,
    workitem_dependencies_remove,
)


@pytest.fixture(autouse=True)
def reset_connection_state():
    set_base_url("http://localhost:8080/api")
    set_jwt_token(None)
    yield


@pytest.fixture
def api():
    with patch("mcp_server._api_request") as mock:
        mock.return_value = {}
        yield mock


# ─── the DELETE path, exactly ────────────────────────────────────────────────

def test_remove_calls_the_delete_path_and_nothing_else(api):
    workitem_dependencies_remove(7, 12)
    api.assert_called_once_with("DELETE", "/v1/work-items/7/dependencies/12")


def test_remove_returns_the_empty_body_of_a_204(api):
    # the backend answers 204 No Content; _api_request turns that into {} — the tool
    # invents no payload of its own
    assert workitem_dependencies_remove(7, 12) == {}


@pytest.mark.parametrize("bad", [0, -3, "12x", None])
def test_depends_on_id_validated_locally_before_any_request(api, bad):
    with pytest.raises(MCPToolError) as exc:
        workitem_dependencies_remove(7, bad)
    assert exc.value.status_code == 400
    api.assert_not_called()


@pytest.mark.parametrize("bad", [0, -1, "7x"])
def test_work_item_id_validated_locally_before_any_request(api, bad):
    with pytest.raises(MCPToolError) as exc:
        workitem_dependencies_remove(bad, 12)
    assert exc.value.status_code == 400
    api.assert_not_called()


def test_int_like_strings_are_coerced_like_every_other_id(api):
    workitem_dependencies_remove("7", "12")
    api.assert_called_once_with("DELETE", "/v1/work-items/7/dependencies/12")


# ─── registration and the contract an agent reads ────────────────────────────

def test_remove_is_registered_next_to_add_and_get():
    server = create_mcp_server()
    names = {tool.name for tool in asyncio.run(server.list_tools())}
    assert {"workitem_dependencies_add", "workitem_dependencies_get",
            "workitem_dependencies_remove"} <= names


def test_remove_docstring_names_the_codes_and_the_audit_event():
    doc = inspect.getdoc(workitem_dependencies_remove)
    assert "403" in doc and "404" in doc
    # a missing edge is 404, not a silent 204 — the doc says so, because the agent
    # reading it decides whether a retry makes sense
    assert "not a silent 204" in doc
    assert "dependency_removed" in doc
    assert "/api/v1/work-items/{id}/dependencies/{dependsOnId}" in doc


# ─── the parent advisory rides the existing warnings channel ─────────────────

def test_dependencies_add_passes_parent_warnings_through(api):
    api.return_value = {
        "workItemId": 124,
        "dependsOn": [{"itemId": 56, "status": "ready", "satisfied": False}],
        "campaignIds": [], "campaignBlockers": [],
        "warnings": [
            "EPIC_DEPENDENCY: item 56 looks like an epic — use after:<ref>",
            "PARENT_DEPENDENCY: item 124 now depends on its own parent 56 — WIKI4AI-268",
        ],
    }
    out = workitem_dependencies_add(124, [56])
    assert any(w.startswith("PARENT_DEPENDENCY:") for w in out["warnings"])
    assert any(w.startswith("EPIC_DEPENDENCY:") for w in out["warnings"])
