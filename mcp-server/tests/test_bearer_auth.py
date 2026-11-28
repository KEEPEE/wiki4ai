"""Tests for BearerAuthMiddleware — Bearer-token access control for the MCP SSE endpoint.

Fail-closed behavior (WIKI4AI-252, D-116):
- no Bearer header, MCP_JWT_TOKEN unset -> 401 (the endpoint is NOT open anymore)
- MCP_ALLOW_UNAUTHENTICATED=1 and MCP_JWT_TOKEN unset -> open (local dev opt-in)
- MCP_ALLOW_UNAUTHENTICATED=1 with MCP_JWT_TOKEN set -> still enforced
- Bearer == MCP_JWT_TOKEN -> pass (constant-time compare)
- Bearer accepted by the backend (whoami 200) -> pass, verdict cached ~60 s
- Bearer rejected by the backend -> 401
- backend unreachable -> 401 (fail-closed)
"""

import json

import pytest
from starlette.applications import Starlette
from starlette.responses import PlainTextResponse
from starlette.routing import Route
from starlette.testclient import TestClient

import mcp_server
from mcp_server import BearerAuthMiddleware

VALID_TOKEN = "test-access-token-0123456789"


@pytest.fixture(autouse=True)
def _clear_verdict_cache():
    """The backend-verdict cache is class-level; never leak it between tests."""
    BearerAuthMiddleware._backend_verdicts.clear()
    yield
    BearerAuthMiddleware._backend_verdicts.clear()


def _make_dummy_app():
    """Minimal ASGI app mimicking the MCP SSE endpoints (no FastMCP needed)."""
    async def sse_endpoint(request):
        return PlainTextResponse("sse-ok")

    async def messages_endpoint(request):
        return PlainTextResponse("messages-ok")

    app = Starlette(
        routes=[
            Route("/sse", sse_endpoint, methods=["GET"]),
            Route("/messages/", messages_endpoint, methods=["POST"]),
        ]
    )
    return BearerAuthMiddleware(app)


@pytest.fixture
def client():
    return TestClient(_make_dummy_app())


class _FakeResponse:
    def __init__(self, status):
        self.status = status

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        return False


def _fake_urlopen_factory(status, counter=None, error=None):
    """Return a urlopen stand-in yielding `status`, counting calls, optionally raising."""
    def fake_urlopen(req, timeout=None):
        if counter is not None:
            counter.append(req)
        if error is not None:
            raise error
        return _FakeResponse(status)
    return fake_urlopen


class TestBearerAuthFailClosed:
    """No Bearer header -> 401 unless the explicit local-dev opt-in is set."""

    def test_closed_when_token_not_set(self, client, monkeypatch):
        monkeypatch.delenv("MCP_JWT_TOKEN", raising=False)
        monkeypatch.delenv("MCP_ALLOW_UNAUTHENTICATED", raising=False)
        resp = client.get("/sse")
        assert resp.status_code == 401
        assert "error" in resp.json()

    def test_closed_when_token_empty(self, client, monkeypatch):
        monkeypatch.setenv("MCP_JWT_TOKEN", "")
        resp = client.get("/sse")
        assert resp.status_code == 401

    def test_closed_when_token_whitespace_only(self, client, monkeypatch):
        monkeypatch.setenv("MCP_JWT_TOKEN", "   ")
        resp = client.post("/messages/")
        assert resp.status_code == 401

    def test_opt_in_opens_when_token_unset(self, client, monkeypatch):
        monkeypatch.delenv("MCP_JWT_TOKEN", raising=False)
        monkeypatch.setenv("MCP_ALLOW_UNAUTHENTICATED", "1")
        resp = client.get("/sse")
        assert resp.status_code == 200
        assert resp.text == "sse-ok"

    def test_opt_in_does_not_bypass_set_token(self, client, monkeypatch):
        monkeypatch.setenv("MCP_JWT_TOKEN", VALID_TOKEN)
        monkeypatch.setenv("MCP_ALLOW_UNAUTHENTICATED", "1")
        resp = client.get("/sse")
        assert resp.status_code == 401

    def test_opt_in_value_other_than_one_is_not_opt_in(self, client, monkeypatch):
        monkeypatch.delenv("MCP_JWT_TOKEN", raising=False)
        monkeypatch.setenv("MCP_ALLOW_UNAUTHENTICATED", "yes-please")
        resp = client.get("/sse")
        assert resp.status_code == 401


