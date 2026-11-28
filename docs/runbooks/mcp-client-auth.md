# Autentizácia MCP klienta: token nesmie byť v argv

Karta **WIKI4AI-258**. Ako napojiť MCP klienta na wiki4ai tak, aby sa prístupový
údaj nedostal do argumentov procesu, a ako rotovať agent token.

## Prečo

`mcp-remote` sa doteraz dokumentoval takto:

```
npx -y mcp-remote http://<host>:8099/sse --header 'Authorization: Bearer w4a_…' --allow-http
```

Hodnota `--header` je **argument procesu**. argv je čitateľné komukoľvek na stroji:
`ps -ef`, `ps -eo args`, `docker top`, core dumpy, diagnostické výpisy a prepisy
relácií. Pri diagnostike 2026-11-23 sa touto cestou dostal agent token do prepisu
riaditeľa. Skutočnosť je horšia, než karta opisuje: token nie je v jednom procese,
ale v troch úrovniach naraz — `npm exec mcp-remote …`, `sh -c mcp-remote …` aj
`node …/bin/mcp-remote …`.

Pravidlo teda je: **tajný údaj ide do `env`, do `args` ide iba odkaz na neho.**
Prostredie child procesu verejné nie je (`/proc/<pid>/environ` číta len vlastník a
root), argv je svetovo čitateľné.

## Ako to funguje v mcp-remote (overené v zdroji, nie z pamäte)

`mcp-remote` 0.16.7 expanduje `${NAME}` v hodnote hlavičky **sám**, bez shellu:
každá hodnota hlavičky prechádza funkciou `substituteEnvVars` (v `dist/chunk-*.js`,
volanie `headers[key] = substituteEnvVars(value, …)`). Preto
`--header "Authorization: Bearer ${WIKI4AI_MCP_TOKEN}"` funguje aj vtedy, keď
konfigurácia spúšťa `npx` priamo bez shellu — a presne to je prípad DSH aj Claude Code.

Dva okraje, ktoré treba poznať:

- **Premenná nenastavená** → `mcp-remote` napíše
  `Warning: Environment variable 'NAME' not found for header 'Authorization'; leaving ${NAME} as it is`
  a pošle literál `${NAME}`. Server odpovie 401. To varovanie je stopa, nie hádanka.
- **Cache hash** → `mcp-remote` odvodzuje `~/.mcp-auth/mcp-remote-<verzia>/<hash>` z
  URL a hlavičiek, a to **po** expanzii. Zmena tokenu zmení hash, takže rotácia
  zanechá starý adresár. Nie je to chyba; po revoke starého tokenu sa dá zmazať
  `rm -rf ~/.mcp-auth/mcp-remote-*/<stary-hash>`.

## Konfigurácia

### DeepSeek Harness (stdio most cez `mcp-remote`)

V profile (napr. `profiles/web/<profil>.yml`) má MCP klient kľúč `env` a ten sa
dostane do prostredia child procesu — overené na tejto inštancii: child blender MCP
mal v `/proc/<pid>/environ` hodnoty `BLENDER_HOST`/`BLENDER_PORT` z profilu.

```yaml
- id: mcp-wiki4ai
  name: '@deepseek-ai/dsh-mcp-client'
  config:
    serverName: wiki4ai
    transport: stdio
    command: npx
    args:
      - -y
      - mcp-remote
      - http://<host>:8099/sse
      - --header
      - 'Authorization: Bearer ${WIKI4AI_MCP_TOKEN}'
      - --allow-http
    env:
      WIKI4AI_MCP_TOKEN: '<token>'
```

Meno premenné si zvoľte sami; nepoužívajte mená, ktoré si klienti rezervujú
(poznámka pod Claude Code nižšie).

### Claude Code — priamo, bez `mcp-remote` (odporúčané)

Claude Code má natívny transport pre vzdálené MCP servere a pole `headers`, takže
most nie je potrebný a token sa do argv nedostáva vôbec — neexistuje proces, ktorý
by ho niesol:

```json
{
  "mcpServers": {
    "wiki4ai": {
      "type": "sse",
      "url": "http://<host>:8099/sse",
      "headers": {
        "Authorization": "Bearer ${WIKI4AI_MCP_TOKEN}"
      }
    }
  }
}
```

Položka s `url` **musí** mať `type` (`sse`, `http` alebo `ws`); bez neho ju Claude
Code číta ako stdio server a zlyhá.

Claude Code expanduje `${VAR}` a `${VAR:-default}` v `command`, `args`, `env`, `url`
aj `headers` (v `.mcp.json`, `~/.claude.json` aj pri `claude mcp add-json`). Dva
okraje majú priamy dopad na token:

- **Premenná nenastavená bez defaultu** → konfigurácia sa načíta, `claude mcp list`
  hlási chýbajúcu premennú a hodnota sa použije neexpandovaná (literál `${VAR}`).
  Opäť: 401 z nenastavenej premennej, nie pokazený server.
