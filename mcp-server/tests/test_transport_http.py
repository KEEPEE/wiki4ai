"""WIKI4AI-256 — the Streamable HTTP endpoint must not depend on a session.

The bug, in the order it happens: SSE mints a session id when the client opens
`GET /sse` and keeps it only in the memory of the running process. A container
restart therefore invalidates every connected client at once, and `mcp-remote`
does not recover — it keeps POSTing the dead id and answers
`-32001 … Could not find session` until the whole DSH container is restarted,
which is a heavier hammer than the deploy that caused it.

What is checked here is the part that can be checked in-process, without a
socket (the convention of this test suite):

  * the Streamable endpoint mints **no session id at all**, so there is nothing
    for a restart to invalidate;
  * a request that arrives carrying a **dead** session id is answered normally
    — that request is exactly what the production failure was;
  * the new `/mcp` endpoint is gated by the same Bearer credential as `/sse`,
    in every mode. The second point is not decoration: while this file was
    being written, `both` mode served `/mcp` unauthenticated, because merging
    the routes of two apps copies routes only and silently drops the middleware
    each app carries. See `build_asgi_app`.

The end-to-end half of the proof — a real long-lived `mcp-remote` process
against a server that is killed and started again — was measured by hand, not
assumed: over SSE it dies with the production error, over Streamable HTTP it
answers the next request correctly. It cannot run in CI without opening a
socket, so it is recorded in the MR and in the MCP docs instead.
"""

import os
import re

import pytest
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


def _paths(app):
    return [getattr(route, "path", None) for route in app.routes]


@pytest.fixture
def headers(monkeypatch):
    """Bearer headers with MCP_JWT_TOKEN pinned, so the credential check is
    deterministic whatever the CI environment happens to carry."""
    monkeypatch.setenv("MCP_JWT_TOKEN", ACCESS_TOKEN)
    return {
        "Authorization": f"Bearer {ACCESS_TOKEN}",
        "Accept": "application/json, text/event-stream",
    }


class TestRoutesPerMode:
    """The endpoint set each mode exposes — SSE must survive the addition."""

    def test_both_keeps_sse_and_adds_mcp(self):
        paths = _paths(ms.build_asgi_app(ms.create_mcp_server(), "both"))
        assert "/sse" in paths, "režim `both` musí ponechať /sse — existujúci klienti"
        assert "/messages" in paths, "režim `both` musí ponechať /messages"
        assert ms.HTTP_ENDPOINT_PATH in paths, "režim `both` musí pridať /mcp"

    def test_sse_mode_is_unchanged(self):
        paths = _paths(ms.build_asgi_app(ms.create_mcp_server(), "sse"))
        assert "/sse" in paths and "/messages" in paths
        assert ms.HTTP_ENDPOINT_PATH not in paths, (
            "`sse` je režim pre návrat k starému správaniu — nová endpoint v ňom "
            "byť nemá, inak sa nedá vrátiť späť"
        )

    def test_http_mode_serves_only_the_streamable_endpoint(self):
        paths = _paths(ms.build_asgi_app(ms.create_mcp_server(), "http"))
        assert paths == [ms.HTTP_ENDPOINT_PATH]

    def test_unknown_mode_is_refused_loudly(self):
        with pytest.raises(ValueError):
            ms.build_asgi_app(ms.create_mcp_server(), "streamable")


class TestStreamableEndpointHasNoSession:
    """The whole point of the card: nothing to invalidate on restart."""

    def test_initialize_mints_no_session_id(self, headers):
        app = ms.build_asgi_app(ms.create_mcp_server(), "http")
        with TestClient(app) as client:
            response = client.post(ms.HTTP_ENDPOINT_PATH, json=INITIALIZE, headers=headers)
        assert response.status_code == 200
        assert response.headers.get("mcp-session-id") is None, (
            "stateless Streamable HTTP nesmie prideliť session id — práve ten "
            "SSE klientom umiera po reštarte servera"
        )

    def test_request_carrying_a_dead_session_id_is_answered(self, headers):
        """This request is the production failure: after a restart mcp-remote
        POSTs the id the old process minted. Under SSE that is a 404 and the
        client is dead until DSH restarts. Here it must simply work."""
        app = ms.build_asgi_app(ms.create_mcp_server(), "http")
        stale = dict(headers, **{"Mcp-Session-Id": "session-that-died-with-the-old-process"})
        with TestClient(app) as client:
            response = client.post(ms.HTTP_ENDPOINT_PATH, json=TOOLS_LIST, headers=stale)
        assert response.status_code == 200
        assert "Could not find session" not in response.text

    def test_tools_list_works_without_any_session_header(self, headers):
        app = ms.build_asgi_app(ms.create_mcp_server(), "http")
        with TestClient(app) as client:
            client.post(ms.HTTP_ENDPOINT_PATH, json=INITIALIZE, headers=headers)
            response = client.post(ms.HTTP_ENDPOINT_PATH, json=TOOLS_LIST, headers=headers)
        assert response.status_code == 200
        assert "health_check" in response.text, "tools/list musí vrátiť nástroje aj bez relácie"