class TestBearerAuthEnabled:
    """MCP_JWT_TOKEN set -> Bearer token required on every request."""

    def test_missing_header_rejected(self, client, monkeypatch):
        monkeypatch.setenv("MCP_JWT_TOKEN", VALID_TOKEN)
        resp = client.get("/sse")
        assert resp.status_code == 401
        body = resp.json()
        assert "error" in body

    def test_wrong_token_rejected(self, client, monkeypatch):
        monkeypatch.setenv("MCP_JWT_TOKEN", VALID_TOKEN)
        # backend rejects it too -> 401 without touching a real network
        monkeypatch.setattr(mcp_server, "urlopen",
                            _fake_urlopen_factory(401, error=mcp_server.HTTPError(
                                "http://x/api/v1/actors/whoami", 401, "Unauthorized", {}, None)))
        resp = client.get("/sse", headers={"Authorization": "Bearer wrong-token"})
        assert resp.status_code == 401

    def test_non_bearer_scheme_rejected(self, client, monkeypatch):
        monkeypatch.setenv("MCP_JWT_TOKEN", VALID_TOKEN)
        resp = client.get("/sse", headers={"Authorization": f"Basic {VALID_TOKEN}"})
        assert resp.status_code == 401

    def test_correct_token_passes_sse(self, client, monkeypatch):
        monkeypatch.setenv("MCP_JWT_TOKEN", VALID_TOKEN)
        resp = client.get("/sse", headers={"Authorization": f"Bearer {VALID_TOKEN}"})
        assert resp.status_code == 200
        assert resp.text == "sse-ok"

    def test_correct_token_passes_messages(self, client, monkeypatch):
        monkeypatch.setenv("MCP_JWT_TOKEN", VALID_TOKEN)
        resp = client.post("/messages/", headers={"Authorization": f"Bearer {VALID_TOKEN}"})
        assert resp.status_code == 200
        assert resp.text == "messages-ok"

    def test_messages_path_also_protected(self, client, monkeypatch):
        """The /messages/ session path is protected too, not just the SSE handshake."""
        monkeypatch.setenv("MCP_JWT_TOKEN", VALID_TOKEN)
        resp = client.post("/messages/")
        assert resp.status_code == 401

    def test_401_body_is_json(self, client, monkeypatch):
        monkeypatch.setenv("MCP_JWT_TOKEN", VALID_TOKEN)
        resp = client.get("/sse")
        assert resp.headers["content-type"].startswith("application/json")
        parsed = json.loads(resp.text)
        assert isinstance(parsed.get("error"), str)


class TestBackendAcceptedToken:
    """D-116: a Bearer the backend accepts as identity passes even when it is not
    the shared credential — real clients present user JWTs and agent API tokens."""

    def test_backend_valid_token_passes_with_credential_set(self, client, monkeypatch):
        monkeypatch.setenv("MCP_JWT_TOKEN", VALID_TOKEN)
        monkeypatch.setattr(mcp_server, "urlopen", _fake_urlopen_factory(200))
        resp = client.get("/sse", headers={"Authorization": "Bearer user-jwt-152-chars"})
        assert resp.status_code == 200
        assert resp.text == "sse-ok"

    def test_backend_valid_token_passes_without_credential(self, client, monkeypatch):
        monkeypatch.delenv("MCP_JWT_TOKEN", raising=False)
        monkeypatch.setattr(mcp_server, "urlopen", _fake_urlopen_factory(200))
        resp = client.post("/messages/", headers={"Authorization": "Bearer agent-api-token"})
        assert resp.status_code == 200

    def test_backend_rejected_token_gets_401(self, client, monkeypatch):
        monkeypatch.setenv("MCP_JWT_TOKEN", VALID_TOKEN)
        monkeypatch.setattr(mcp_server, "urlopen", _fake_urlopen_factory(401))
        resp = client.get("/sse", headers={"Authorization": "Bearer forged-token"})
        assert resp.status_code == 401

    def test_backend_unreachable_is_401(self, client, monkeypatch):
        monkeypatch.setenv("MCP_JWT_TOKEN", VALID_TOKEN)
        monkeypatch.setattr(mcp_server, "urlopen",
                            _fake_urlopen_factory(None, error=mcp_server.URLError("refused")))
        resp = client.get("/sse", headers={"Authorization": "Bearer any-token"})
        assert resp.status_code == 401

    def test_verdict_cached_60s(self, client, monkeypatch):
        monkeypatch.delenv("MCP_JWT_TOKEN", raising=False)
        calls = []
        monkeypatch.setattr(mcp_server, "urlopen", _fake_urlopen_factory(200, counter=calls))
        for _ in range(3):
            resp = client.get("/sse", headers={"Authorization": "Bearer cached-token"})
            assert resp.status_code == 200
        assert len(calls) == 1

    def test_negative_verdict_cached_too(self, client, monkeypatch):
        monkeypatch.delenv("MCP_JWT_TOKEN", raising=False)
        calls = []
        monkeypatch.setattr(mcp_server, "urlopen", _fake_urlopen_factory(401, counter=calls))
        for _ in range(3):
            resp = client.get("/sse", headers={"Authorization": "Bearer bad-token"})
            assert resp.status_code == 401
        assert len(calls) == 1

    def test_shared_credential_never_calls_backend(self, client, monkeypatch):
        """Equality with MCP_JWT_TOKEN short-circuits; whoami is not consulted."""
        monkeypatch.setenv("MCP_JWT_TOKEN", VALID_TOKEN)
        calls = []
        monkeypatch.setattr(mcp_server, "urlopen", _fake_urlopen_factory(200, counter=calls))
        resp = client.get("/sse", headers={"Authorization": f"Bearer {VALID_TOKEN}"})
        assert resp.status_code == 200
        assert calls == []

    def test_whoami_url_joins_without_double_slash(self, client, monkeypatch):
        """Regression (found live on dev): set_base_url() normalizes the trailing
        '/', so the whoami path must be lstripped — '//v1/...' gets 401 from the
        backend security filter and locked out every backend-accepted token."""
        monkeypatch.delenv("MCP_JWT_TOKEN", raising=False)
        calls = []
        monkeypatch.setattr(mcp_server, "urlopen", _fake_urlopen_factory(200, counter=calls))
        monkeypatch.setattr(mcp_server, "BASE_URL", "http://backend:8080/api/")
        resp = client.get("/sse", headers={"Authorization": "Bearer some-token"})
        assert resp.status_code == 200
        assert calls[0].full_url == "http://backend:8080/api/v1/actors/whoami"


