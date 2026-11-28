/**
 * WIKI4AI-235 vrstva 3 (TS): test zhody — klient volá presne to, čo deklaruje snapshot.
 *
 * Rovnaký štýl ako python `mcp-server/tests/test_echo_harness.py`: každé
 * zachytené volanie sa porovnáva ako dvojica (METÓDA, CESTA) s operáciami v
 * `docs/openapi/coordination-api.json` (vrstva 1). Sady sa porovnávajú ako
 * množiny — nie xfail, nie preskočenie, nie magic number:
 *
 * 1. KLIENT: `CoordinationClient` musí zavolať presne množinu snapshotových
 *    operácií — žiadne volanie mimo snapshotu, žiadna snapshotová operácia bez
 *    metódy. Pridáš operáciu do klienta → červená; odstrániš z klienta → červená.
 * 2. NEGATÍVNY test: vystamperovaný klient (vynechaný `/v1`) musí porovnanie
 *    spadnúť — harness sa sám nedá prepisovať.
 *
 * Testy sú bez siete (záznamová preprava) a bez skutočného tokenu (len `smoke-`
 * hodnoty). Snapshot sa zdieľa s python vrstvou — ten istý súbor, žiadna kópia.
 */

import { existsSync, readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';

import { describe, expect, it } from 'vitest';

import { CoordinationClient, seg, type CoordMethod, type Transport } from './client';

/**
 * Snapshot nájdeme výstupom z cwd — test spúšťame z `frontend/` (vitest) aj z
 * koreňa repozitára; `import.meta.url` má v jsdom prostredí http schému,
 * preto nie je zdrojom cesty na disku.
 */
function snapshotPath(): string {
  let dir = process.cwd();
  for (let i = 0; i < 6; i += 1) {
    const candidate = join(dir, 'docs', 'openapi', 'coordination-api.json');
    if (existsSync(candidate)) return candidate;
    dir = dirname(dir);
  }
  throw new Error('docs/openapi/coordination-api.json nenájdený — spusti test z repozitára');
}
const HTTP_METHODS: CoordMethod[] = ['GET', 'POST', 'PUT', 'DELETE'];

// Dummy hodnoty, ktoré test podáva za parametre ciest — segment s dummy
// hodnotou je v snapshotove {param}. Len tieto segmenty sa nahradzujú, aby
// literálne úseky (whoami, me/next, mark-seen...) nemohli splynúť s parametrom.
// Rovnaká množina ako v python echo harnesse.
const DUMMY_SEGMENTS = new Set(['smoke-1', '1', '2', 'smoke-key', 'smoke-actor', 'smoke-slug']);

const normConcrete = (path: string): string =>
  path
    .replace(/\?.*$/, '')
    .split('/')
    .map((segment) => (DUMMY_SEGMENTS.has(segment) ? '{}' : segment))
    .join('/');

const normalizeSnapshotPath = (path: string): string =>
  path.replace(/\?.*$/, '').replace(/\{[^}]*\}/g, '{}').replace(/\/+$/, '');

/** (METÓDA, CESTA) operácie snapshotu — cesty bez `/api`, `{param}` -> `{}`. */
function snapshotOps(): Set<string> {
  const doc = JSON.parse(readFileSync(snapshotPath(), 'utf-8')) as {
    paths: Record<string, Record<string, unknown>>;
  };
  const ops = new Set<string>();
  for (const [path, item] of Object.entries(doc.paths)) {
    for (const method of HTTP_METHODS) {
      if (method.toLowerCase() in item) {
        ops.add(`${method} ${normalizeSnapshotPath(path.slice('/api'.length))}`);
      }
    }
  }
  expect(ops.size, 'snapshot koordinacneho API je prazdny').toBeGreaterThan(0);
  return ops;
}

/** Verejné metódy klienta na prototypovom reťazci — `_*` nie sú operácie. */
function publicMethodNames(instance: object): string[] {
  const names = new Set<string>();
  for (
    let proto: object | null = Object.getPrototypeOf(instance);
    proto !== null && proto !== Object.prototype;
    proto = Object.getPrototypeOf(proto) as object | null
  ) {
    for (const name of Object.getOwnPropertyNames(proto)) {
      if (name === 'constructor' || name.startsWith('_')) continue;
      if (typeof (proto as Record<string, unknown>)[name] === 'function') names.add(name);
    }
  }
  return [...names].sort();
}

