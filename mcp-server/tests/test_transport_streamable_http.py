"""WIKI4AI-154 — the card name `streamable-http` becomes a real transport mode.

The card (decision c1621/c1668, order D) asks for a Streamable HTTP transport
served at `/mcp`, ADITIVELY: `/sse` keeps behaving exactly as before, because
DSH clients are wired to it and their migration is not part of this card.

What WIKI4AI-256 already shipped, and what this card adds on top: 256 built the
`/mcp` endpoint under the mode name `http` (plus `both`). The card names the
transport `streamable-http` — the MCP-spec name, and fastmcp's own transport
literal. This file pins the remaining gaps:

  * `--transport streamable-http` parses (argparse choices), an invalid mode is
    still an argparse usage error (exit 2), and the alias builds the very app
    `http` builds — one endpoint, one code path, no drift between the names;
  * a real Streamable HTTP client (fastmcp `Client`, the transport the card
    names) completes the initialize handshake over `/mcp` and `tools/list`
    returns the same set of tools the SSE clients see — checked against
    `ci/compat/mcp-tools.json`, the snapshot that IS the SSE surface today;
  * the strict lane of the card: `/mcp` is gated by the same middleware as
    `/sse` and answers a missing or wrong token with the same 401 body — no
    anonymous exception on the new path;
  * the compose switch the card asks for: `MCP_TRANSPORT` in `.env`, default
    unchanged (`both`, the state 256 shipped), host port 8099 unchanged.

The client tests run the ASGI app in-process through an httpx ASGITransport —
no socket, in the convention of this suite. (SSE cannot be driven this way:
httpx buffers the response, so the long-lived `/sse` stream never arrives —
which is why the SSE side of the parity check is the snapshot, not a second
live client.)
"""

import asyncio
import json
import os

import httpx2  # the httpx flavor fastmcp 4.2.6 and mcp SDK 2.3.0 speak
import pytest
from fastmcp import Client
from fastmcp.client.transports import StreamableHttpTransport
from fastmcp.exceptions import MCPError
from starlette.testclient import TestClient

import mcp_server as ms

ACCESS_TOKEN = "test-access-token-0123456789"

INITIALIZE = {
    "jsonrpc": "2.0",
    "id": 1,
    "method": "initialize",
    "params": {
        "protocolVersion": "2024-11-05",
        "capabilities": {},
        "clientInfo": {"name": "wiki4ai-test", "version": "0"},
    },
}

TOOLS_LIST = {"jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": {}}

REPO_ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
SNAPSHOT_PATH = os.path.join(REPO_ROOT, "ci", "compat", "mcp-tools.json")


def _asgi_http_factory(app):
    """httpx client factory pinning the transport to the ASGI app itself.

    fastmcp's StreamableHttpTransport calls this with headers/auth/
    follow_redirects (and optionally timeout); the returned client talks to
    `app` in-process, so the whole MCP handshake runs without a socket.
    """

    def factory(headers=None, auth=None, follow_redirects=True, **kwargs):
        kwargs.setdefault("timeout", httpx2.Timeout(30.0, read=300.0))
        return httpx2.AsyncClient(
            transport=httpx2.ASGITransport(app=app),
            base_url="http://mcp.test",
            headers=headers or {},
            auth=auth,
            follow_redirects=follow_redirects,
            **kwargs,
        )

    return factory


def _streamable_tool_names(app, headers):
    """Drive a real Streamable HTTP client: connect (initialize handshake),
    then tools/list. Returns the tool names the client sees."""

    async def _go():
        # The session manager of the Streamable endpoint only runs inside the
        # app's lifespan — without this, requests hang (see build_asgi_app).
        async with app.router.lifespan_context(app):
            transport = StreamableHttpTransport(
                f"http://mcp.test{ms.HTTP_ENDPOINT_PATH}",
                headers=headers,
                httpx_client_factory=_asgi_http_factory(app),
            )
            async with Client(transport) as client:
                return sorted(tool.name for tool in await client.list_tools())

    return asyncio.run(_go())


