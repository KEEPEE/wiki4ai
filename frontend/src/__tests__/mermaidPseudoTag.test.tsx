/**
 * WIKI4AI-204: pseudo-tag v Mermaid labele sa musí zobrazit doslovne.
 *
 * Bug: `A["Authorization: header Bearer <jwt>"]` sa vykreslil ako
 * `Authorization: header Bearer ` — Mermaid parsí `<jwt>` ako HTML element a
 * sank ho odhodí, bez chyby a bez varovania.
 *
 * Tento súbor meria dve veci na **skutočnom Mermaide** a so **skutočnou
 * produkčnou konfiguráciou** (`applyMermaidTheme` → `securityLevel: 'strict'`),
 * teda presne to, čo ide do prehliadača:
 *
 *  1. pseudo-tag (`<jwt>`, `<enum>`, `<selectionid>`) sa zobrazí doslovne —
 *     regresný test na pôvodný broken case;
 *  2. skutočná Mermaid syntax (hrany, subgraph, edge labely s `|`,
 *     `<<stereotyp>>`) a skutočné HTML v labele (`<br/>`, `<b>`) sa nepokazí.
 *
 * Mermaid potrebuje merať text; jsdom layout engine nemá, preto stubujeme
 * `getBBox` a `getComputedTextLength` — rovnako ako `mermaidStrictRender.test.tsx`.
 */

import { describe, it, expect, beforeAll } from 'vitest';
import mermaid from 'mermaid';
import { applyMermaidTheme } from '../components/MermaidDiagram';
import { escapeMermaidPseudoTags } from '../utils/mermaidLabels';
import { sanitizeDiagramSvg } from '../utils/svgSanitizer';

beforeAll(() => {
  const proto = window.SVGElement.prototype as unknown as Record<string, unknown>;
  proto.getBBox = () => ({ x: 0, y: 0, width: 100, height: 20 });
  proto.getComputedTextLength = () => 100;
});

/** Produkčná cesta: theme → escape pseudo-tagov → render. */
function renderDiagram(id: string, code: string): Promise<string> {
  applyMermaidTheme('glass-dark');
  return mermaid.render(id, escapeMermaidPseudoTags(code)).then(({ svg }) => svg);
}

/** Parsované ako `text/html`, nie XML — dôvody sú v `mermaidStrictRender.test.tsx`. */
function parseSvg(svg: string): Element {
  return new DOMParser().parseFromString(svg, 'text/html').body;
}

/** Všetok text, ktorý v diagrame naozaj vidno (labely uzlov, hrán, titulky). */
function visibleText(svg: string): string {
  return Array.from(parseSvg(svg).querySelectorAll('text, .nodeLabel, .edgeLabel, .messageText, div'))
    .map((n) => (n.textContent ?? '').trim())
    .filter(Boolean)
    .join('\n');
}