/**
 * Zavolá každú verejnú metódu klienta cez záznamovú prepravu — bez siete.
 * Za každý deklarovaný parameter podá dummy hodnotu (`smoke-1`); query sa
 * odstrihne a dummy segment sa normalizuje na {}, takže sa porovnáva rodina
 * cesty, nie hodnoty.
 */
async function callsFrom(makeClient: (transport: Transport) => CoordinationClient): Promise<Set<string>> {
  const calls: string[] = [];
  const transport: Transport = (method, path) => {
    calls.push(`${method} ${normConcrete(path)}`);
    return {};
  };
  const client = makeClient(transport);
  for (const name of publicMethodNames(client)) {
    const fn = (client as unknown as Record<string, (...args: unknown[]) => unknown>)[name];
    await fn.call(client, ...Array<string>(fn.length).fill('smoke-1'));
  }
  return new Set(calls);
}

const plainCalls = (): Promise<Set<string>> =>
  callsFrom((transport) => new CoordinationClient({ token: 'smoke-token-not-real', transport }));

/**
 * Trvalá poistka (rovnaká chyba, ktorú vrstva 2 našla v MCP mape
 * `workitem_change_*`): vystamperovaný klient volá bez `/v1`. Nesmie sa dať
 * prepísať — porovnanie musí ohlásiť volanie mimo snapshotu.
 */
class TamperedClient extends CoordinationClient {
  brokenChangeRegister(itemId: string): Promise<unknown> {
    return this._call('POST', `/work-items/${seg(itemId)}/changes`);
  }
}

const tamperedCalls = (): Promise<Set<string>> =>
  callsFrom((transport) => new TamperedClient({ token: 'smoke-token-not-real', transport }));

const VICTIM = 'POST /v1/work-items/{}/changes';
const TAMPERED_KEY = 'POST /work-items/{}/changes';

describe('zhoda TS klienta so snapshotom koordinačného API (WIKI4AI-235)', () => {
  it('klient volá presne množinu snapshotových operácií', async () => {
    const calls = await plainCalls();
    const ops = snapshotOps();
    const outside = [...calls].filter((key) => !ops.has(key)).sort();
    const missing = [...ops].filter((key) => !calls.has(key)).sort();
    expect(
      outside,
      'CoordinationClient volá (METÓDA, CESTA), ktorú snapshot nedeklaruje. ' +
        'Oprav cestu, alebo regeneruj snapshot vedome (-Dcontract.update=true).',
    ).toEqual([]);
    expect(
      missing,
      'Snapshotové operácie bez metódy klienta. Pridaj metódu v tom istom MR, kde pribudla operácia.',
    ).toEqual([]);
  });

  it('tamper: operácia pridaná do klienta mimo snapshotu je červená', async () => {
    const calls = await tamperedCalls();
    const ops = snapshotOps();
    expect(ops.has(VICTIM), 'obeta tamperu musí byť snapshotová operácia').toBe(true);
    expect(ops.has(TAMPERED_KEY), 'tamperovaná cesta musí byť mimo snapshotu').toBe(false);
    const outside = [...calls].filter((key) => !ops.has(key));
    expect(outside, 'harness neohlásil volanie mimo snapshotu').toContain(TAMPERED_KEY);
  });

  it('tamper: operácia odstránená z klienta je červená', async () => {
    const calls = await plainCalls();
    const ops = snapshotOps();
    expect(calls.has(VICTIM), 'obeta tamperu musí byť v pokrytí klienta').toBe(true);
    // odstránenie metódy z klienta = zmiznutie jej volania zo zachytenej množiny
    const removed = new Set([...calls].filter((key) => key !== VICTIM));
    const missing = [...ops].filter((key) => !removed.has(key));
    expect(missing, 'harness neohlásil zmiznuté pokrytie operácie').toEqual([VICTIM]);
  });
});