class TestNewEndpointIsGated:
    """`/mcp` is published to the host network like `/sse` — it may not be an
    open door. The `both` case is the regression this MR almost shipped."""

    def test_http_mode_rejects_unauthenticated(self, monkeypatch):
        monkeypatch.setenv("MCP_JWT_TOKEN", ACCESS_TOKEN)
        app = ms.build_asgi_app(ms.create_mcp_server(), "http")
        with TestClient(app) as client:
            response = client.post(ms.HTTP_ENDPOINT_PATH, json=TOOLS_LIST)
        assert response.status_code == 401

    def test_both_mode_rejects_unauthenticated_on_mcp(self, monkeypatch):
        """Merging routes drops middleware: with the stack left on the sub-apps
        this answered 200. The stack must sit above every route of the parent."""
        monkeypatch.setenv("MCP_JWT_TOKEN", ACCESS_TOKEN)
        app = ms.build_asgi_app(ms.create_mcp_server(), "both")
        with TestClient(app) as client:
            on_mcp = client.post(ms.HTTP_ENDPOINT_PATH, json=TOOLS_LIST)
            on_sse = client.get("/sse", headers={"Accept": "text/event-stream"})
        assert on_mcp.status_code == 401, "/mcp v režime `both` nesmie byť bez prístupového tokenu"
        assert on_sse.status_code == 401, "/sse musí ostať brané rovnako"

    def test_both_mode_answers_authenticated(self, headers):
        app = ms.build_asgi_app(ms.create_mcp_server(), "both")
        with TestClient(app) as client:
            init = client.post(ms.HTTP_ENDPOINT_PATH, json=INITIALIZE, headers=headers)
            listed = client.post(ms.HTTP_ENDPOINT_PATH, json=TOOLS_LIST, headers=headers)
        assert init.status_code == 200 and listed.status_code == 200
        assert init.headers.get("mcp-session-id") is None


class TestDeploymentAgreesWithTheServer:
    """compose and both Dockerfiles pass `--transport=both`; a mode name they
    invent would restart the container forever, and no test would notice."""

    def test_both_is_a_mode_the_server_accepts(self):
        args = ms.build_arg_parser().parse_args(["--transport=both"])
        assert args.transport == "both"

    @pytest.mark.parametrize(
        "relative",
        ["docker-compose.yml", "Dockerfile.mcp", "mcp-server/Dockerfile.standalone"],
    )
    def test_deployment_file_asks_for_both(self, relative):
        path = os.path.join(REPO_ROOT, relative)
        with open(path, encoding="utf-8") as handle:
            text = handle.read()
        # WIKI4AI-154 turned compose's flag into an operator switch
        # (`${MCP_TRANSPORT:-both}`); the image CMDs keep the literal default.
        # Either form must ask for a mode this server actually accepts.
        requested = re.search(r"--transport=(\S+?)[\"\s]", text + " ")
        assert requested, f"{relative} vôbec nepoužíva --transport"
        value = requested.group(1)
        if value.startswith("${"):
            value = value.split(":-", 1)[1].rstrip("}")
        args = ms.build_arg_parser().parse_args([f"--transport={value}"])
        assert args.transport == "both", (
            f"{relative} už nepoužíva len krehké SSE — očakával som --transport=both "
            f"(alebo env prepínač s defaultom both), dostal som {requested.group(1)!r}"
        )