describe('escapeMermaidPseudoTags — čistá funkcia', () => {
  it('escapuje pseudo-tag otvorený, uzavretý, samouzavierací aj s atribútom', () => {
    expect(escapeMermaidPseudoTags('A[Bearer <jwt>]')).toBe('A[Bearer #lt;jwt#gt;]');
    expect(escapeMermaidPseudoTags('A[a </jwt> b]')).toBe('A[a #lt;/jwt#gt; b]');
    expect(escapeMermaidPseudoTags('A[a <jwt/> b]')).toBe('A[a #lt;jwt/#gt; b]');
    expect(escapeMermaidPseudoTags('A[a <jwt alg=HS256> b]')).toBe('A[a #lt;jwt alg=HS256#gt; b]');
  });

  it('nesiaha do skutočnej Mermaid syntaxe (šípky, hrany, stereotypy, porovnanie)', () => {
    const untouched = [
      'flowchart TD\n  A --> B',
      'flowchart LR\n  A <--> B\n  A --- C\n  A o--o D\n  A --x E',
      'sequenceDiagram\n  A->>B: hi\n  A-->>B: ho\n  A-xB: he',
      'flowchart TD\n  A[Start] -->|yes| B[End]',
      'erDiagram\n  CUSTOMER ||--o{ ORDER : has',
      'classDiagram\n  Foo <|-- Bar\n  class Foo {\n    <<interface>>\n  }',
      'stateDiagram-v2\n  s1 --> s2 : x <<choice>>',
      'flowchart TD\n  A["a < b and c > d"] --> B',
      'flowchart TD\n  A["5 &lt; 6"] --> B',
    ];
    for (const code of untouched) {
      expect(escapeMermaidPseudoTags(code), code).toBe(code);
    }
  });

  it('nechá skutočné HTML tagy, ktoré sank ponecháva', () => {
    const code = 'A["l1<br/>l2 <b>b</b> <i>i</i> <span>s</span> <a href=\'x\'>l</a> <code>c</code>"]';
    expect(escapeMermaidPseudoTags(code)).toBe(code);
  });

  it('kód bez `<` vracia bez zmeny (rovnaká inštancia — žiadna alokácia)', () => {
    const code = 'flowchart TD\n  A --> B';
    expect(escapeMermaidPseudoTags(code)).toBe(code);
  });

  it('je idempotentné — escapovaný výstup sa escapuje znova rovnako', () => {
    const once = escapeMermaidPseudoTags('A[Bearer <jwt>]');
    expect(escapeMermaidPseudoTags(once)).toBe(once);
  });
});

describe('orákulum DOMPurify je to isté rozhodnutie ako v sinku', () => {
  // Rozhodnutie „tag, alebo pseudo-tag?“ musí sedieť s tým, čo urobí sank,
  // inak by sme escapovali niečo, čo sa dnes kreslí (alebo naopak).
  const names = ['b', 'br', 'i', 'em', 'strong', 'span', 'div', 'p', 'a', 'code', 'small', 'table', 'jwt', 'enum', 'selectionid', 'my-tag', 'Foo'];

  it.each(names)('pre `%s` sa rozhodnutie zhoduje so sankom', (name) => {
    const fragment = `<div><${name}>x</${name}></div>`;
    const keptBySanitizer = sanitizeDiagramSvg(fragment).includes(`<${name.toLowerCase()}`);
    const treatedAsTag = escapeMermaidPseudoTags(`A[x <${name}> y]`) === `A[x <${name}> y]`;
    expect(treatedAsTag).toBe(keptBySanitizer);
  });
});