class TestIsAccessCredential:
    """The shared access credential is never forwarded to the backend as identity."""

    def test_false_when_env_not_set(self, monkeypatch):
        from mcp_server import is_access_credential
        monkeypatch.delenv("MCP_JWT_TOKEN", raising=False)
        assert is_access_credential(VALID_TOKEN) is False

    def test_false_for_empty_or_none_token(self, monkeypatch):
        from mcp_server import is_access_credential
        monkeypatch.setenv("MCP_JWT_TOKEN", VALID_TOKEN)
        assert is_access_credential("") is False
        assert is_access_credential(None) is False

    def test_true_when_token_matches_env(self, monkeypatch):
        from mcp_server import is_access_credential
        monkeypatch.setenv("MCP_JWT_TOKEN", VALID_TOKEN)
        assert is_access_credential(VALID_TOKEN) is True

    def test_false_when_token_differs(self, monkeypatch):
        """A real client JWT (different from the access credential) is forwarded."""
        from mcp_server import is_access_credential
        monkeypatch.setenv("MCP_JWT_TOKEN", VALID_TOKEN)
        assert is_access_credential("some-other-jwt") is False

    def test_false_when_env_whitespace_only(self, monkeypatch):
        from mcp_server import is_access_credential
        monkeypatch.setenv("MCP_JWT_TOKEN", "   ")
        assert is_access_credential(VALID_TOKEN) is False


# ─── Server-as-__main__ integration (director-requested, WIKI4AI-252) ───────
#
# The deployed container runs `python mcp_server.py --base-url ...`, i.e. the
# middleware lives in the __main__ module. This test starts the real server as
# a subprocess against a stub backend and asserts the middleware's whoami call
# goes to EXACTLY the --base-url path — catching both a hypothetical second
# module copy (BASE_URL default localhost:8080) and the double-slash join
# regression ('//v1/...') that 401-locked valid tokens on dev.

import subprocess
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

MCP_SERVER_PATH = Path(__file__).resolve().parent.parent / "mcp_server.py"
MAIN_TEST_TOKEN = "main-test-token-36-chars-aaaaaaaaaaa"


