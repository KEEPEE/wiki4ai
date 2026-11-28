/**
 * WIKI4AI-237 (zvyšná veta): gramatika `externalRef` na strane frontendu.
 *
 * Zrkadlo backendového `ExternalRefSyntax` (WIKI4AI-231): tie isté dve
 * gramatiky — Jira `PROJECTKEY-N`, GitHub `owner/repo#N` — a ten istý strop
 * 128 znakov (šírka stĺpca `external_ref`). Ref mimo gramatiky je explicitná
 * chyba, nikdy tichá normalizácia; formulár preto nesmie odoslať nič, čo by
 * adaptér odmietol ako `UNMAPPABLE_REF`. Gramatiky sú disjunktné (GitHub
 * vyžaduje '/' a '#', Jira ani jeden), takže ref má najviac jeden zdroj.
 *
 * Frontend tu počíta iba reťazce — žiadne volanie na tracker. Existenciu
 * úlohy na trackeri a drift odpovedá výhradne wiki4ai
 * (`GET /api/v1/projects/{id}/external-drift`).
 */

export type ExternalSourceKey = 'jira' | 'github';

/** Rovnaký strop ako backendový `ExternalIssueRef.MAX_EXTERNAL_REF_LENGTH`. */
export const MAX_EXTERNAL_REF_LENGTH = 128;

// Doslovné zrkadlo Java-vzorov v ExternalRefSyntax (matcher.matches() = celý
// reťazec, preto sidlové kotvy). Trailing biely znak ošetrí trim pred testom.
const JIRA = /^([A-Z][A-Z0-9]{1,9})-([1-9][0-9]*)$/;
const GITHUB =
  /^([A-Za-z0-9][A-Za-z0-9._-]*)\/([A-Za-z0-9][A-Za-z0-9._-]*)#([1-9][0-9]*)$/;

/** Ktorý zdroj si reťazec pýta (routing otáčka driftu); null = žiadny adaptér. */
export function externalRefSource(ref: string): ExternalSourceKey | null {
  if (!ref || ref.length > MAX_EXTERNAL_REF_LENGTH) return null;
  if (JIRA.test(ref)) return 'jira';
  if (GITHUB.test(ref)) return 'github';
  return null;
}

export type ExternalRefCheck =
  | { state: 'empty' }
  | { state: 'valid'; source: ExternalSourceKey }
  | { state: 'tooLong' }
  | { state: 'invalid' };

/** Okamžitá lokálna kontrola vstupu — prázdny ref je „žiadny“, nie chyba. */
export function checkExternalRef(raw: string): ExternalRefCheck {
  const ref = raw.trim();
  if (!ref) return { state: 'empty' };
  if (ref.length > MAX_EXTERNAL_REF_LENGTH) return { state: 'tooLong' };
  const source = externalRefSource(ref);
  return source ? { state: 'valid', source } : { state: 'invalid' };
}

// ── WIKI4AI-237 gap A: tracker projekt, do ktorého filing mieri ──────────────
//
// Tie isté dve gramatiky ako vyššie, len bez čísla úlohy: Jira časť
// `PROJECTKEY-N` je kľúč projektu, GitHub časť `owner/repo#N` je repozitár.
// Formulár preto nepošle nič, čo by adaptér odmietol — a backend nič
// neháda (`projectRef is required`).

const JIRA_PROJECT_KEY = /^[A-Z][A-Z0-9]{1,9}$/;
const GITHUB_REPOSITORY = /^[A-Za-z0-9][A-Za-z0-9._-]*\/[A-Za-z0-9][A-Za-z0-9._-]*$/;

/**
 * Kontrola `projectRef` pre zdroj, ktorý si používateľ vybral. Vracia empty /
 * valid / invalid — dĺžkový strop tu nie je samostatná chyba, lebo obe
 * gramatiky sú samy o sebe kratšie ako 128 znakov.
 */
export function checkExternalProjectRef(
  source: ExternalSourceKey,
  raw: string,
): { state: 'empty' | 'valid' | 'invalid' } {
  const value = raw.trim();
  if (!value) return { state: 'empty' };
  const grammar = source === 'jira' ? JIRA_PROJECT_KEY : GITHUB_REPOSITORY;
  return grammar.test(value) ? { state: 'valid' } : { state: 'invalid' };
}

