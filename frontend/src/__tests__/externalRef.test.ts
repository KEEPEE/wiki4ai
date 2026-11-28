/**
 * WIKI4AI-237 (zvyšná veta): lokálna gramatika `externalRef` — zrkadlo
 * backendového `ExternalRefSyntax` (WIKI4AI-231). Testy berú doslovné príklady
 * zo zadania: Jira `PROJECTKEY-N`, GitHub `owner/repo#N`. Prázdny ref nie je
 * chyba (je to „žiadny“), neplatný je explicitná chyba — nikdy tichá
 * normalizácia, a nič z tohto súboru nevolá sieť (žiadny tracker).
 */
import { describe, expect, it } from 'vitest';

import {
  MAX_EXTERNAL_REF_LENGTH,
  checkExternalRef,
  externalRefSource,
} from '../services/externalRef';

describe('externalRef grammar (mirror of ExternalRefSyntax)', () => {
  it('accepts Jira PROJECTKEY-N', () => {
    expect(checkExternalRef('WIKI4AI-237')).toEqual({ state: 'valid', source: 'jira' });
    expect(checkExternalRef('AB-1')).toEqual({ state: 'valid', source: 'jira' });
    expect(externalRefSource('ABC-123')).toBe('jira');
  });

  it('accepts GitHub owner/repo#N', () => {
    expect(checkExternalRef('wiki4ai/app-1.2#42')).toEqual({ state: 'valid', source: 'github' });
    expect(externalRefSource('owner/repo#7')).toBe('github');
  });

  it('rejects refs outside both grammars — explicit, not silent', () => {
    for (const bad of [
      'not a ref', 'ABC-0', 'A-1', 'abc-1', 'AB-01', 'AB-', '-1',
      'owner/repo', 'owner/repo#0', 'owner/repo#', '/repo#1', 'owner/#1',
      'ABC-1 extra',
    ]) {
      expect(checkExternalRef(bad).state, `ref "${bad}"`).toBe('invalid');
      expect(externalRefSource(bad)).toBeNull();
    }
  });

  it('rejects more than 128 characters as tooLong (column width)', () => {
    const long = `${'A'.repeat(11)}-${'9'.repeat(MAX_EXTERNAL_REF_LENGTH)}`;
    expect(long.length).toBeGreaterThan(MAX_EXTERNAL_REF_LENGTH);
    expect(checkExternalRef(long).state).toBe('tooLong');
  });

  it('empty is no reference, not an error; surrounding blanks are trimmed', () => {
    expect(checkExternalRef('')).toEqual({ state: 'empty' });
    expect(checkExternalRef('   ')).toEqual({ state: 'empty' });
    expect(checkExternalRef('  ABC-1  ')).toEqual({ state: 'valid', source: 'jira' });
  });

  it('the two grammars are disjoint — a ref has at most one source', () => {
    for (const ref of ['ABC-1', 'owner/repo#1', 'A-1', 'a/b#1']) {
      const matches = (['jira', 'github'] as const)
        .filter((s) => externalRefSource(ref) === s);
      expect(matches.length).toBeLessThanOrEqual(1);
    }
  });
});
