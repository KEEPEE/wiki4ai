/**
 * WIKI4AI-204: pseudo-tag v Mermaid labele sa musí zobrazit doslovne.
 *
 * Autori píšu do labelov pseudo-tagy, ktoré nie sú HTML — `<jwt>`, `<enum>`,
 * `<selectionid>`. Mermaid ich parsí ako HTML element a sank (jeho vlastný
 * `strict` DOMPurify pas aj naša `sanitizeDiagramSvg`) element odhodí. Výsledok
 * je tichá strata textu: z `Authorization: header Bearer <jwt>` zostane
 * `Authorization: header Bearer `. Zmerané živým renderom; na dev to postihlo
 * dokumenty 222, 359, 456.
 *
 * ## Oprava
 *
 * Ešte pred odovzdaním kódu Mermaidu sa každý token, ktorý vyzerá ako HTML tag
 * a ktorý by sank **rozhodne odhodil**, prepíše na Mermaid vlastnú entity
 * syntaxiu `#lt;` / `#gt;`. Mermaid ju dekóduje na `<` / `>` a tie už do DOM
 * idú ako text, teda sa zobrazia doslovne.
 *
 * ## Prečo `#lt;` a nie `&lt;`
 *
 * `&lt;` je bežná HTML entity a Mermaid s ňou zaobchádza v rôznych diagramoch
 * rôzne — zmerané na Mermaide 11.15 na všetkých typoch, ktoré testovacia
 * infraštruktúra zvládne vykresliť:
 *
 *  - `sequenceDiagram`: `&lt;jwt&gt;` je **parse error** (parser rozbije `;` v
 *    entite), pritom surové `<jwt>` sa tam už dnes zobrazuje správne;
 *  - `journey`: `&lt;jwt&gt;` je tiež parse error;
 *  - `gantt`, `pie`, `C4Context`, `gitGraph`, `timeline`, `quadrantChart`,
 *    `xychart-beta`, `packet`: `&lt;` sa **dvojmo escapuje** a používateľ vidí
 *    `&lt;jwt&gt;` v texte;
 *  - `stateDiagram`: `&lt;jwt&gt;` sa roztrhá na `;jwt>`, lebo `;` tam končí
 *    príkaz.
 *
 * `#lt;` je jediný tvar, ktorý **všech** nameraných typov (flowchart, graph,
 * classDiagram, stateDiagram, stateDiagram-v2, erDiagram, gantt, journey, pie,
 * requirementDiagram, gitGraph, C4Context, timeline, quadrantChart,
 * xychart-beta, packet, block-beta, sequenceDiagram) vykreslí doslovne a
 * nevyvolá ani jednu chybu parsovania. Preto sa používa on a nie je
 * potrebné rozlišovať typ diagramu.
 *
 * ## Prečo je to bezpečné voči skutočnej Mermaid syntaxi
 *
 * Menia sa **iba** tokeny, ktoré by sank odhodil aj dnes — teda tie, ktoré dnes
 * znamenajú stratu textu. Tag, ktorý sank ponechá (`<br/>`, `<b>`, `<i>`,
 * `<span>`, `<a>`, `<div>`, `<table>`, …), sa netýka. Token navyše musí naozaj
 * vyzerať ako tag:
 *
 *  - regex vyžaduje `<` + písmeno, takže šípky `-->`, `<-->`, `-->>`, `-->|x|`,
 *    `||--o{`, `<|`, `<|--` a porovnanie `a < b` tokenom nie sú;
 *  - prvá alternácia zje Mermaid stereotypy `<<interface>>`, `<<choice>>`,
 *    `<<abstract>>` (dva `<` a dva `>`) ako celok a vráti ich bez zmeny — bez
 *    nej by vnútro `<<interface>>` vyzerelo ako tag `<interface>` a stereotyp
 *    by sa roztrhol na `<#lt;interface#gt;>`.
 *
 * ## Prečo je orákulum DOMPurify a nie zoznam mien
 *
 * Rozhodnutie „je to HTML tag, alebo pseudo-tag?“ nepatrí nám. Pýta sa ho
 * DOMPurify — a presne tá istá knižnica s tou istou konfiguráciou ako vo
 * `sanitizeDiagramSvg` ten element neskôr odhodí alebo ponechá. Vlastný zoznam
 * povolených značiek by znamenal drift medzi tým, čo zobrazujeme, a tým, čo
 * sank prepúšťa. Orákulum sa cacheuje po mene tagu, takže za diagram zaplatíme
 * jednu sanitizáciu na unikátne meno.
 */

import DOMPurify from 'dompurify';
import { DIAGRAM_SVG_CONFIG } from './svgSanitizer';

/**
 * Token, ktorý vyzerá ako HTML tag: `<name>`, `</name>`, `<name attr=x>`,
 * `<name/>`. `[^<>]*` po atribútoch zabezpečuje, že sa nikdy neprepne cez
 * hranicu ďalšieho tagu, a `<` nasledované písmenom vylučuje šípky.
 *
 * Prvá alternácia (`<<…>>`) nie je dekorácia: Mermaid stereotypy
 * `<<interface>>` / `<<choice>>` by inak vnútro `<interface>` vyzerelo ako
 * tag a stereotyp by sa roztrhol. Nájdené `<<…>>` sa vracia bez zmeny.
 */
const TAG_LIKE_TOKEN = /<<[^<>]*>>|<(\/?)([a-zA-Z][a-zA-Z0-9_-]*)(\s[^<>]*)?(\/?)>/g;

/** Cache: meno tagu (malé) → ponechá ho sank? */
const keptTagCache = new Map<string, boolean>();

/**
 * @returns true, ak by DOMPurify element tejto značky ponechal — teda že ide o
 *          skutočné HTML, nie o pseudo-tag.
 */
function isRealHtmlTag(name: string): boolean {
  const tag = name.toLowerCase();
  const cached = keptTagCache.get(tag);
  if (cached !== undefined) return cached;
  // Konfigurácia je tá istá ako v sinku, aby sa orákulum nemohlo rozísť s tým,
  // čo sa skutočne dostane do `dangerouslySetInnerHTML`.
  const kept = DOMPurify.sanitize(`<${tag}>x</${tag}>`, DIAGRAM_SVG_CONFIG).includes(`<${tag}`);
  keptTagCache.set(tag, kept);
  return kept;
}

/**
 * Prepíše pseudo-tagy v Mermaid zdroji na `#lt;` / `#gt;`, aby sa zobrazili
 * doslovne. Kód bez `<` vracia bez zmeny (rovnaká inštancia reťazca).
 *
 * Volá sa len na ceste do `mermaid.render` — do DB sa nič neprepisuje,
 * autoritný obsah dokumentu zostáva v backendi nedotknutý.
 */
export function escapeMermaidPseudoTags(code: string): string {
  if (!code.includes('<')) return code;
  return code.replace(
    TAG_LIKE_TOKEN,
    (whole, slash: string, name: string, attrs = '', selfClose: string) => {
      // Stereotyp `<<…>>` nie je tag — Mermaid z neho robí «…».
      if (whole.startsWith('<<')) return whole;
      return isRealHtmlTag(name) ? whole : `#lt;${slash}${name}${attrs}${selfClose}#gt;`;
    },
  );
}
