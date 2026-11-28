"""Tests for the MCP tools of WIKI4AI-228 (role aliases, escalation policy).

What is being protected here
----------------------------
The backend already refuses the wrong thing. These tests are about what the MCP
layer adds, because an agent reads the tool surface, not the Java:

1. **An alias is a name, not a capability (D-97).** The tool must send the alias
   as its own field and must not pretend to change a role. The docstring — which
   becomes the tool description the agent sees — has to say so.
2. **The escalation policy cannot designate a director.** Not "silently ignored":
   the parameter does not exist. A test asserts the signature, so adding such a
   parameter is a deliberate edit to a test that explains why it is wrong.
3. **Local refusals happen before the network.** A typo'd alias costs no request
   and the message lists the allowed values, so the agent can correct itself in
   one round instead of guessing.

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
    project_actor_set_alias,
    project_escalation_policy_get,
    project_escalation_policy_update,
    set_base_url,
    set_jwt_token,
)


NEW_TOOLS = [
    "project_actor_set_alias",
    "project_escalation_policy_get",
    "project_escalation_policy_update",
]

ALIASES = ("owner", "director", "manager", "worker", "reviewer", "observer")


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


# ─── alias: the shape D-97 promised ─────────────────────────────────────────

def test_alias_goes_as_its_own_field_never_as_role(api):
    api.return_value = {"id": 11, "projectId": 1, "actorId": 7, "role": "worker",
                        "roleAlias": "reviewer"}

    project_actor_set_alias(1, 7, "reviewer")

    method, path, body = api.call_args.args
    assert method == "PUT"
    assert path == "/v1/projects/1/actors/7/alias"
    # 'role' nie je v tele: alias je meno navyše, nie prepísanie stropu.
    assert body == {"roleAlias": "reviewer"}
    assert "role" not in body


def test_alias_is_case_insensitive_and_trimmed(api):
    api.return_value = {}
    project_actor_set_alias(1, 7, "  Director ")
    assert api.call_args.args[2] == {"roleAlias": "director"}


@pytest.mark.parametrize("blank", [None, "", "   "])
def test_clearing_the_alias_is_a_real_operation(api, blank):
    """Presun aliasu je dvojkrok a mazanie je jeho prvá polovica — nie 400."""
    api.return_value = {}
    project_actor_set_alias(1, 7, blank)
    assert api.call_args.args[2] == {"roleAlias": None}


def test_unknown_alias_refused_before_any_request(api):
    with pytest.raises(MCPToolError) as exc:
        project_actor_set_alias(1, 7, "boss")

    assert exc.value.status_code == 400
    # Agent sa musí vedieť opraviť v jednom kole: slovná zásoba je v správe.
    for alias in ALIASES:
        assert alias in exc.value.message
    assert api.call_count == 0


@pytest.mark.parametrize("bad", [None, 0, -3, "abc"])
def test_ids_are_refused_locally(api, bad):
    with pytest.raises(MCPToolError) as exc:
        project_actor_set_alias(bad if not isinstance(bad, str) else 1,
                                bad if isinstance(bad, str) else 7)
    assert exc.value.status_code == 400
    assert api.call_count == 0


def test_conflict_keeps_the_holders_name_reachable(api):
    """409 from the backend names the current holder; the MCP layer must not blur it."""
    api.side_effect = MCPToolError(
        "409 — Actor 9 already holds the alias 'director' in project 1.", status_code=409)

    with pytest.raises(MCPToolError) as exc:
        project_actor_set_alias(1, 7, "director")
    assert "Actor 9" in exc.value.message


# ─── escalation policy: the director is not settable ────────────────────────

def test_policy_update_has_no_director_parameter_at_all():
    """D-97: riaditeľa určuje alias 'director'; politika je zrkadlo.

    Nie je to tak, že by parameter bol ignorovaný — ten parameter neexistuje.
    Pridať ho znamená upraviť test, ktorý vysvetľuje, prečo je to zle.
    """
    params = inspect.signature(project_escalation_policy_update).parameters
    for forbidden in ("director_actor_id", "directorActorId", "director"):
        assert forbidden not in params


def test_empty_change_refused_before_any_request(api):
    with pytest.raises(MCPToolError) as exc:
        project_escalation_policy_update(1)
    assert exc.value.status_code == 400
    # Správa ukazuje na správny nástroj, nie len povedzme „zle“.
    assert "project_actor_set_alias" in exc.value.message
    assert api.call_count == 0


def test_omitted_fields_stay_omitted(api):
    """null = maže, vynechané = nemení — MCP vrstva to nesmie zmiešať."""
    api.return_value = {}
    project_escalation_policy_update(1, reserved_categories=["money"])
    body = api.call_args.args[2]
    assert body == {"reservedCategories": ["money"]}

    api.reset_mock()
    project_escalation_policy_update(1, reserved_categories=[])
    assert api.call_args.args[2] == {"reservedCategories": []}


def test_policy_get_reads_and_writes_nothing(api):
    api.return_value = {"projectId": 1, "reservedCategories": ["money"]}
    project_escalation_policy_get(1)
    assert api.call_args.args[0] == "GET"
    assert len(api.call_args.args) == 2  # žiadne telo


# ─── registration and the text an agent actually reads ──────────────────────

def test_tools_are_registered_in_tools_list():
    server = create_mcp_server()
    names = {tool.name for tool in asyncio.run(server.list_tools())}
    for name in NEW_TOOLS:
        assert name in names, f"{name} is missing from the MCP tools list"


@pytest.mark.parametrize("tool_name", NEW_TOOLS)
def test_every_tool_documents_its_error_codes(tool_name):
    doc = inspect.getdoc(getattr(mcp_server, tool_name)) or ""
    documented = [code for code in ("400", "403", "404", "409") if code in doc]
    assert documented, f"{tool_name} documents none of 400/403/404/409"


def test_alias_tool_docstring_says_an_alias_is_not_a_capability():
    """D-97 sa pre agenta rozhoduje vo chvíli, keď číta popis nástroja."""
    doc = (inspect.getdoc(project_actor_set_alias) or "").lower()
    assert "never a capability" in doc or "not a capability" in doc
    assert "rolealias" in doc


def test_policy_update_docstring_points_at_the_alias_instead_of_a_director_field():
    doc = inspect.getdoc(project_escalation_policy_update) or ""
    assert "project_actor_set_alias" in doc
