"""
Tests for the Wiki4AI MCP project flow metrics tool (WIKI4AI-270).

What these tests are for
------------------------
Flow metrics is a pure read and the MCP layer must keep it that way, in the
shape the throughput tests established (WIKI4AI-247) plus the two local guards
the card asks for on this door:

- project_flow_metrics issues ONE GET and nothing else — no marker, no cursor,
  no fan-out; the three waits of the card are one call.
- project_id <= 0, a from_day/to_day that is none of the three spellings, and a
  group other than 'actor' are refused by the MCP layer BEFORE any request is
  sent, and the error names the parameter the caller used.
- the window is passed through verbatim as `from`/`to`; the Python parameter
  names (from_day/to_day) exist only because `from` is a keyword — the wire
  contract is the backend's. Only the named bounds travel as query: no group
  (the backend's default is the same word), no cursor, no page, no limit.
- backend errors (400/403/404) propagate unchanged — the same mapping the
  throughput tool has: _api_request raises MCPToolError with the backend's
  status, the tool neither rewrites the message nor retries.

Every test mocks mcp_server._api_request. No test opens a socket.
"""

import os
import sys
from unittest.mock import patch
from urllib.parse import parse_qs, urlsplit

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..'))

import mcp_server
from mcp_server import (
    MCPToolError,
    project_flow_metrics,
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
    "rows": [{"actorId": 3, "actorHandle": "m1",
              "claimToMergeSamples": 2, "claimToMergeMedianSeconds": 3600.0,
              "claimToMergeP90Seconds": 7200.0, "claimToMergeLateMirrorSamples": 1,
              "questionWaitSamples": 3, "questionWaitMedianSeconds": 900.0,
              "questionWaitP90Seconds": 1800.0, "questionWaitExpiredSamples": 1,
              "reviewWaitSamples": 2, "reviewWaitMedianSeconds": 600.0,
              "reviewWaitP90Seconds": 1200.0}],
    "totals": {"actorCount": 1,
               "claimToMergeSamples": 2, "claimToMergeMedianSeconds": 3600.0,
               "claimToMergeP90Seconds": 7200.0, "claimToMergeLateMirrorSamples": 1,
               "questionWaitSamples": 3, "questionWaitMedianSeconds": 900.0,
               "questionWaitP90Seconds": 1800.0, "questionWaitExpiredSamples": 1,
               "reviewWaitSamples": 2, "reviewWaitMedianSeconds": 600.0,
               "reviewWaitP90Seconds": 1200.0},
}


def test_project_flow_metrics_is_a_get_on_the_flow_metrics_path(api):
    api.return_value = SAMPLE
    result = project_flow_metrics(42, from_day="2026-11-21", to_day="2026-11-21")

    assert api.call_count == 1, (
        "one GET for all three metrics — no N+1 fan-out per metric")
    method, path = api.call_args.args[0], api.call_args.args[1]
    assert method == "GET", "flow metrics is read-only; the MCP layer must not POST"
    assert path.startswith("/v1/projects/42/flow-metrics")
    assert "from=2026-11-21" in path and "to=2026-11-21" in path
    assert result == SAMPLE


def test_default_window_and_group_send_no_query(api):
    api.return_value = SAMPLE
    project_flow_metrics(42)
    _, path = api.call_args.args[0], api.call_args.args[1]
    assert path == "/v1/projects/42/flow-metrics", (
        "no window and the default group mean 'no query at all' — the backend's "
        "defaults are the same words")


def test_only_named_query_parameters_are_sent(api):
    api.return_value = SAMPLE
    project_flow_metrics(42, from_day="2026-11-21", to_day="2026-11-22",
                         group="actor")
    _, path = api.call_args.args[0], api.call_args.args[1]
    query = parse_qs(urlsplit(path).query)
    assert set(query) == {"from", "to"}, (
        f"only the named bounds travel as query, got {sorted(query)} — no group "
        "(the default is the backend's word), no cursor, no page, no limit")