describe('skutočný Mermaid render — pseudo-tag sa zobrazí doslovne', () => {
  it('regresia: „Authorization: header Bearer <jwt>“ nie je skrátený', async () => {
    const svg = await renderDiagram(
      'pt-204-jwt',
      'flowchart TD\n  A["Authorization: header Bearer <jwt>"] --> B[Next]',
    );
    const text = visibleText(svg);
    expect(text).toContain('Authorization: header Bearer <jwt>');
    // label nesmie ostať skrátený ani sa nesmie z neho stať element
    expect(text).not.toContain('Bearer \n');
    expect(parseSvg(svg).querySelector('jwt')).toBeNull();
  }, 30000);

  it('<enum> v necitovanom labele a <selectionid> v edge labele s `|`', async () => {
    const svg = await renderDiagram(
      'pt-204-enum',
      'flowchart TD\n  A[Type <enum> here] -->|pick <selectionid> now| B[Next]',
    );
    const text = visibleText(svg);
    expect(text).toContain('Type <enum> here');
    expect(text).toContain('pick <selectionid> now');
  }, 30000);

  it('skutočné HTML v labele zostáva HTML: <br/> láme riadok, <b> je tučné', async () => {
    const svg = await renderDiagram(
      'pt-204-html',
      'flowchart TD\n  A["Line one<br/>Line two <b>bold</b> and <jwt>"] --> B[Next]',
    );
    const root = parseSvg(svg);

    const label = root.querySelector('.nodeLabel');
    expect(label, 'Mermaid nevykreslil HTML label').not.toBeNull();
    const lineContainer = label!.querySelector('p') ?? label!;

    const texts = Array.from(lineContainer.childNodes)
      .filter((n) => n.nodeType === 3)
      .map((n) => n.textContent?.trim());
    const breaks = Array.from(lineContainer.childNodes).filter(
      (n) => n.nodeType === 1 && (n as Element).tagName.toLowerCase() === 'br',
    );
    // `<br/>` nie je escapovaný: riadky sú dva a medzi nimi je skutočný <br>
    expect(breaks).toHaveLength(1);
    expect(texts[0]).toBe('Line one');
    expect(texts[1] ?? '').toContain('Line two');

    const bold = root.querySelector('b');
    expect(bold, '<b> musí ostať element, nie text').not.toBeNull();
    expect(bold?.textContent).toBe('bold');

    // pseudo-tag vedľa nich je naopak text
    expect(label!.textContent).toContain('and <jwt>');
  }, 30000);

  it('subgraph, viac hrán a titulok sa nepokazia', async () => {
    const svg = await renderDiagram(
      'pt-204-sub',
      [
        'flowchart TD',
        '  subgraph S["Auth <jwt> layer"]',
        '    A[Gateway] -->|verify <jwt>| B[Service]',
        '  end',
        '  B --> C[Store]',
      ].join('\n'),
    );
    const text = visibleText(svg);
    expect(text).toContain('Auth <jwt> layer');
    expect(text).toContain('verify <jwt>');
    expect(text).toContain('Gateway');
    expect(text).toContain('Service');
    expect(text).toContain('Store');
    // šípky musia ostať šípky
    expect(svg).toContain('<marker');
    expect(svg).toMatch(/marker-end="url\(#/);
  }, 30000);

  it('classDiagram: stereotyp `<<interface>>` ostáva «interface» a `<jwt>` je text', async () => {
    const svg = await renderDiagram(
      'pt-204-class',
      'classDiagram\n  class Foo {\n    <<interface>>\n    +bar(): <jwt>\n  }',
    );
    const text = visibleText(svg);
    expect(text).toContain('«interface»');
    expect(text).toContain('<jwt>');
  }, 30000);

  it('typy, ktoré už dnes escapujú, nezdvvojmo escapujú (sequence, pie, C4)', async () => {
    const seq = await renderDiagram('pt-204-seq', 'sequenceDiagram\n  A->>B: token <jwt> here');
    expect(visibleText(seq)).toContain('token <jwt> here');
    expect(visibleText(seq)).not.toContain('&lt;jwt&gt;');

    const pie = await renderDiagram('pt-204-pie', 'pie\n  "share <jwt>" : 50\n  "rest" : 50');
    expect(visibleText(pie)).toContain('share <jwt>');
    expect(visibleText(pie)).not.toContain('&lt;jwt&gt;');

    const c4 = await renderDiagram(
      'pt-204-c4',
      'C4Context\n  System_Boundary(b1, "Edge <jwt> boundary") {\n    System(s1, "S")\n  }',
    );
    expect(visibleText(c4)).toContain('Edge <jwt> boundary');
    expect(visibleText(c4)).not.toContain('&lt;jwt&gt;');
  }, 30000);

  it('stateDiagram a erDiagram: label s pseudo-tagom nie je roztrhaný', async () => {
    const state = await renderDiagram(
      'pt-204-state',
      'stateDiagram-v2\n  [*] --> S1 : note <jwt> here\n  S1 --> [*]',
    );
    expect(visibleText(state)).toContain('note <jwt> here');

    const er = await renderDiagram(
      'pt-204-er',
      'erDiagram\n  CUSTOMER ||--o{ ORDER : "places <jwt>"',
    );
    expect(visibleText(er)).toContain('places <jwt>');
  }, 30000);

  it('výstup je aj po oprave čistý pre sink sanitizáciu', async () => {
    const svg = await renderDiagram(
      'pt-204-sink',
      'flowchart TD\n  A["Bearer <jwt>"] --> B["<b onmouseover=window.__pt204=1>b</b>"]',
    );
    expect(sanitizeDiagramSvg(svg)).toBe(svg);
    expect(svg).not.toMatch(/\son[a-z]+\s*=/i);
    expect((window as unknown as Record<string, unknown>).__pt204).toBeUndefined();
  }, 30000);
});
