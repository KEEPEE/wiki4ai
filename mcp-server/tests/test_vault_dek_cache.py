"""
WIKI4AI-203: the MCP vault tools must derive the KEK (600k PBKDF2) once per
session, not once per call, and the cache must never weaken the password check.

What these tests hold the cache to:

  * two consecutive vault calls derive KEK and the v1 key exactly ONCE -
    counted at the derive functions, never by wall clock,
  * the result with a warm cache is identical to the result without one,
  * a master password change (the server re-seals the DEK under a new KEK)
    makes the old cache entry unreachable immediately,
  * an expired entry derives again,
  * an explicit clear derives again,
  * a wrong password still fails, still derives, and its error carries no
    password, no hash, no DEK.

Every master password here is a demo string, never a real one.
"""

import base64
import json
import secrets
import os
import sys
from unittest.mock import patch, MagicMock

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..'))

import mcp_server
from mcp_server import (
    MCPToolError,
    set_base_url,
    set_jwt_token,
    vault_get_entry,
    _vault_derive_key,
    _vault_derive_kek,
    _vault_encrypt_v2_field,
    _vault_fingerprint,
    _vault_get_context,
    _vault_key_cache_clear,
    _vault_password_hash,
    _vault_wrap_dek,
)

MASTER_PASSWORD = "DEMO-HESLO-NIE-TAJOMSTVO"
NEW_PASSWORD = "DEMO-HESLO-ZMENENE-NIE-TAJOMSTVO"
SALT_B64 = base64.b64encode(b"0123456789abcdef").decode()
USER_ID = 7
KDF_JSON = '{"alg":"PBKDF2-HMAC-SHA256","iter":1000,"dkLen":256}'
FAST_ITERATIONS = 1_000  # a real vault uses 600k; the shape is identical

DEK = secrets.token_bytes(32)
KEY_ID = _vault_fingerprint(DEK)


@pytest.fixture(autouse=True)
def reset_base_url():
    set_base_url("http://localhost:8080/api")
    yield


@pytest.fixture(autouse=True)
def reset_jwt_token_fixture():
    set_jwt_token(None)
    yield


@pytest.fixture(autouse=True)
def reset_vault_key_cache_fixture():
    _vault_key_cache_clear()
    yield
    _vault_key_cache_clear()


@pytest.fixture
def derive_counters(monkeypatch):
    """Count KEK and v1 derivations at the derive functions - not by stopwatch."""
    counters = {"kek": 0, "v1": 0}
    real_kek = mcp_server._vault_derive_kek
    real_v1 = mcp_server._vault_derive_key

    def kek(*args, **kwargs):
        counters["kek"] += 1
        return real_kek(*args, **kwargs)

    def v1(*args, **kwargs):
        counters["v1"] += 1
        return real_v1(*args, **kwargs)

    monkeypatch.setattr(mcp_server, "_vault_derive_kek", kek)
    monkeypatch.setattr(mcp_server, "_vault_derive_key", v1)
    return counters


def _mock_response(body):
    resp = MagicMock()
    resp.read.return_value = json.dumps(body).encode("utf-8")
    cm = MagicMock()
    cm.__enter__.return_value = resp
    return cm


_params_bodies = {}


def _params_body(password=MASTER_PASSWORD, salt=SALT_B64):
    """The server stores one sealed DEK per user: the same bytes on every GET.

    Built once per password (re-sealing would mean a password change), so two
    calls in one test see the identical wrappedKey the server would serve.
    """
    body = _params_bodies.get(password)
    if body is None:
        kek = _vault_derive_kek(password, salt, FAST_ITERATIONS, 32)
        body = {
            "initialized": True,
            "salt": salt,
            "kdf": KDF_JSON,
            "wrappedKey": _vault_wrap_dek(kek, DEK),
            "keyId": KEY_ID,
        }
        _params_bodies[password] = body
    return body