def test_non_positive_project_id_is_refused_before_any_request(api):
    for bad in (0, -1):
        with pytest.raises(MCPToolError) as err:
            project_flow_metrics(bad)
        assert "project_id" in str(err.value)
    api.assert_not_called()


def test_bad_from_day_is_refused_before_any_request_naming_the_parameter(api):
    for bad in ("yesterday", "2026-13-01", "21.11.2026", "2026-11-21T99:99"):
        with pytest.raises(MCPToolError) as err:
            project_flow_metrics(42, from_day=bad)
        message = str(err.value)
        assert "from_day" in message, f"the error must name the caller's parameter: {message}"
    api.assert_not_called()


def test_bad_to_day_is_refused_before_any_request_naming_the_parameter(api):
    with pytest.raises(MCPToolError) as err:
        project_flow_metrics(42, to_day="tomorrow")
    assert "to_day" in str(err.value)
    api.assert_not_called()


def test_the_three_window_spellings_are_accepted(api):
    """ISO date, naive date-time and offset/'Z' all pass the local guard (WIKI4AI-262)."""
    api.return_value = SAMPLE
    project_flow_metrics(42, from_day="2026-11-21",
                         to_day="2026-11-21T23:59:59")
    project_flow_metrics(42, from_day="2026-11-21T08:00:00+01:00",
                         to_day="2026-11-21T23:39:00Z")
    assert api.call_count == 2


def test_offset_and_z_window_bounds_survive_the_query_encoding(api):
    # WIKI4AI-262: the incident's caller fed the response's own zone-explicit
    # rendering back in. The MCP layer must not mangle it: urlencode escapes '+'
    # as %2B, so the backend's OffsetDateTime.parse sees the '+' it expects, and
    # 'Z' is an unreserved character that travels untouched.
    api.return_value = SAMPLE
    project_flow_metrics(42, from_day="2026-11-23T20:52:00+01:00",
                         to_day="2026-11-23T23:39:00Z")
    _, path = api.call_args.args[0], api.call_args.args[1]
    assert "from=2026-11-23T20%3A52%3A00%2B01%3A00" in path, path
    assert "to=2026-11-23T23%3A39%3A00Z" in path, path


def test_group_actor_is_accepted_and_not_sent(api):
    """'actor' is the only grouping there is; like throughput, the default is not sent."""
    api.return_value = SAMPLE
    project_flow_metrics(42, group="actor")
    _, path = api.call_args.args[0], api.call_args.args[1]
    assert "group" not in path, path


def test_other_group_is_refused_before_any_request_naming_the_parameter(api):
    for bad in ("day", "project", "actor " + "x"):
        with pytest.raises(MCPToolError) as err:
            project_flow_metrics(42, group=bad)
        message = str(err.value)
        assert "group" in message, f"the error must name the caller's parameter: {message}"
    api.assert_not_called()


@pytest.mark.parametrize("status_code", [400, 403, 404])
def test_backend_errors_propagate_unchanged(api, status_code):
    """The mapping is the throughput tool's: _api_request raises with the backend's
    status, the tool passes it through — no rewrite, no retry, no fallback."""
    api.side_effect = MCPToolError(f"backend says {status_code}", status_code=status_code)
    with pytest.raises(MCPToolError) as err:
        project_flow_metrics(42, from_day="2026-11-21")
    assert err.value.status_code == status_code
    assert "backend says" in err.value.message
    assert api.call_count == 1, "a refused read is not retried behind the caller's back"


def test_tool_is_registered():
    """The tool is registered in create_mcp_server() — the FastMCP 2.x registry."""
    mcp = mcp_server.create_mcp_server()
    manager = getattr(mcp, "_tool_manager", None)
    if manager is None:
        pytest.skip("FastMCP internals moved; registration is covered by test_mcp_server")
    names = {t.name for t in manager.list_tools()}
    assert "project_flow_metrics" in names
