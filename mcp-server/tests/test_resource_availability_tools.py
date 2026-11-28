"""
Tests for the WIKI4AI-251 MR1 availability MCP tools.

What these tests are for
------------------------
The REST layer computes the schedule; the MCP layer's job is to not corrupt it on
the way through, and three specific things are easy to get wrong:

1. **The keyword workaround must not leak onto the wire.** `from` is a Python
   keyword, so the tool parameters are named `from_time`. If the tool sent
   `{"from_time": ...}` the backend would answer 400 "needs an end" and an agent
   would read that as "my request was wrong" rather than "the tool is broken".
   The body keys on the wire are `from` / `to`.
2. **`to` and `until` are one field.** Two different values is a caller holding
   two answers to one question; the tool refuses locally instead of picking one,
   and the refusal happens before any request is sent.
3. **`scheduled_off` is not `offline`.** The tool docstring is the only place an
   agent reads that distinction, so it is asserted here as text: the schedule
   tool's description says the state is derived and MR1 measures nothing.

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
    resource_availability_get,
    resource_availability_set,
    resource_override_add,
    resource_schedule,
    set_base_url,
    set_jwt_token,
)

AVAILABILITY_TOOLS = [
    "resource_availability_get",
    "resource_availability_set",
    "resource_override_add",
    "resource_schedule",
]


@pytest.fixture(autouse=True)
def reset_connection_state():
    set_base_url("http://localhost:8080/api")
    set_jwt_token(None)
    yield


@pytest.fixture
def api():
    """Patch _api_request so no test can reach a real server."""
    with patch("mcp_server._api_request") as mock:
        mock.return_value = {}
        yield mock


def _called(api):
    """(METHOD, path, body) of the single request the tool made."""
    assert api.call_count == 1, f"expected exactly one API call, got {api.call_count}"
    args = api.call_args.args
    return args[0], args[1], (args[2] if len(args) > 2 else None)


# ─── The four tools exist and are registered ─────────────────────────────────

def test_availability_tools_are_registered_in_tools_list():
    """An operation the agent cannot see is an operation that does not exist."""
    server = create_mcp_server()
    names = {tool.name for tool in asyncio.run(server.list_tools())}
    for name in AVAILABILITY_TOOLS:
        assert name in names, f"{name} is missing from the MCP tools list"


@pytest.mark.parametrize("tool_name", AVAILABILITY_TOOLS)
def test_every_availability_tool_documents_its_error_codes(tool_name):
    docstring = inspect.getdoc(getattr(mcp_server, tool_name)) or ""
    documented = [code for code in ("400", "403", "404") if code in docstring]
    assert documented, f"{tool_name} documents none of 400/403/404"


# ─── resource_availability_get ───────────────────────────────────────────────

def test_availability_get_addresses_the_key_not_the_id(api):
    resource_availability_get("gpu-box-01")
    method, path, body = _called(api)
    assert method == "GET"
    assert path == "/v1/resources/gpu-box-01/availability"
    assert body is None


def test_availability_get_refuses_blank_key_before_any_request(api):
    with pytest.raises(MCPToolError) as exc:
        resource_availability_get("   ")
    assert exc.value.status_code == 400
    assert api.call_count == 0


def test_availability_get_escapes_a_key_that_would_forge_a_path(api):
    resource_availability_get("a/b")
    _, path, _ = _called(api)
    assert "%2F" in path and "a/b" not in path


# ─── resource_availability_set ───────────────────────────────────────────────

def test_availability_set_sends_from_and_to_not_from_time(api):
    """The Python-keyword rename is a signature detail; the wire format is the API's."""
    resource_availability_set("gpu", days="Mon-Fri", from_time="07:00", to_time="21:30",
                              tz="Europe/Bratislava")
    method, path, body = _called(api)
    assert method == "PUT"
    assert path == "/v1/resources/gpu/availability"
    assert body == {"days": "Mon-Fri", "from": "07:00", "to": "21:30",
                    "tz": "Europe/Bratislava"}
    assert "from_time" not in body and "to_time" not in body


