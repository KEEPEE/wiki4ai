/**
 * WIKI4AI-242 (FE follow-up): detect secret-shaped content in the vault `notes`
 * field so the entry form can warn the user while they type.
 *
 * WHY this lives in the browser at all: vault `notes` are end-to-end encrypted —
 * the backend only ever stores ciphertext, so plaintext notes exist only in the
 * client that encrypts them (webui, MCP server). The webui must not call the MCP
 * server, and the backend cannot see the text, so a live form warning can only
 * be computed here.
 *
 * THIS IS A UX AID, NOT A SECURITY GATE. It never blocks a save. The real gate
 * is the WIKI4AI-234 SecretGuardService on the server, which is unchanged.
 *
 * The rules and the kind names mirror the MCP block in
 * mcp-server/mcp_server.py (WIKI4AI-242), which itself mirrors the four format
 * kinds of the 234 guard. Parity is not a hope: ci/compat/vault-notes-heuristics.json
 * is a shared contract asserted by BOTH suites
 * (frontend/src/__tests__/vaultNotesSecrets.test.ts and
 * mcp-server/tests/test_vault_notes_parity.py).
 *
 * A finding is (kind, position) — the matched value never leaves this module.
 */

export interface NotesSecretFinding {
  kind: string;
  /** 0-based character offset of the first occurrence, like MCP/234. */
  position: number;
}

// Same four formats and kind names as SecretGuardService.FORMAT_RULES (234)
// and the MCP notes block (242). Pattern sources, not literals with /g, so no
// shared lastIndex state between calls.
const FORMAT_RULES: ReadonlyArray<readonly [string, string]> = [
  ['w4a-agent-token', 'w4a_[A-Za-z0-9_\\-]{16,}'],
  ['gitlab-pat', 'glpat-[A-Za-z0-9_\\-]{16,}'],
  ['jwt', 'eyJ[A-Za-z0-9_\\-]{8,}\\.[A-Za-z0-9_\\-]{8,}\\.[A-Za-z0-9_\\-]{8,}'],
  ['private-key-block', '-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----'],
];

// "user / heslo", "login/password" — a pair header means a credential list follows.
const PAIR_SOURCE =
  '\\b(user|uzivatel|login|account|username)\\b\\s*[/|]\\s*(heslo|password|passwd|pass)\\b';

// "heslo: <value>", "password = <value>", "api_key: <value>". The value is only
// a finding when it is password-shaped — prose like "password reset" stays quiet.
const LABELED_SOURCE =
  '\\b(heslo|pr[ií]stupov[eé] heslo|password|passwd|token|api[\\s_\\-]?key|secret)\\b' +
  '\\s*[:=]?\\s*([A-Za-z0-9+/_\\-]{6,128})';

// High-entropy blob, base64-shaped. Hex runs and UUIDs stay under the bar on
// purpose — identifiers, not secrets.
const ENTROPY_SOURCE = '[A-Za-z0-9+/=_\\-]{16,128}';
const ENTROPY_BITS = 4.2;

function passwordShaped(value: string): boolean {
  // 234's shape filter: a letter, and a digit or mixed case.
  const lower = /[a-z]/.test(value);
  const upper = /[A-Z]/.test(value);
  const digit = /[0-9]/.test(value);
  return (lower || upper) && (digit || (lower && upper));
}

function strictShape(value: string): boolean {
  // Stricter shape when the label's value is only whitespace-separated:
  // three classes, >=8. Keeps "token WIKI4AI-242" quiet.
  return (
    value.length >= 8 &&
    /[a-z]/.test(value) &&
    /[A-Z]/.test(value) &&
    /[0-9]/.test(value)
  );
}

function shannonEntropy(token: string): number {
  const counts = new Map<string, number>();
  for (const ch of token) counts.set(ch, (counts.get(ch) ?? 0) + 1);
  const n = token.length;
  let sum = 0;
  for (const k of counts.values()) {
    const p = k / n;
    sum -= p * Math.log2(p);
  }
  return sum;
}

/**
 * Kind + position of anything secret-shaped in a notes text — never the value.
 * One finding per kind (first occurrence), in the same order as the MCP
 * implementation: format rules, credential-pair, labeled-secret, high-entropy.
 */
export function findNotesSecrets(text: string | null | undefined): NotesSecretFinding[] {
  if (!text) return [];
  const findings: NotesSecretFinding[] = [];
  const seen = new Set<string>();
  const add = (kind: string, position: number) => {
    if (!seen.has(kind)) {
      seen.add(kind);
      findings.push({ kind, position });
    }
  };

  for (const [kind, source] of FORMAT_RULES) {
    const m = new RegExp(source).exec(text);
    if (m) add(kind, m.index);
  }

  const pair = new RegExp(PAIR_SOURCE, 'i').exec(text);
  if (pair) add('credential-pair', pair.index);

  const labeledRe = new RegExp(LABELED_SOURCE, 'gi');
  let lm: RegExpExecArray | null;
  while ((lm = labeledRe.exec(text)) !== null) {
    const value = lm[2];
    const separated = lm[0].includes(':') || lm[0].includes('=');
    if ((separated && passwordShaped(value)) || (!separated && strictShape(value))) {
      add('labeled-secret', lm.index);
      break;
    }
  }

  const entropyRe = new RegExp(ENTROPY_SOURCE, 'g');
  let em: RegExpExecArray | null;
  while ((em = entropyRe.exec(text)) !== null) {
    const token = em[0];
    const threeClasses =
      /[a-z]/.test(token) && /[A-Z]/.test(token) && /[0-9]/.test(token);
    if (threeClasses && shannonEntropy(token) >= ENTROPY_BITS) {
      add('high-entropy-token', em.index);
      break;
    }
  }

  return findings;
}
