"""WIKI4AI-242: secrets inside the encrypted `notes` field — warning + split.

The card guides, it does not forbid: saving an entry whose notes carry a
password or token now says so (kind + position, NEVER the value) and offers
"Presunúť do nového záznamu". Existing entries are covered by
vault_scan_notes_secrets: a report over the whole vault that never shows a
value.

What these tests hold the code to:

  * the heuristics fire on the card's shapes (heslo/password labels,
    user / heslo pairs, token formats, high entropy) and stay quiet on prose,
  * a finding is kind + position — no fake value appears in any response,
  * a write WITHOUT secrets behaves exactly as before (no new key, same body),
  * a write that the backend refuses (422/409) still raises — the warning never
    turns a refused write into a reported success,
  * the suggestion never routes a value through url or groupPath, the two
    plaintext columns.

Every "secret" here is a fake string; no real credential shape is used.
"""

import base64
import json
import os
import secrets
import sys
from io import BytesIO
from unittest.mock import MagicMock, patch
from urllib.error import HTTPError

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..'))

from mcp_server import (
    MCPToolError,
    set_base_url,
    set_jwt_token,
    vault_create_entry,
    vault_scan_notes_secrets,
    vault_update_entry,
    _vault_derive_kek,
    _vault_encrypt_v2_field,
    _vault_fingerprint,
    _vault_notes_findings,
    _vault_wrap_dek,
)


@pytest.fixture(autouse=True)
def reset_base_url():
    set_base_url("http://localhost:8080/api")
    yield


@pytest.fixture(autouse=True)
def reset_jwt_token_fixture():
    from mcp_server import set_jwt_token as _set
    _set(None)
    yield


@pytest.fixture(autouse=True)
def reset_vault_key_cache_fixture():
    from mcp_server import _vault_key_cache_clear
    _vault_key_cache_clear()
    yield
    _vault_key_cache_clear()


def _mock_response(body):
    resp = MagicMock()
    resp.read.return_value = json.dumps(body).encode("utf-8") if body is not None else b""
    cm = MagicMock()
    cm.__enter__.return_value = resp
    return cm


def _http_error(code, body=None):
    return HTTPError(
        url="http://localhost:8080/api/v1/vault/entries",
        code=code,
        msg="Error",
        hdrs={},
        fp=BytesIO(json.dumps(body or {}).encode("utf-8")),
    )


def _request_body(request):
    return json.loads(request.data.decode("utf-8")) if request.data else {}


# ─── fake vault material (same shape as test_vault_tools, fake values only) ──

MASTER_PASSWORD = "correct horse battery staple"
SALT_B64 = base64.b64encode(b"0123456789abcdef").decode()
USER_ID = 7
KDF_JSON = '{"alg":"PBKDF2-HMAC-SHA256","iter":1000,"dkLen":256}'
FAST_ITERATIONS = 1_000

DEK = secrets.token_bytes(32)
KEY_ID = _vault_fingerprint(DEK)

FAKE_GLPAT = "glpat-DEMO-HODNOTA-NIE-TAJOMSTVO"
FAKE_W4A = "w4a_DEMO-TOKEN-NIE-TAJOMSTVO"
FAKE_JWT = "eyJDEMOHEADER0000000.eyJDEMOPAYLOAD000000.DEMOSIGN0000000000000"
FAKE_KEY_BLOCK = "-----BEGIN DEMO PRIVATE KEY-----"
FAKE_HESLO = "FakeHeslo123"
FAKE_ENTROPY = "Xk9Qz2Lm7Wr4Tb8Nc5Yp"
ALL_FAKE_VALUES = (FAKE_GLPAT, FAKE_W4A, FAKE_JWT, FAKE_KEY_BLOCK, FAKE_HESLO, FAKE_ENTROPY)


def _v2_params_body():
    kek = _vault_derive_kek(MASTER_PASSWORD, SALT_B64, FAST_ITERATIONS, 32)
    return {
        "initialized": True,
        "salt": SALT_B64,
        "kdf": KDF_JSON,
        "wrappedKey": _vault_wrap_dek(kek, DEK),
        "keyId": KEY_ID,
    }


def _context_calls_v2():
    return [
        _mock_response(_v2_params_body()),
        _mock_response({"id": USER_ID}),
        _mock_response({"salt": SALT_B64}),
    ]