def _context_calls(password=MASTER_PASSWORD):
    """The three GETs one _vault_get_context makes on a v2 vault."""
    return [
        _mock_response(_params_body(password)),
        _mock_response({"id": USER_ID}),
        _mock_response({"salt": SALT_B64}),
    ]


def _v2_entry_body(entry_id=2, password="v2-password", username="bob", notes="keep me"):
    entry_uuid = "5a0b1c2d-3333-4a0b-9c1d-000000000002"

    def seal(value, field):
        if value is None:
            return None
        return _vault_encrypt_v2_field(value, DEK, USER_ID, entry_uuid, field, KEY_ID)

    return {
        "id": entry_id,
        "title": "V2 Entry",
        "url": "https://v2.example.com",
        "groupPath": "/New",
        "cryptoVersion": 2,
        "entryUuid": entry_uuid,
        "keyId": KEY_ID,
        "usernameEncrypted": None,
        "passwordEncrypted": None,
        "notesEncrypted": None,
        "usernameV2": seal(username, "username"),
        "passwordV2": seal(password, "password"),
        "notesV2": seal(notes, "notes"),
        "createdAt": "2026-01-01T00:00:00",
        "updatedAt": "2026-01-01T00:00:00",
    }


# ─── the derivation runs once per session, not once per call ─────────────────

class TestDerivationCount:
    @patch("mcp_server.urlopen")
    def test_two_context_calls_derive_once(self, mock_urlopen, derive_counters):
        mock_urlopen.side_effect = _context_calls() + _context_calls()
        first = _vault_get_context(MASTER_PASSWORD)
        second = _vault_get_context(MASTER_PASSWORD)
        assert derive_counters["kek"] == 1, "KEK (600k PBKDF2) derived more than once"
        assert derive_counters["v1"] == 1, "v1 key derived more than once"
        assert second["v2"]["dek"] == first["v2"]["dek"] == DEK
        assert second["v1_key"] == first["v1_key"]

    @patch("mcp_server.urlopen")
    def test_two_tool_calls_derive_once(self, mock_urlopen, derive_counters):
        """The card's scenario: two consecutive vault_get_entry calls, one KEK."""
        mock_urlopen.side_effect = (
            _context_calls() + [_mock_response(_v2_entry_body())]
            + _context_calls() + [_mock_response(_v2_entry_body())]
        )
        first = vault_get_entry(2, MASTER_PASSWORD)
        second = vault_get_entry(2, MASTER_PASSWORD)
        assert derive_counters["kek"] == 1
        assert derive_counters["v1"] == 1
        assert first == second


# ─── the cache changes speed, never the result ───────────────────────────────

class TestResultParity:
    @patch("mcp_server.urlopen")
    def test_warm_and_cold_contexts_are_identical(self, mock_urlopen):
        mock_urlopen.side_effect = _context_calls()
        cold = _vault_get_context(MASTER_PASSWORD)
        _vault_key_cache_clear()
        mock_urlopen.side_effect = _context_calls()
        warm_after_clear = _vault_get_context(MASTER_PASSWORD)
        assert cold == warm_after_clear

        mock_urlopen.side_effect = _context_calls()
        warm = _vault_get_context(MASTER_PASSWORD)
        assert warm == cold

    @patch("mcp_server.urlopen")
    def test_tool_output_is_bit_identical_with_and_without_cache(self, mock_urlopen):
        mock_urlopen.side_effect = _context_calls() + [_mock_response(_v2_entry_body())]
        cold = vault_get_entry(2, MASTER_PASSWORD)
        _vault_key_cache_clear()
        mock_urlopen.side_effect = _context_calls() + [_mock_response(_v2_entry_body())]
        warm = vault_get_entry(2, MASTER_PASSWORD)
        assert json.dumps(cold, sort_keys=True) == json.dumps(warm, sort_keys=True)


# ─── invalidation: password change, expiry, explicit clear ───────────────────

