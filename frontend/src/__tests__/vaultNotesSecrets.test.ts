/**
 * WIKI4AI-242 (FE): the webui notes heuristics against the shared parity
 * contract ci/compat/vault-notes-heuristics.json.
 *
 * The same fixture is asserted by mcp-server/tests/test_vault_notes_parity.py,
 * so the two implementations cannot drift apart silently: every case must give
 * identical kinds at identical character positions on both sides.
 *
 * The heuristics are a UX aid, not the security gate (that is 234 on the
 * server) — but a finding must still never carry the matched value.
 */
import { describe, it, expect } from 'vitest';
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { findNotesSecrets } from '../utils/vaultNotesSecrets';

interface FixtureCase {
  name: string;
  text: string;
  findings: { kind: string; position: number }[];
}

// jsdom rewrites import.meta.url to an http: URL, so anchor on __dirname,
// which vitest/esbuild provides for CJS-transformed modules.
const fixturePath = resolve(
  __dirname,
  '../../../ci/compat/vault-notes-heuristics.json',
);
const cases: FixtureCase[] = JSON.parse(readFileSync(fixturePath, 'utf-8')).cases;

describe('vaultNotesSecrets — parity contract with the MCP heuristics (WIKI4AI-242)', () => {
  it('fixture is not empty (a silently empty contract would pass everything)', () => {
    expect(cases.length).toBeGreaterThanOrEqual(8);
  });

  it.each(cases.map((c) => [c.name, c] as const))(
    'case %s: same kinds at same positions as the MCP implementation',
    (_name, c) => {
      expect(findNotesSecrets(c.text)).toEqual(c.findings);
    },
  );

  it.each(cases.filter((c) => c.findings.length > 0).map((c) => [c.name, c] as const))(
    'case %s: findings never carry the matched value',
    (_name, c) => {
      const serialized = JSON.stringify(findNotesSecrets(c.text));
      // every fixture secret is an artificial DEMO marker; none may leak
      for (const marker of ['glpat-DEMO', 'w4a_DEMO', 'eyJDEMO', 'FakeHeslo', 'PRIVATE KEY']) {
        expect(serialized).not.toContain(marker);
      }
    },
  );

  it('prose stays quiet — the warning must not fire on ordinary text', () => {
    expect(findNotesSecrets('Reset password via the admin panel when locked out.')).toEqual([]);
    expect(findNotesSecrets('')).toEqual([]);
    expect(findNotesSecrets(null)).toEqual([]);
    expect(findNotesSecrets(undefined)).toEqual([]);
  });
});