def _v2_entry(entry_id, notes, title="Entry", group_path="/Work", dek=None):
    dek = DEK if dek is None else dek
    key_id = _vault_fingerprint(dek)
    entry_uuid = f"5a0b1c2d-3333-4a0b-9c1d-00000000000{entry_id % 10}"
    seal = lambda value, field: (
        _vault_encrypt_v2_field(value, dek, USER_ID, entry_uuid, field, key_id)
        if value is not None else None
    )
    return {
        "id": entry_id,
        "title": title,
        "url": "https://example.com",
        "groupPath": group_path,
        "cryptoVersion": 2,
        "entryUuid": entry_uuid,
        "keyId": key_id,
        "usernameEncrypted": None,
        "passwordEncrypted": None,
        "notesEncrypted": None,
        "usernameV2": seal("alice", "username"),
        "passwordV2": seal("real-but-fake-password", "password"),
        "notesV2": seal(notes, "notes"),
        "createdAt": "2026-01-01T00:00:00",
        "updatedAt": "2026-01-01T00:00:00",
    }


def _created_response(entry_id=9):
    return {
        "id": entry_id,
        "title": "GitHub",
        "url": None,
        "groupPath": None,
        "cryptoVersion": 2,
        "createdAt": "2026-01-01T00:00:00",
        "updatedAt": "2026-01-01T00:00:00",
    }


# ─── heuristics ───────────────────────────────────────────────────────────────

class TestNotesFindings:
    def test_token_formats_use_the_234_kind_names(self):
        for fake, kind in ((FAKE_GLPAT, "gitlab-pat"), (FAKE_W4A, "w4a-agent-token"),
                           (FAKE_JWT, "jwt"), (FAKE_KEY_BLOCK, "private-key-block")):
            kinds = [f["kind"] for f in _vault_notes_findings(f"pozn: {fake}")]
            assert kind in kinds

    def test_labeled_secret_slovak_and_english(self):
        assert "labeled-secret" in [f["kind"] for f in _vault_notes_findings(f"heslo: {FAKE_HESLO}")]
        assert "labeled-secret" in [f["kind"] for f in _vault_notes_findings(f"password = {FAKE_HESLO}")]

    def test_credential_pair_header(self):
        findings = _vault_notes_findings("user / heslo\nalice ???")
        assert "credential-pair" in [f["kind"] for f in findings]

    def test_high_entropy_token(self):
        assert "high-entropy-token" in [f["kind"] for f in _vault_notes_findings(FAKE_ENTROPY)]

    def test_clean_notes_stay_quiet(self):
        assert _vault_notes_findings(
            "Návod: prihlas sa cez ssh na server, port 22, kluc je v ~/.ssh.") == []

    def test_prose_password_is_not_a_finding(self):
        assert _vault_notes_findings("password reset nepomohol, skus znova zajtra") == []
        assert _vault_notes_findings("token WIKI4AI-242 bol vydany v pondelok") == []

    def test_findings_never_carry_the_value(self):
        text = "\n".join(ALL_FAKE_VALUES)
        dumped = json.dumps(_vault_notes_findings(text))
        for value in ALL_FAKE_VALUES:
            assert value not in dumped

    def test_one_finding_per_kind(self):
        findings = _vault_notes_findings(f"{FAKE_GLPAT} a este {FAKE_GLPAT}")
        assert [f["kind"] for f in findings].count("gitlab-pat") == 1

    def test_location_is_position_not_content(self):
        findings = _vault_notes_findings(f"popis\nheslo: {FAKE_HESLO}")
        loc = next(f["location"] for f in findings if f["kind"] == "labeled-secret")
        assert loc == "notes character 6"


# ─── save-time wiring: create / update ───────────────────────────────────────

