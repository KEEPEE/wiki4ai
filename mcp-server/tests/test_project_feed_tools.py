"""
Tests for the Wiki4AI MCP project event feed tool (WIKI4AI-222).

What these tests are for
------------------------
The project feed is the observer's complement to the per-actor inbox, and the
MCP layer must keep the backend's contract intact:

- project_events issues a GET and nothing else — a GET never advances a cursor
  and the MCP layer must not smuggle a write in next to it.
- limit outside 1..50 is refused by the MCP layer BEFORE any request is sent
  (_api_request called zero times, asserted on the mock, never on real HTTP).
- an empty cursor is the first page, not an error, and is not sent at all.
- the cursor is passed back verbatim: the MCP layer never invents, decodes or
  edits one.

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
    project_events,
    set_base_url,
    set_jwt_token,
)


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


SAMPLE_FEED = {
    "items": [
        {"stream": "event", "id": 7, "workItemId": 11, "workItemTitle": "Feed item",
         "kind": "lease_expired", "actorHandle": "system/reaper",
         "subjectActorId": 3, "subjectActorHandle": "watchdog",
         "fromStatus": "claimed", "toStatus": "ready",
         "createdAt": "2026-11-21T12:00:00", "createdAtUtc": "2026-11-21T12:00:00Z"},
        {"stream": "comment", "id": 4, "workItemId": 12, "workItemTitle": "Handoff item",
         "kind": "handoff", "actorHandle": "planner", "toHandle": "watchdog",
         "body": "please take this one",
         "createdAt": "2026-11-21T12:05:00", "createdAtUtc": "2026-11-21T12:05:00Z"},
    ],
    "nextCursor": "ZXZlbnQ6Nyxjb21tZW50OjQ",
    "limit": 50,
    "totalElements": 2,
}


# ─── project_events: the read path ───────────────────────────────────────────

def test_project_events_is_a_get_on_the_feed_path(api):
    api.return_value = SAMPLE_FEED
    result = project_events(42)

    assert api.call_count == 1
    method, path = api.call_args.args[0], api.call_args.args[1]
    assert method == "GET", "the feed is read-only; the MCP layer must not POST"
    assert path.startswith("/v1/projects/42/events"), path
    assert result == SAMPLE_FEED


def test_cursor_is_returned_verbatim_and_sent_back_unchanged(api):
    api.return_value = SAMPLE_FEED
    page1 = project_events(42)
    cursor = page1["nextCursor"]

    project_events(42, cursor=cursor)
    path = api.call_args.args[1]
    assert "cursor=" + cursor in path, "the cursor must travel back unedited"


def test_empty_cursor_is_the_first_page_and_is_not_sent(api):
    api.return_value = SAMPLE_FEED
    project_events(42, cursor="")
    path = api.call_args.args[1]
    assert "cursor" not in path


def test_limit_is_sent_when_valid(api):
    api.return_value = SAMPLE_FEED
    project_events(42, limit=10)
    assert "limit=10" in api.call_args.args[1]


@pytest.mark.parametrize("bad_limit", [0, -1, 51, 1000, "many"])
def test_bad_limit_is_refused_before_any_request(api, bad_limit):
    with pytest.raises(MCPToolError) as exc:
        project_events(42, limit=bad_limit)
    assert "limit" in str(exc.value)
    api.assert_not_called()


@pytest.mark.parametrize("bad_id", [0, -3])
def test_bad_project_id_is_refused_before_any_request(api, bad_id):
    with pytest.raises(MCPToolError):
        project_events(bad_id)
    api.assert_not_called()


# ─── Registration and docstrings ─────────────────────────────────────────────

def test_project_events_is_registered_in_tools_list():
    server = create_mcp_server()
    names = {tool.name for tool in asyncio.run(server.list_tools())}
    assert "project_events" in names


def test_project_events_has_a_docstring_with_error_codes():
    docstring = inspect.getdoc(mcp_server.project_events) or ""
    assert docstring.strip()
    assert any(code in docstring for code in ("400", "403", "404"))


def test_project_events_docstring_names_the_reaper_actor_the_backend_emits():
    docstring = inspect.getdoc(mcp_server.project_events) or ""
    assert "system/reaper" in docstring, (
        "the AC of WIKI4AI-222 is the reaper named as an actor; the tool that"
        " surfaces it must say so"
    )