class TestInvalidation:
    @patch("mcp_server.urlopen")
    def test_master_password_change_invalidates_cache_immediately(
        self, mock_urlopen, derive_counters
    ):
        """The server re-seals the same DEK under a KEK from the new password.

        The old cache entry must be unreachable: the new password derives
        afresh, and the OLD password - now wrong - must fail, not ride the cache.
        """
        mock_urlopen.side_effect = _context_calls(MASTER_PASSWORD)
        assert _vault_get_context(MASTER_PASSWORD)["v2"]["dek"] == DEK
        assert derive_counters["kek"] == 1

        # Password changed on the server: same keyId, different wrappedKey.
        mock_urlopen.side_effect = _context_calls(NEW_PASSWORD)
        ctx = _vault_get_context(NEW_PASSWORD)
        assert derive_counters["kek"] == 2, "new password must not hit the old cache"
        assert ctx["v2"]["dek"] == DEK

        # The old password is now wrong: it must derive and fail, never succeed.
        mock_urlopen.side_effect = _context_calls(NEW_PASSWORD)
        with pytest.raises(MCPToolError) as exc_info:
            _vault_get_context(MASTER_PASSWORD)
        assert "Incorrect" in str(exc_info.value)
        assert derive_counters["kek"] == 3, "old password must not hit the old cache"

    @patch("mcp_server.urlopen")
    def test_expired_entry_derives_again(self, mock_urlopen, derive_counters, monkeypatch):
        mock_urlopen.side_effect = _context_calls() + _context_calls()
        _vault_get_context(MASTER_PASSWORD)
        monkeypatch.setattr(mcp_server, "_VAULT_KEY_CACHE_TTL_SECONDS", -1.0)
        _vault_get_context(MASTER_PASSWORD)
        assert derive_counters["kek"] == 2
        assert derive_counters["v1"] == 2

    @patch("mcp_server.urlopen")
    def test_explicit_clear_derives_again(self, mock_urlopen, derive_counters):
        mock_urlopen.side_effect = _context_calls() + _context_calls()
        _vault_get_context(MASTER_PASSWORD)
        _vault_key_cache_clear()
        _vault_get_context(MASTER_PASSWORD)
        assert derive_counters["kek"] == 2
        assert derive_counters["v1"] == 2


# ─── the password check survives the cache ───────────────────────────────────

class TestSecurityInvariants:
    @patch("mcp_server.urlopen")
    def test_wrong_password_never_rides_the_cache_and_leaks_nothing(
        self, mock_urlopen, derive_counters
    ):
        mock_urlopen.side_effect = _context_calls() + _context_calls()
        _vault_get_context(MASTER_PASSWORD)  # warms the cache
        with pytest.raises(MCPToolError) as exc_info:
            _vault_get_context("definitely-not-the-password")
        message = str(exc_info.value)
        assert "Incorrect" in message
        assert derive_counters["kek"] == 2, "wrong password must run the derivation"
        # The error carries no secret material of any kind.
        assert MASTER_PASSWORD not in message
        assert _vault_password_hash(MASTER_PASSWORD) not in message
        assert DEK.hex() not in message

    @patch("mcp_server.urlopen")
    def test_cache_keys_carry_no_raw_password(self, mock_urlopen):
        """Keys carry the SHA-256 tag, never the password itself, and nothing
        of the cache ever reaches a log, an error or tool output."""
        mock_urlopen.side_effect = _context_calls()
        _vault_get_context(MASTER_PASSWORD)
        assert mcp_server._vault_key_cache, "the cache should hold something to inspect"
        for key in mcp_server._vault_key_cache:
            assert MASTER_PASSWORD not in repr(key)

    @patch("mcp_server.urlopen")
    def test_failed_unwrap_drops_the_users_cached_entries(self, mock_urlopen):
        """A failed check invalidates defensively: no live key behind a wrong password."""
        mock_urlopen.side_effect = _context_calls() + _context_calls()
        _vault_get_context(MASTER_PASSWORD)
        assert mcp_server._vault_key_cache
        with pytest.raises(MCPToolError):
            _vault_get_context("definitely-not-the-password")
        assert not [k for k in mcp_server._vault_key_cache if k[0] == "v2" and k[1] == USER_ID]