def test_availability_set_omits_tz_so_the_backend_applies_its_default(api):
    resource_availability_set("gpu", days="Sat,Sun", from_time="08:00", to_time="18:00")
    _, _, body = _called(api)
    assert "tz" not in body


@pytest.mark.parametrize("kwargs", [
    {"days": "", "from_time": "07:00", "to_time": "21:30"},
    {"days": None, "from_time": "07:00", "to_time": "21:30"},
    {"days": "Mon-Fri", "from_time": "", "to_time": "21:30"},
    {"days": "Mon-Fri", "from_time": "07:00", "to_time": None},
])
def test_availability_set_refuses_an_incomplete_window_before_any_request(api, kwargs):
    """PUT replaces the whole window, so a half-window is never sent as a guess."""
    with pytest.raises(MCPToolError) as exc:
        resource_availability_set("gpu", **kwargs)
    assert exc.value.status_code == 400
    assert api.call_count == 0


# ─── resource_override_add ───────────────────────────────────────────────────

def test_override_add_sends_an_absolute_window_with_body_key_from(api):
    resource_override_add("gpu", mode="on", to="2026-11-25T23:00:00+01:00",
                          from_time="2026-11-25T18:00:00+01:00",
                          note="dnes do 23:00")
    method, path, body = _called(api)
    assert method == "POST"
    assert path == "/v1/resources/gpu/override"
    assert body == {"mode": "on",
                    "to": "2026-11-25T23:00:00+01:00",
                    "from": "2026-11-25T18:00:00+01:00",
                    "note": "dnes do 23:00"}


def test_override_add_until_is_the_same_field_as_to(api):
    resource_override_add("gpu", "off", until="2026-11-25T23:00:00+01:00")
    _, _, body = _called(api)
    assert body == {"mode": "off", "to": "2026-11-25T23:00:00+01:00"}
    assert "until" not in body


def test_override_add_allows_to_and_until_when_they_agree(api):
    resource_override_add("gpu", "on", to="2026-11-25T23:00:00Z", until="2026-11-25T23:00:00Z")
    _, _, body = _called(api)
    assert body == {"mode": "on", "to": "2026-11-25T23:00:00Z"}


def test_override_add_refuses_two_different_ends_before_any_request(api):
    """Two values for one field is a caller contradiction, not a precedence to guess."""
    with pytest.raises(MCPToolError) as exc:
        resource_override_add("gpu", "on", to="2026-11-25T23:00:00Z",
                              until="2026-11-26T06:00:00Z")
    assert exc.value.status_code == 400
    assert "same field" in str(exc.value)
    assert api.call_count == 0


def test_override_add_requires_an_end_before_any_request(api):
    with pytest.raises(MCPToolError) as exc:
        resource_override_add("gpu", "on", note="nejaka vylepsovaacka")
    assert exc.value.status_code == 400
    assert "needs an end" in str(exc.value)
    assert api.call_count == 0


# ─── mode: the direction of the exception, and it has to be said ─────────────

def test_mode_is_a_required_parameter_of_the_tool(api):
    """`mode` has no default, in the signature and not just in the docstring.

    The REST request DTO requires it and the CLI marks --mode required, so a tool
    signature that defaulted it would be the one place in the stack where an exception
    could be created without a direction — and the direction that a silent default gets
    to invent is 'on', which is the one that lies about a resource being up.
    """
    signature = inspect.signature(resource_override_add)
    assert signature.parameters["mode"].default is inspect.Parameter.empty


def test_override_add_refuses_an_unknown_mode_before_any_request(api):
    with pytest.raises(MCPToolError) as exc:
        resource_override_add("gpu", "paused", to="2026-12-01T00:00:00Z")
    assert exc.value.status_code == 400
    assert "not an override mode" in str(exc.value)
    assert "'on'" in str(exc.value) and "'off'" in str(exc.value)
    assert api.call_count == 0