class TestArgparseAcceptsTheCardName:
    """The CLI surface the card names, additive over the modes 256 shipped."""

    def test_streamable_http_is_a_transport_choice(self):
        args = ms.build_arg_parser().parse_args(["--transport", "streamable-http"])
        assert args.transport == "streamable-http"

    def test_existing_modes_still_parse(self):
        """Nothing was removed: stdio/sse/http/both parse exactly as before."""
        for mode in ("stdio", "sse", "http", "both"):
            args = ms.build_arg_parser().parse_args([f"--transport={mode}"])
            assert args.transport == mode

    def test_invalid_transport_choice_is_refused(self):
        """A typo stays an argparse usage error (exit 2), never a silent default."""
        with pytest.raises(SystemExit) as excinfo:
            ms.build_arg_parser().parse_args(["--transport", "streamable"])
        assert excinfo.value.code == 2

    def test_card_name_appears_in_help(self):
        assert "streamable-http" in ms.build_arg_parser().format_help()


class TestAliasBuildsTheSameApp:
    """`streamable-http` is an alias of `http`, not a third app."""

    def test_streamable_http_serves_only_the_mcp_endpoint(self):
        app = ms.build_asgi_app(ms.create_mcp_server(), "streamable-http")
        paths = [getattr(route, "path", None) for route in app.routes]
        assert paths == [ms.HTTP_ENDPOINT_PATH]
        assert "/sse" not in paths, (
            "režim streamable-http je ekvivalent `http` — /sse v ňom byť nemá; "
            "spolu ich dáva `both`, ten zostáva nedotknutý"
        )

    def test_cli_mode_builds_the_app_end_to_end(self):
        """The CLI value feeds build_asgi_app without extra translation."""
        args = ms.build_arg_parser().parse_args(["--transport", "streamable-http"])
        app = ms.build_asgi_app(ms.create_mcp_server(), args.transport)
        paths = [getattr(route, "path", None) for route in app.routes]
        assert paths == [ms.HTTP_ENDPOINT_PATH]


class TestStreamableClientHandshake:
    """A real Streamable HTTP client against the alias mode — the card's test 1."""

    def test_initialize_and_tools_list_over_streamable_http(self, monkeypatch):
        monkeypatch.setenv("MCP_JWT_TOKEN", ACCESS_TOKEN)
        app = ms.build_asgi_app(ms.create_mcp_server(), "streamable-http")
        names = _streamable_tool_names(app, {"Authorization": f"Bearer {ACCESS_TOKEN}"})
        assert "health_check" in names
        assert len(names) > 100, "handshake + tools/list must return the full surface"

    def test_tools_list_matches_the_sse_surface_snapshot(self, monkeypatch):
        """Same set of tools as SSE. The SSE surface is the contract committed in
        ci/compat/mcp-tools.json — the card pins that snapshot as unchanged, and
        both transports serve the same FastMCP instance, so equality against it
        is equality against what SSE clients see."""
        monkeypatch.setenv("MCP_JWT_TOKEN", ACCESS_TOKEN)
        with open(SNAPSHOT_PATH, encoding="utf-8") as handle:
            snapshot_names = {tool["name"] for tool in json.load(handle)["tools"]}
        app = ms.build_asgi_app(ms.create_mcp_server(), "streamable-http")
        names = set(_streamable_tool_names(app, {"Authorization": f"Bearer {ACCESS_TOKEN}"}))
        assert names == snapshot_names, (
            "tools/list cez streamable-http sa musí rovnať surface, ktorú vidia "
            "SSE klienti (snapshot ci/compat/mcp-tools.json)"
        )


