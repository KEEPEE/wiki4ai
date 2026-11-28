"""WIKI4AI-242: parity contract between the MCP notes heuristics and the webui ones.

The webui (frontend/src/utils/vaultNotesSecrets.ts) mirrors the MCP block in
mcp_server.py so the user sees the same finding vocabulary in the form as the
agent sees in `notesSecretWarning`. ci/compat/vault-notes-heuristics.json is
the shared contract: this suite asserts the MCP side of it, the vitest suite
vaultNotesSecrets.test.ts asserts the webui side. If either implementation
drifts, one of the two suites goes red.

The FE copy is a UX aid, not a security gate — the gate is the WIKI4AI-234
SecretGuardService on the server, untouched by this card.

Every value in the fixture is an artificial DEMO string; a finding must stay
kind + position and never carry the matched value.
"""

import json
import os
import sys

import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), '..'))

from mcp_server import _vault_notes_findings

FIXTURE = os.path.normpath(
    os.path.join(os.path.dirname(__file__), '..', '..', 'ci', 'compat',
                 'vault-notes-heuristics.json'))

with open(FIXTURE, encoding='utf-8') as fh:
    CASES = json.load(fh)['cases']


def _compact(findings):
    """MCP findings are {'kind', 'location': 'notes character N'}; the contract
    speaks kind + integer position."""
    return [{'kind': f['kind'], 'position': int(f['location'].split()[-1])}
            for f in findings]


def test_fixture_is_a_real_contract():
    assert len(CASES) >= 8


@pytest.mark.parametrize('case', CASES, ids=[c['name'] for c in CASES])
def test_mcp_findings_match_the_parity_contract(case):
    assert _compact(_vault_notes_findings(case['text'])) == case['findings']


@pytest.mark.parametrize('case', [c for c in CASES if c['findings']],
                         ids=[c['name'] for c in CASES if c['findings']])
def test_findings_never_carry_the_value(case):
    serialized = json.dumps(_vault_notes_findings(case['text']))
    for marker in ('glpat-DEMO', 'w4a_DEMO', 'eyJDEMO', 'FakeHeslo', 'PRIVATE KEY'):
        assert marker not in serialized