class TestSaveTimeWarning:
    @patch("mcp_server.urlopen")
    def test_clean_notes_result_is_identical_to_before(self, mock_urlopen):
        """Regression: a secret-free write behaves exactly as it did pre-242."""
        mock_urlopen.side_effect = _context_calls_v2() + [_mock_response(_created_response())]
        result = vault_create_entry("GitHub", "FakeHeslo123", MASTER_PASSWORD,
                                    notes="navod na prihlasenie, port 22")
        assert "notesSecretWarning" not in result
        assert result["id"] == 9

    @patch("mcp_server.urlopen")
    def test_create_with_secret_notes_warns_without_echoing_the_value(self, mock_urlopen):
        mock_urlopen.side_effect = _context_calls_v2() + [_mock_response(_created_response())]
        result = vault_create_entry("GitHub", "FakeHeslo123", MASTER_PASSWORD,
                                    notes=f"alice\nheslo: {FAKE_HESLO}")
        warning = result["notesSecretWarning"]
        assert any(f["kind"] == "labeled-secret" for f in warning["findings"])
        assert "Presunúť do nového záznamu" in warning["suggestion"]["action"]
        dumped = json.dumps(result)
        for value in ALL_FAKE_VALUES:
            assert value not in dumped

    @patch("mcp_server.urlopen")
    def test_the_value_still_leaves_only_encrypted(self, mock_urlopen):
        """The warning must not change what is sent: notes stay ciphertext."""
        mock_urlopen.side_effect = _context_calls_v2() + [_mock_response(_created_response())]
        vault_create_entry("GitHub", "FakeHeslo123", MASTER_PASSWORD,
                           notes=f"heslo: {FAKE_HESLO}")
        post = next(r for r in (c[0][0] for c in mock_urlopen.call_args_list)
                    if r.get_method() == "POST")
        assert FAKE_HESLO not in json.dumps(_request_body(post))

    @patch("mcp_server.urlopen")
    def test_update_touching_notes_warns(self, mock_urlopen):
        current = _v2_entry(42, notes="povodny navod")
        mock_urlopen.side_effect = (
            _context_calls_v2() + [_mock_response(current), _mock_response(_created_response(42))]
        )
        result = vault_update_entry(42, MASTER_PASSWORD, notes=f"user / heslo: {FAKE_HESLO}")
        assert any(f["kind"] in ("credential-pair", "labeled-secret")
                   for f in result["notesSecretWarning"]["findings"])

    @patch("mcp_server.urlopen")
    def test_update_not_touching_notes_has_no_warning(self, mock_urlopen):
        current = _v2_entry(42, notes=f"heslo: {FAKE_HESLO}")
        mock_urlopen.side_effect = (
            _context_calls_v2() + [_mock_response(current), _mock_response(_created_response(42))]
        )
        result = vault_update_entry(42, MASTER_PASSWORD, title="Premenovany")
        assert "notesSecretWarning" not in result

    @patch("mcp_server.urlopen")
    def test_refused_write_is_never_reported_as_success(self, mock_urlopen):
        """234's 422 (or any refusal) still raises — the warning cannot mask it."""
        mock_urlopen.side_effect = _context_calls_v2() + [
            _http_error(422, {"message": "secrets rejected"})]
        with pytest.raises(MCPToolError):
            vault_create_entry("GitHub", "FakeHeslo123", MASTER_PASSWORD,
                               notes=f"heslo: {FAKE_HESLO}")


# ─── scan of existing entries (the card's acceptance) ────────────────────────

class TestScanNotesSecrets:
    @patch("mcp_server.urlopen")
    def test_report_names_entries_never_values(self, mock_urlopen):
        entries = [
            _v2_entry(1, notes=f"navod\nheslo: {FAKE_HESLO}\ntoken: {FAKE_GLPAT}"),
            _v2_entry(2, notes="cisty navod, nic tu nie je"),
            _v2_entry(3, notes=f"w4a v notes: {FAKE_W4A}", dek=secrets.token_bytes(32)),
        ]
        mock_urlopen.side_effect = _context_calls_v2() + [_mock_response(entries)]
        result = vault_scan_notes_secrets(MASTER_PASSWORD)

        assert result["entriesScanned"] == 3
        assert result["entriesWithFindings"] == 1
        assert result["entriesUnreadable"] == 1
        assert result["report"][0]["entryId"] == 1
        kinds = {f["kind"] for f in result["report"][0]["findings"]}
        assert {"labeled-secret", "gitlab-pat"} <= kinds
        assert result["valuesShown"] is False
        dumped = json.dumps(result)
        for value in ALL_FAKE_VALUES:
            assert value not in dumped

    @patch("mcp_server.urlopen")
    def test_scan_is_read_only(self, mock_urlopen):
        mock_urlopen.side_effect = _context_calls_v2() + [_mock_response([])]
        vault_scan_notes_secrets(MASTER_PASSWORD)
        methods = {call[0][0].get_method() for call in mock_urlopen.call_args_list}
        assert methods == {"GET"}

    @patch("mcp_server.urlopen")
    def test_clean_vault_scans_to_an_empty_report(self, mock_urlopen):
        entries = [_v2_entry(1, notes="navod"), _v2_entry(2, notes=None)]
        mock_urlopen.side_effect = _context_calls_v2() + [_mock_response(entries)]
        result = vault_scan_notes_secrets(MASTER_PASSWORD)
        assert result["entriesWithFindings"] == 0
        assert result["report"] == []

    def test_suggestion_keeps_values_out_of_plaintext_columns(self):
        """url and groupPath are the plaintext columns — the suggestion says never."""
        from mcp_server import _VAULT_NOTES_SPLIT_SUGGESTION as S
        never = " ".join(S["never"])
        assert "url" in never and "groupPath" in never