class TestAuthParityWithSse:
    """The strict lane: the same middleware gates `/mcp` with the same answers.

    BearerAuthMiddleware is path-agnostic and `_http_middlewares()` wraps the
    whole app in every mode — these tests pin that the two paths cannot drift.
    """

    @pytest.fixture
    def gated_app(self, monkeypatch):
        monkeypatch.setenv("MCP_JWT_TOKEN", ACCESS_TOKEN)
        return ms.build_asgi_app(ms.create_mcp_server(), "both")

    def test_missing_token_same_status_and_body_on_both_paths(self, gated_app):
        with TestClient(gated_app) as client:
            on_mcp = client.post(ms.HTTP_ENDPOINT_PATH, json=TOOLS_LIST)
            on_sse = client.get("/sse", headers={"Accept": "text/event-stream"})
        assert on_mcp.status_code == on_sse.status_code == 401
        assert on_mcp.json() == on_sse.json(), (
            "rovnaká chyba znamená aj rovnaké telo — nie len rovnaký kód"
        )

    def test_wrong_token_same_status_and_body_on_both_paths(self, gated_app):
        """A wrong Bearer is rejected fail-closed identically on both paths
        (the backend whoami fallback is unreachable in tests → rejection)."""
        bad = {"Authorization": "Bearer not-the-access-credential"}
        with TestClient(gated_app) as client:
            on_mcp = client.post(ms.HTTP_ENDPOINT_PATH, json=TOOLS_LIST, headers=bad)
            on_sse = client.get("/sse", headers=dict(bad, Accept="text/event-stream"))
        assert on_mcp.status_code == on_sse.status_code == 401
        assert on_mcp.json() == on_sse.json()

    def test_valid_token_ok_on_mcp_in_alias_mode(self, monkeypatch):
        monkeypatch.setenv("MCP_JWT_TOKEN", ACCESS_TOKEN)
        app = ms.build_asgi_app(ms.create_mcp_server(), "streamable-http")
        headers = {
            "Authorization": f"Bearer {ACCESS_TOKEN}",
            "Accept": "application/json, text/event-stream",
        }
        with TestClient(app) as client:
            init = client.post(ms.HTTP_ENDPOINT_PATH, json=INITIALIZE, headers=headers)
            listed = client.post(ms.HTTP_ENDPOINT_PATH, json=TOOLS_LIST, headers=headers)
        assert init.status_code == 200
        assert listed.status_code == 200
        assert "health_check" in listed.text

    def test_streamable_client_without_token_cannot_initialize(self, monkeypatch):
        """Client-level view of the same gate: without the credential the
        handshake never completes — the 401 above is what it runs into."""
        monkeypatch.setenv("MCP_JWT_TOKEN", ACCESS_TOKEN)

        async def _go():
            app = ms.build_asgi_app(ms.create_mcp_server(), "streamable-http")
            async with app.router.lifespan_context(app):
                transport = StreamableHttpTransport(
                    f"http://mcp.test{ms.HTTP_ENDPOINT_PATH}",
                    httpx_client_factory=_asgi_http_factory(app),
                )
                async with Client(transport) as client:
                    await client.list_tools()

        # anyio's task group wraps the transport failure: the MCPError surfaces
        # as the group's sub-exception, not at the top level.
        with pytest.raises(BaseExceptionGroup) as excinfo:
            asyncio.run(_go())
        assert any(isinstance(exc, MCPError) for exc in excinfo.value.exceptions), (
            "bez prístupového tokenu sa handshake nesmie dokončiť — pod skupinou "
            "musí byť MCPError z 401 middlewareu"
        )


class TestComposeSwitch:
    """The deployment half of the card: an operator switch, default unchanged,
    host port 8099 unchanged."""

    @pytest.fixture
    def compose_text(self):
        with open(os.path.join(REPO_ROOT, "docker-compose.yml"), encoding="utf-8") as handle:
            return handle.read()

    def test_compose_transport_is_an_env_switch(self, compose_text):
        assert "--transport=${MCP_TRANSPORT:-both}" in compose_text, (
            "docker-compose má transport robiť prepínateľný cez MCP_TRANSPORT "
            "s defaultom both (súčasný stav z WIKI4AI-256)"
        )

    def test_compose_default_is_a_mode_the_server_accepts(self, compose_text):
        default = compose_text.split("${MCP_TRANSPORT:-", 1)[1].split("}", 1)[0]
        args = ms.build_arg_parser().parse_args([f"--transport={default}"])
        assert args.transport == "both", (
            "default compose príkazu sa touto kartou nemení — `both` ponecháva "
            "/sse aj /mcp; sse by /mcp z deployu ticho stiahlo"
        )

    def test_host_port_8099_unchanged(self, compose_text):
        assert '"8099:8095"' in compose_text, "mapovanie portu 8099:8095 karta nemení"