class _StubBackendHandler(BaseHTTPRequestHandler):
    seen_paths = []

    def do_GET(self):
        type(self).seen_paths.append(self.path)
        auth = self.headers.get("Authorization", "")
        if self.path == "/api/v1/actors/whoami" and auth == f"Bearer {MAIN_TEST_TOKEN}":
            body = b'{"actorId": 9, "username": "stub"}'
            self.send_response(200)
        else:
            body = b'{"error": "unauthorized"}'
            self.send_response(401)
        self.send_header("content-type", "application/json")
        self.send_header("content-length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass


def _free_port():
    import socket
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()
    return port


class TestServerAsMain:
    def test_middleware_calls_whoami_on_cli_base_url(self):
        _StubBackendHandler.seen_paths = []
        backend = HTTPServer(("127.0.0.1", 0), _StubBackendHandler)
        backend_port = backend.server_address[1]
        threading.Thread(target=backend.serve_forever, daemon=True).start()

        sse_port = _free_port()
        import os
        env = dict(os.environ)
        env["MCP_JWT_TOKEN"] = ""
        env.pop("MCP_ALLOW_UNAUTHENTICATED", None)
        proc = subprocess.Popen(
            [sys.executable, str(MCP_SERVER_PATH),
             "--base-url", f"http://127.0.0.1:{backend_port}/api",
             "--transport", "sse",
             "--port", str(sse_port)],
            env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        )
        try:
            # wait for the SSE port to accept
            deadline = time.time() + 25
            import socket
            while time.time() < deadline:
                try:
                    s = socket.create_connection(("127.0.0.1", sse_port), timeout=1)
                    s.close()
                    break
                except OSError:
                    if proc.poll() is not None:
                        pytest.fail("server subprocess exited during startup")
                    time.sleep(0.5)
            else:
                pytest.fail("server did not open its SSE port in 25 s")

            from urllib.error import HTTPError
            from urllib.request import Request, urlopen
            req = Request(f"http://127.0.0.1:{sse_port}/sse",
                          headers={"Accept": "text/event-stream",
                                   "Authorization": f"Bearer {MAIN_TEST_TOKEN}"})
            try:
                with urlopen(req, timeout=10) as resp:
                    first = resp.readline().decode().strip()
                    status = resp.status
            except HTTPError as e:
                pytest.fail(f"/sse rejected valid token: HTTP {e.code}")
            assert status == 200
            assert first == "event: endpoint"
            # the decisive assertion: exact path on the CLI-provided base URL —
            # not localhost:8080 (second module copy), not '//v1/...' (join bug)
            assert "/api/v1/actors/whoami" in _StubBackendHandler.seen_paths
        finally:
            proc.terminate()
            try:
                proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                proc.kill()
            backend.shutdown()
            backend.server_close()


# ─── Integration tests against the real FastMCP SSE app (http_app) ──────────
#
# Note: the streaming GET /sse handshake is not exercised here because
# starlette's TestClient cannot reliably drive the FastMCP SSE stream in a
# unit-test environment; it is covered by the live E2E verification on the
# deployed instance. These tests assert middleware behavior on the real app
# via the non-streaming /messages/ path and the /sse 401 short-circuit.


@pytest.fixture(scope="module")
def sse_client():
    from mcp_server import create_mcp_server

    app = BearerAuthMiddleware(create_mcp_server().http_app(transport="sse"))
    with TestClient(app) as client:  # context manager runs the ASGI lifespan
        yield client


def _initialize_body():
    return {
        "jsonrpc": "2.0",
        "id": 1,
        "method": "initialize",
        "params": {"protocolVersion": "2024-11-05", "capabilities": {},
                   "clientInfo": {"name": "pytest", "version": "0"}},
    }


def test_real_app_closed_when_token_not_set(sse_client, monkeypatch):
    """WIKI4AI-252: without MCP_JWT_TOKEN the app is NO LONGER reachable open."""
    monkeypatch.delenv("MCP_JWT_TOKEN", raising=False)
    monkeypatch.delenv("MCP_ALLOW_UNAUTHENTICATED", raising=False)
    resp = sse_client.post("/messages/", json=_initialize_body())
    assert resp.status_code == 401


def test_real_app_open_only_with_opt_in(sse_client, monkeypatch):
    monkeypatch.delenv("MCP_JWT_TOKEN", raising=False)
    monkeypatch.setenv("MCP_ALLOW_UNAUTHENTICATED", "1")
    resp = sse_client.post("/messages/", json=_initialize_body())
    # Reaches the FastMCP handler (400: no session yet) — crucially NOT 401.
    assert resp.status_code != 401


def test_real_sse_rejects_missing_token(sse_client, monkeypatch):
    monkeypatch.setenv("MCP_JWT_TOKEN", VALID_TOKEN)
    resp = sse_client.get("/sse")
    assert resp.status_code == 401
    assert "error" in resp.json()


def test_real_sse_rejects_wrong_token(sse_client, monkeypatch):
    monkeypatch.setenv("MCP_JWT_TOKEN", VALID_TOKEN)
    monkeypatch.setattr(mcp_server, "urlopen", _fake_urlopen_factory(401))
    resp = sse_client.get("/sse", headers={"Authorization": "Bearer nope"})
    assert resp.status_code == 401


def test_real_messages_rejected_without_token(sse_client, monkeypatch):
    """The /messages/ session path is protected too (not just the SSE handshake)."""
    monkeypatch.setenv("MCP_JWT_TOKEN", VALID_TOKEN)
    resp = sse_client.post("/messages/", json=_initialize_body())
    assert resp.status_code == 401


def test_real_app_passes_through_with_correct_token(sse_client, monkeypatch):
    """With the correct Bearer token the request reaches the FastMCP handler."""
    monkeypatch.setenv("MCP_JWT_TOKEN", VALID_TOKEN)
    resp = sse_client.post(
        "/messages/",
        json=_initialize_body(),
        headers={"Authorization": f"Bearer {VALID_TOKEN}"},
    )
    # Reaches the FastMCP handler (400: no session yet) — crucially NOT 401.
    assert resp.status_code != 401
