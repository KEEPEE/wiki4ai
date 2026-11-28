"""
Tests for the WIKI4AI-148 vault read audit tool, client method and CLI command.

What these tests are for
------------------------
The endpoint exists precisely so that vault-granted agents CANNOT read the log of
their own reads (WIKI4AI-264 wrote the rows; WIKI4AI-148 opens them to admins
only). The MCP layer must not undo that on the way out:

1. the tool calls the FLAT path /v1/vault-read-audit — never a path under
   /v1/vault/**, where the backend's first-match-wins vault matcher would admit
   vault-granted tokens (the trap the card names);
2. filters travel under the query names the snapshot declares
   (actorId, entryId, granted, operation, page, size) — a renamed query
   parameter silently becomes a different operation;
3. a non-positive id is refused by the MCP layer before any request is sent;
4. the published description carries the access rule in prose an agent reads
   BEFORE calling: 403, admin, and the vault grant that does not suffice;
5. the CLI command and the python client method hit the same path — parity is
   a ratchet (D-100), and the echo harness only proves the sets match, not that
   the filters arrive spelled as the backend expects.

Every test mocks the transport. No test opens a socket.
"""

import asyncio
import json
import os
import sys
import urllib.request
from unittest.mock import patch

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..'))

import mcp_server
import wiki4ai_cli
import wiki4ai_client
from mcp_server import MCPToolError, create_mcp_server, vault_read_audit


# ─── the tool: path and query, asserted on the wire shape ────────────────────

def test_tool_is_registered():
    server = create_mcp_server()
    names = {tool.name for tool in asyncio.run(server.list_tools())}
    assert "vault_read_audit" in names


def test_no_filters_call_the_flat_path_with_no_query():
    with patch.object(mcp_server, "_api_request") as api:
        api.return_value = {"content": []}
        vault_read_audit()
    api.assert_called_once_with("GET", "/v1/vault-read-audit")


def test_filters_travel_as_the_query_names_the_snapshot_declares():
    with patch.object(mcp_server, "_api_request") as api:
        api.return_value = {"content": []}
        vault_read_audit(actor_id=7, entry_id=4711, granted=False,
                         operation="search", page=2, size=10)
    method, path = api.call_args.args
    assert method == "GET"
    base, query = path.split("?", 1)
    assert base == "/v1/vault-read-audit"
    pairs = dict(p.split("=", 1) for p in query.split("&"))
    assert pairs == {"actorId": "7", "entryId": "4711", "granted": "False",
                     "operation": "search", "page": "2", "size": "10"}


def test_the_tool_never_walks_under_the_vault_matcher():
    """The trap in one assertion: no argument combination may produce /v1/vault/..."""
    with patch.object(mcp_server, "_api_request") as api:
        api.return_value = {"content": []}
        vault_read_audit(actor_id=1, entry_id=1, granted=True,
                         operation="detail", page=0, size=1)
    path = api.call_args.args[1]
    assert not path.startswith("/v1/vault/"), (
        f"path {path!r} falls under the vault matcher — first-match-wins would "
        "admit vault-granted agent tokens to the audit of their own reads")


@pytest.mark.parametrize("kwargs", [
    {"actor_id": 0},
    {"actor_id": -3},
    {"entry_id": 0},
    {"entry_id": -1},
])
def test_non_positive_ids_are_refused_before_any_request(kwargs):
    with patch.object(mcp_server, "_api_request") as api:
        with pytest.raises(MCPToolError) as err:
            vault_read_audit(**kwargs)
        api.assert_not_called()
    assert "positive integer" in str(err.value)


def test_published_description_carries_the_access_rule_in_prose():
    """FastMCP publishes only the prose before Args: — the trap must be in it."""
    server = create_mcp_server()
    descriptions = {t.name: (t.description or "")
                    for t in asyncio.run(server.list_tools())}
    description = descriptions["vault_read_audit"]
    assert "403" in description
    assert "admin" in description.lower()
    assert "vault:read" in description, (
        "the description must name the grant that does NOT suffice — an agent "
        "with vault:read deciding to read the audit needs to learn it before "
        "the call, not from a bare 403 after it")


# ─── python client: same path, same names ────────────────────────────────────

def test_client_method_hits_the_flat_path_with_declared_names():
    calls = []

    def transport(method, path, body, accept):
        calls.append((method, path))
        return {"content": []}

    client = wiki4ai_client.CoordinationClient(transport=transport)
    client.vault_read_audit(actor_id=7, entry_id=4711, granted="false",
                            operation="list", page=1, size=5)
    assert calls == [("GET", "/v1/vault-read-audit"
                               "?actorId=7&entryId=4711&granted=false"
                               "&operation=list&page=1&size=5")]


def test_client_method_without_filters_sends_no_query():
    calls = []

    def transport(method, path, body, accept):
        calls.append((method, path))
        return {"content": []}

    client = wiki4ai_client.CoordinationClient(transport=transport)
    client.vault_read_audit()
    assert calls == [("GET", "/v1/vault-read-audit")]


# ─── CLI: the command exists and reaches the same wire shape ─────────────────

class _FakeResponse:
    def read(self):
        return b"{}"

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        return False


def test_cli_command_reaches_the_flat_path(monkeypatch):
    seen = []

    def fake_urlopen(request, timeout=None):
        seen.append((request.get_method(), request.full_url))
        return _FakeResponse()

    monkeypatch.setattr(urllib.request, "urlopen", fake_urlopen)
    monkeypatch.setenv("WIKI4AI_TOKEN", "smoke-token-not-real")
    monkeypatch.setenv("WIKI4AI_BASE_URL", "http://smoke.invalid/api")

    rc = wiki4ai_cli.main([
        "vault-read-audit", "--actor", "7", "--entry", "4711",
        "--granted", "false", "--operation", "list", "--page", "1", "--size", "5",
    ])
    assert rc == 0
    assert len(seen) == 1
    method, url = seen[0]
    assert method == "GET"
    assert url == ("http://smoke.invalid/api/v1/vault-read-audit"
                   "?actorId=7&entryId=4711&granted=false"
                   "&operation=list&page=1&size=5")


def test_cli_granted_rejects_a_value_that_is_not_true_or_false():
    """argparse choices refuse before the request — the backend's 400 wording
    is about the query value; the CLI refuses the flag value up front."""
    with pytest.raises(SystemExit) as exit_info:
        wiki4ai_cli.main(["vault-read-audit", "--granted", "maybe"])
    assert exit_info.value.code != 0
