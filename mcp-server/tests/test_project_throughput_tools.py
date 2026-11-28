"""
Tests for the Wiki4AI MCP project throughput tool (WIKI4AI-247).

What these tests are for
------------------------
Throughput is a pure read and the MCP layer must keep it that way:

- project_throughput issues a GET and nothing else — no marker, no cursor,
  nothing to advance; the daily report of the card's AC is one call.
- project_id <= 0 is refused by the MCP layer BEFORE any request is sent.
- the window is passed through verbatim as `from`/`to`; the Python parameter
  names (from_day/to_day) exist only because `from` is a keyword — the wire
  contract is the backend's.
- the default group 'actor' is not sent at all: the backend's default is the
  same word, and a tool that sends nothing gets the same answer.

Every test mocks mcp_server._api_request. No test opens a socket.
"""

import os
import sys
from unittest.mock import patch

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..'))

import mcp_server
from mcp_server import (
    MCPToolError,
    project_throughput,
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


SAMPLE = {
    "projectId": 42, "from": "2026-11-21T00:00:00", "to": "2026-11-21T23:59:59",
    "group": "actor",
    "rows": [{"actorId": 3, "actorHandle": "m1", "closedItems": 2, "mergedMrs": 4,
              "mergedMrsAuthored": 1, "mergedMrsLateMirror": 1,
              "claimToDoneSamples": 2, "claimToDoneReliableSamples": 2,
              "claimToDoneUnreliableSamples": 0, "claimToDoneMedianSeconds": 900.0,
              "activeSeconds": 1800.0, "availableSeconds": 43200.0,
              "idleSeconds": 41399.0, "offlineSeconds": 42599.0}],
    "totals": {"actorCount": 1, "closedItems": 2, "mergedMrs": 4,
               "mergedMrsAuthored": 1, "mergedMrsLateMirror": 1,
               "claimToDoneSamples": 2, "claimToDoneReliableSamples": 2,
               "claimToDoneUnreliableSamples": 0, "claimToDoneMedianSeconds": 900.0,
               "idleSeconds": 41399.0, "offlineSeconds": 42599.0},
}


def test_project_throughput_is_a_get_on_the_throughput_path(api):
    api.return_value = SAMPLE
    result = project_throughput(42, from_day="2026-11-21", to_day="2026-11-21")

    assert api.call_count == 1
    method, path = api.call_args.args[0], api.call_args.args[1]
    assert method == "GET", "throughput is read-only; the MCP layer must not POST"
    assert path.startswith("/v1/projects/42/throughput")
    assert "from=2026-11-21" in path and "to=2026-11-21" in path
    assert result == SAMPLE


def test_default_window_and_group_send_no_query(api):
    api.return_value = SAMPLE
    project_throughput(42)
    _, path = api.call_args.args[0], api.call_args.args[1]
    assert path == "/v1/projects/42/throughput", (
        "no window and the default group mean 'no query at all' — the backend's "
        "defaults are the same words")


def test_non_positive_project_id_is_refused_before_any_request(api):
    for bad in (0, -1):
        with pytest.raises(MCPToolError):
            project_throughput(bad)
    api.assert_not_called()


def test_non_default_group_is_passed_through(api):
    api.return_value = SAMPLE
    project_throughput(42, group="day")
    _, path = api.call_args.args[0], api.call_args.args[1]
    assert "group=day" in path, "an explicit group is the caller's request, verbatim"


def test_offset_and_z_window_bounds_survive_the_query_encoding(api):
    # WIKI4AI-262: the incident's caller fed the response's own zone-explicit
    # rendering back in. The MCP layer must not mangle it: urlencode escapes '+'
    # as %2B, so the backend's OffsetDateTime.parse sees the '+' it expects, and
    # 'Z' is an unreserved character that travels untouched.
    api.return_value = SAMPLE
    project_throughput(42, from_day="2026-11-23T20:52:00+01:00",
                       to_day="2026-11-23T23:39:00Z")
    _, path = api.call_args.args[0], api.call_args.args[1]
    assert "from=2026-11-23T20%3A52%3A00%2B01%3A00" in path, path
    assert "to=2026-11-23T23%3A39%3A00Z" in path, path


def test_tool_is_registered():
    """The tool is registered in create_mcp_server() — the FastMCP 2.x registry."""
    mcp = mcp_server.create_mcp_server()
    manager = getattr(mcp, "_tool_manager", None)
    if manager is None:
        pytest.skip("FastMCP internals moved; registration is covered by test_mcp_server")
    names = {t.name for t in manager.list_tools()}
    assert "project_throughput" in names