def test_override_add_refuses_a_blank_mode_before_any_request(api):
    with pytest.raises(MCPToolError) as exc:
        resource_override_add("gpu", "  ", to="2026-12-01T00:00:00Z")
    assert exc.value.status_code == 400
    assert "mode is required" in str(exc.value)
    assert api.call_count == 0


def test_override_add_sends_the_mode_it_was_given_canonical(api):
    """Case-insensitive on the way in, lowercase on the wire — same as the backend."""
    resource_override_add("gpu", "OFF", to="2026-12-01T00:00:00Z")
    _, _, body = _called(api)
    assert body == {"mode": "off", "to": "2026-12-01T00:00:00Z"}


# ─── resource_schedule ───────────────────────────────────────────────────────

def test_schedule_sends_transitions_as_a_query_parameter(api):
    resource_schedule("gpu", transitions=3)
    method, path, _ = _called(api)
    assert method == "GET"
    assert path == "/v1/resources/gpu/schedule/next?transitions=3"


def test_schedule_without_transitions_sends_no_query_at_all(api):
    """No query means the backend's default (7), not a number invented here."""
    resource_schedule("gpu")
    _, path, _ = _called(api)
    assert path == "/v1/resources/gpu/schedule/next"


@pytest.mark.parametrize("value", [0, 21, -1, "abc", 3.5])
def test_schedule_refuses_out_of_range_transitions_before_any_request(api, value):
    with pytest.raises(MCPToolError) as exc:
        resource_schedule("gpu", transitions=value)
    assert exc.value.status_code == 400
    assert api.call_count == 0


def test_schedule_accepts_a_numeric_string_and_sends_an_integer(api):
    resource_schedule("gpu", transitions="5")
    _, path, _ = _called(api)
    assert path == "/v1/resources/gpu/schedule/next?transitions=5"


# ─── The distinction the whole story turns on ────────────────────────────────

def test_schedule_docstring_says_scheduled_off_is_not_offline():
    """An agent reads the tool description, not the Java source.

    MR1 never switches a host and never probes one. If the description lets an
    agent read `scheduled_off` as `offline`, the schedule becomes a false alarm.
    """
    doc = resource_schedule.__doc__
    assert "NOT 'offline'" in doc
    assert "MR1 measures nothing" in doc
    assert "not_configured" in doc


def test_schedule_docstring_names_the_state_dictionary_and_the_path():
    """The four words are the contract an agent branches on.

    A tool description that says only "state" leaves the agent guessing the
    vocabulary; a description naming the old window words sends it branching on
    strings the server no longer sends. Both are pinned here, together with the
    path the tool actually calls.
    """
    doc = resource_schedule.__doc__
    for word in ("'available'", "'scheduled_off'", "'override_on'", "'override_off'"):
        assert word in doc
    assert "GET /api/v1/resources/{key}/schedule/next" in doc
    assert "in_window" not in doc and "out_of_window" not in doc


def test_availability_get_docstring_says_no_schedule_is_not_never_available():
    doc = resource_availability_get.__doc__
    assert "available around the clock" in doc


def test_availability_set_docstring_names_the_admin_requirement():
    doc = resource_availability_set.__doc__
    assert "Admin only" in doc


def test_override_add_docstring_says_the_window_expires_on_its_own():
    doc = resource_override_add.__doc__
    assert "expires on" in doc


def test_override_add_docstring_says_mode_is_the_direction_and_has_no_default():
    """An agent decides what to pass from this text and from nothing else.

    'mode' is the one field the tool will not fill in, so the description has to name
    both values, say which one each is, and say plainly that there is no default —
    otherwise the most likely reading is that omitting it is harmless.
    """
    doc = resource_override_add.__doc__
    assert "mode='on'" in doc and "mode='off'" in doc
    assert "required" in doc
    assert "no default" in doc
    # The old spelling is gone from the tool's own vocabulary.
    assert "state='open'" not in doc and "state='closed'" not in doc