- **Credential premenné sa v `url`/`headers` zámerne neexpandujú** — mená ako
  `ANTHROPIC_API_KEY`, `ANTHROPIC_AUTH_TOKEN`, `AWS_BEARER_TOKEN_BEDROCK`,
  `HTTPS_PROXY`, `NPM_TOKEN` sa načítajú ako prázdne, aby `.mcp.json` projektu
  nemohol odoslať credential, ktorého meno si klient rezervuje. Náš token sa preto
  **nesmie** volať jedno z týchto mien; vlastné meno (`WIKI4AI_MCP_TOKEN`) expanduje
  normálne.

Detaily vrátane `headersHelper` pre dynamické hlavičky sú v sekcii
„Environment variable expansion in `.mcp.json`“ dokumentácie Claude Code.

### Claude Code — ak predsa len potrebujete stdio most

Rovnaké pravidlo: `env` a v args len odkaz.

```json
{
  "mcpServers": {
    "wiki4ai": {
      "type": "stdio",
      "command": "npx",
      "args": [
        "-y", "mcp-remote",
        "http://<host>:8099/sse",
        "--header", "Authorization: Bearer ${WIKI4AI_MCP_TOKEN}",
        "--allow-http"
      ],
      "env": {
        "WIKI4AI_MCP_TOKEN": "<token>"
      }
    }
  }
}
```

### Ktorá konfigurácia sa commituje

`.mcp.json` vo projekte sa bežne commituje, preto v ňom nedávajte hodnotu ani do
`env` — odkážte na premennú shellu, ktorú Claude Code expanduje tiež:

```json
"env": {
  "WIKI4AI_MCP_TOKEN": "${WIKI4AI_MCP_TOKEN}"
}
```

Token potom nežije v súbore pod Gitom, ale v prostredí, ktoré si nastavíte sami
(session, shell rc, trezor). DSH profil sa necommituje a DSH v ňom `${…}`
neexpanduje — hodnotu píšete do `env` priamo a súbor profilu musí byť čitateľný len
vlastníkovi (na tejto inštancii je `0600`). Expanziu `${VAR}` v hlavičke aj tak robí
`mcp-remote`, a to z prostredia, ktoré mu DSH pripravil.

## Overenie, že token v argv nie je

```bash
ps -eo args | grep -i "mcp-remote" | grep -v grep
```

Správny výsledok neobsahuje žiadny `w4a_` ani `Bearer` s hodnotou — len
`… --header Authorization: Bearer ${WIKI4AI_MCP_TOKEN} --allow-http`. Treba pozrieť
**všetky** úrovne (`npm exec`, `sh -c`, `node`), nie len tú poslednú.

Že hodnota skutočne prišla do childa:

```bash
tr '\0' '\n' < /proc/$(pgrep -f 'bin/mcp-remote' | head -1)/environ | grep -c WIKI4AI_MCP_TOKEN
```

`1` znamená, že premenná je nastavená. Hodnotu zámerne netlačíme — tá patrí do
trezora, nie do terminálu.

## Rotácia agent tokenu

1. **Vytvoriť nový** token (správa tokenov v UI, alebo `POST /api/v1/agent-tokens`);
   plaintext sa ukáže raz, uložiť ho do trezora hneď.
2. **Prepísať konfiguráciu** klienta — hodnota v `env`, nie v args.
3. **Reštartovať** MCP klienta (DSH: nový agent / restart harnessu; Claude Code:
   reconnect, istota je restart relácie). Most `mcp-remote` sa v bežiacej relácii
   noreštartuje sám a po strate SSE session sa neozve (`HTTP 404: Could not find
   session`), takže reštart je nutný, nie voliteľný.
4. **Overiť**, že volanie prechádza a že `ps -eo args` neukazuje token.
5. **Revoke starý** token (kill switch) a overiť, že stará cesta vráti 401.
6. Voliteľné upratovanie: zmazať starý `~/.mcp-auth/mcp-remote-*/<hash>` adresár.

Poradie 4 pred 5 nie je formalita: revoke pred overením znamená, že pri preklepe v
`env` zostane agent bez prístupu a bez funkčného tokenu, ktorý by ho mal.

## Rovnaká pasca v shelli: curl

`curl --header "PRIVATE-TOKEN: $GITLAB_TOKEN"` expanduje shell a token je v argv
curlu — krátko, ale merateľne. curl 8.5 vie prečítať hlavičku zo súboru (overené na
tejto inštancii: `-H @file`, chýbajúci súbor je exit 26):

```bash
printf 'PRIVATE-TOKEN: %s\n' "$GITLAB_TOKEN" > /tmp/h.txt && chmod 600 /tmp/h.txt
curl -H @/tmp/h.txt https://…/api/v4/projects/87
```

## Čo strážny test nenechá zapadnúť

`mcp-server/tests/test_docs_mcp_auth_hygiene.py` kontroluje, že README ani `docs/**`
nikde neučia vkladať secret do `--header` v args, a že bezpečný tvar (`${…}` + `env`)
je v README skutočne dokumentovaný. Dokumentácia bola totiž ten kanál, ktorým sa
nezabezpečený tvar širil.
