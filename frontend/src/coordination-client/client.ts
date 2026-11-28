/**
 * Tenký typovaný klient nad koordinačným API (WIKI4AI-235 vrstva 3 — TS vrstva).
 *
 * Zrkadlo python klienta `mcp-server/wiki4ai_client.py`: jedna metóda = jedna
 * operácia deklarovaná v `docs/openapi/coordination-api.json` (vrstva 1),
 * 54 metód = 54 operácií snapshotu 1:1. Žiadna logika navyše: žiadne retry,
 * žiadne paginčné slučky, žiadne cacheovanie. Kurzor je hodnota, ktorú volajúci
 * podá a server vráti — GET nikdy neposúva kurzor ani seen-marker (D-85).
 *
 * Test zhody (`conformance.test.ts`) je červený, ak táto mapa zavolá
 * (METÓDA, CESTA), ktorú snapshot nedeklaruje, alebo ak snapshotová operácia
 * nemá v tejto mape metódu. Pridáš REST operáciu → regeneruj snapshot
 * (`-Dcontract.update=true`) a pridaj metódu v tom istom MR.
 *
 * Autentizácia: token len z premennej prostredia WIKI4AI_TOKEN (alebo z
 * argumentu konštruktora) — nikdy ho nevkladaj do príkazového riadka ani do
 * dokumentu. Základná URL: WIKI4AI_BASE_URL (predvolená dev zásuvka).
 * Preprava je vstrúkovateľná: testy vstrčia záznamovú prepravu bez siete.
 *
 * Toto NIE je API vrstva frontendu (`src/services/apiClient.ts`) — je to
 * samostatná vrstva pre harnessy: frontend ju neimportuje, preto nezasahuje
 * do buildu aplikácie.
 */

export type CoordMethod = 'GET' | 'POST' | 'PUT' | 'DELETE';
type Id = string | number;
type Body = Record<string, unknown>;

/** Vstrúkovateľná preprava: test bez siete ju mení za záznamovú. */
export type Transport = (method: CoordMethod, path: string, body?: Body, accept?: string) => unknown | Promise<unknown>;

export interface CoordinationClientOptions {
  baseUrl?: string;
  token?: string;
  transport?: Transport;
}

export const DEFAULT_BASE_URL = 'http://192.0.2.219:8086/api';

/** Jeden úsek cesty — kódovaný, aby id nemohlo uniesť do ďalšieho úseku. */
export const seg = (value: Id): string => encodeURIComponent(String(value));

const query = (pairs: Record<string, string | number | undefined>): string => {
  const parts = Object.entries(pairs)
    .filter(([, value]) => value !== undefined)
    .map(([key, value]) => `${key}=${encodeURIComponent(String(value))}`);
  return parts.length > 0 ? `?${parts.join('&')}` : '';
};

/** Volania 1:1 so snapshotom. Súkromné _* nie sú operácie — test zhody ich ignoruje. */
export class CoordinationClient {
  readonly baseUrl: string;
  readonly token: string | undefined;
  private readonly _transport: Transport;

  constructor(options: CoordinationClientOptions = {}) {
    this.baseUrl = (options.baseUrl ?? process.env.WIKI4AI_BASE_URL ?? DEFAULT_BASE_URL).replace(/\/+$/, '');
    this.token = options.token ?? process.env.WIKI4AI_TOKEN;
    this._transport = options.transport ?? ((m, p, b, a) => this._fetchTransport(m, p, b, a));
  }

  // ---- preprava --------------------------------------------------------------
  private async _fetchTransport(method: CoordMethod, path: string, body?: Body, accept?: string): Promise<unknown> {
    if (!this.token) throw new Error('no token: set WIKI4AI_TOKEN or pass token to the client');
    const headers: Record<string, string> = { Authorization: `Bearer ${this.token}` };
    if (body !== undefined) headers['Content-Type'] = 'application/json';
    if (accept) headers['Accept'] = accept;
    const response = await fetch(this.baseUrl + path, {
      method,
      headers,
      body: body === undefined ? undefined : JSON.stringify(body),
    });
    const raw = await response.text();
    if (!response.ok) throw new Error(`${method} ${path} -> HTTP ${response.status}`);
    if (accept === 'text/markdown') return raw;
    return raw ? JSON.parse(raw) : null;
  }

  protected _call(method: CoordMethod, path: string, body?: Body, accept?: string): Promise<unknown> {
    return Promise.resolve(this._transport(method, path, body, accept));
  }

  // ---- actors ----------------------------------------------------------------
  actorsList(status?: string): Promise<unknown> {
    return this._call('GET', `/v1/actors${query({ status })}`);
  }

  actorCreate(body: Body): Promise<unknown> {
    return this._call('POST', '/v1/actors', body);
  }

  actorWhoami(): Promise<unknown> {
    return this._call('GET', '/v1/actors/whoami');
  }

  actorGet(actorId: Id): Promise<unknown> {
    return this._call('GET', `/v1/actors/${seg(actorId)}`);
  }

  actorUpdate(actorId: Id, body: Body): Promise<unknown> {
    return this._call('PUT', `/v1/actors/${seg(actorId)}`, body);
  }

  actorDelete(actorId: Id): Promise<unknown> {
    return this._call('DELETE', `/v1/actors/${seg(actorId)}`);
  }

  actorHeartbeat(actorId: Id, body?: Body): Promise<unknown> {
    return this._call('POST', `/v1/actors/${seg(actorId)}/heartbeat`, body);
  }

  // WIKI4AI-232: adaptér harnessu hlási zdravie relácie. Metóda existuje preto, lebo
  // conformance test vyžaduje metódu pre každú operáciu snapshotu — nie preto, že by
  // ju volal UI (agent ju nevolá, preto je v KNOWN_GAPS parity ratchetu).
  actorEventReport(actorId: Id, body?: Body): Promise<unknown> {
    return this._call('POST', `/v1/actors/${seg(actorId)}/events`, body);
  }

  actorEvents(actorId: Id, page?: number, size?: number): Promise<unknown> {
    return this._call('GET', `/v1/actors/${seg(actorId)}/events${query({ page, size })}`);
  }

  actorAlerts(actorId: Id, page?: number, size?: number): Promise<unknown> {
    return this._call('GET', `/v1/actors/${seg(actorId)}/alerts${query({ page, size })}`);
  }

  actorWakeGet(handle: string): Promise<unknown> {
    return this._call('GET', `/v1/actors/${seg(handle)}/wake`);
  }

  actorWakeSet(handle: string, body: Body): Promise<unknown> {
    return this._call('PUT', `/v1/actors/${seg(handle)}/wake`, body);
  }

  actorWakeLog(handle: string, page?: number, size?: number): Promise<unknown> {
    return this._call('GET', `/v1/actors/${seg(handle)}/wake/log${query({ page, size })}`);
  }

  actorTokensDelete(actorId: Id): Promise<unknown> {
    return this._call('DELETE', `/v1/actors/${seg(actorId)}/tokens`);
  }

  // ---- inbox (GET nikdy neposúva seen-marker; mark-seen je POST) -------------
  inboxPoll(actorId: Id, cursor?: string, limit?: number): Promise<unknown> {
    return this._call('GET', `/v1/actors/${seg(actorId)}/inbox${query({ cursor, limit })}`);
  }

  inboxMarkSeen(actorId: Id, body?: Body): Promise<unknown> {
    return this._call('POST', `/v1/actors/${seg(actorId)}/inbox/mark-seen`, body);
  }

  inboxUnseen(actorId: Id): Promise<unknown> {
    return this._call('GET', `/v1/actors/${seg(actorId)}/inbox/unseen`);
  }

  // checkpoint (WIKI4AI-226): GET, teda nikdy neposúva kurzor ani seen-marker (D-85)
  actorCheckpointResume(actorId: Id, workItemId?: number): Promise<unknown> {
    return this._call('GET', `/v1/actors/${seg(actorId)}/checkpoint-resume${query({ workItemId })}`);
  }

  // ---- project actors ----------------------------------------------------------
  projectActorsList(projectId: Id, role?: string): Promise<unknown> {
    return this._call('GET', `/v1/projects/${seg(projectId)}/actors${query({ role })}`);
  }

  projectActorCreate(projectId: Id, body: Body): Promise<unknown> {
    return this._call('POST', `/v1/projects/${seg(projectId)}/actors`, body);
  }

  projectActorNext(projectId: Id): Promise<unknown> {
    return this._call('GET', `/v1/projects/${seg(projectId)}/actors/me/next`);
  }

  projectActorUpdate(projectId: Id, actorId: Id, body: Body): Promise<unknown> {
    return this._call('PUT', `/v1/projects/${seg(projectId)}/actors/${seg(actorId)}`, body);
  }

  projectActorDelete(projectId: Id, actorId: Id): Promise<unknown> {
    return this._call('DELETE', `/v1/projects/${seg(projectId)}/actors/${seg(actorId)}`);
  }

  projectActorSetAlias(projectId: Id, actorId: Id, body: Body): Promise<unknown> {
    return this._call('PUT', `/v1/projects/${seg(projectId)}/actors/${seg(actorId)}/alias`, body);
  }

  projectActorQueueGet(projectId: Id, actorId: Id): Promise<unknown> {
    return this._call('GET', `/v1/projects/${seg(projectId)}/actors/${seg(actorId)}/queue`);
  }

  projectActorQueueSet(projectId: Id, actorId: Id, body: Body): Promise<unknown> {
    return this._call('POST', `/v1/projects/${seg(projectId)}/actors/${seg(actorId)}/queue`, body);
  }

  // ---- project feeds -----------------------------------------------------------
  projectEvents(projectId: Id, cursor?: string, limit?: number): Promise<unknown> {
    return this._call('GET', `/v1/projects/${seg(projectId)}/events${query({ cursor, limit })}`);
  }

  projectAgentBrief(slug: string, actor?: string, rules?: string, plan?: string, decisions?: string): Promise<unknown> {
    return this._call('GET', `/v1/projects/${seg(slug)}/agent-brief${query({ actor, rules, plan, decisions })}`, undefined, 'text/markdown');
  }

  // ---- resources / reservations --------------------------------------------------
  resourceList(): Promise<unknown> {
    return this._call('GET', '/v1/resources');
  }

  resourceCreate(body: Body): Promise<unknown> {
    return this._call('POST', '/v1/resources', body);
  }

  resourceGet(key: string): Promise<unknown> {
    return this._call('GET', `/v1/resources/${seg(key)}`);
  }

  resourceUpdate(key: string, body: Body): Promise<unknown> {
    return this._call('PUT', `/v1/resources/${seg(key)}`, body);
  }

  resourceDelete(key: string): Promise<unknown> {
    return this._call('DELETE', `/v1/resources/${seg(key)}`);
  }

  reservationList(key: string): Promise<unknown> {
    return this._call('GET', `/v1/resources/${seg(key)}/reservations`);
  }

  reservationCreate(key: string, body: Body): Promise<unknown> {
    return this._call('POST', `/v1/resources/${seg(key)}/reserve`, body);
  }

  reservationRelease(reservationId: Id): Promise<unknown> {
    return this._call('POST', `/v1/reservations/${seg(reservationId)}/release`);
  }

  // ---- availability (WIKI4AI-251 MR1) ---------------------------------------------
  // Plán hovorí o tom, KEDY má zdroj byť hore — je sesterskou otázkou k ledgeru slotov,
  // nie jeho súčasťou. MR1 nič nevypína: scheduled_off je derived stav, nie offline.
  // Odvodený stav je slovník karty: available | scheduled_off | override_on | override_off.
  resourceAvailabilityGet(key: string): Promise<unknown> {
    return this._call('GET', `/v1/resources/${seg(key)}/availability`);
  }

  resourceAvailabilitySet(key: string, body: Body): Promise<unknown> {
    return this._call('PUT', `/v1/resources/${seg(key)}/availability`, body);
  }

  // Výnimka má SMER: `mode` ('on' | 'off') je povinné pole tela a default nemá —
  // 'on' = zdroj je v okne dostupný, 'off' = nie je (údržba). Smer prebíja okno oboma
  // smermi. Odpoveď nesie `mode` (smer) a `status` (open/closed, či riadok výnimky ešte
  // žije); `state` v tele požiadavky už neexistuje.
  resourceOverrideAdd(key: string, body: Body): Promise<unknown> {
    return this._call('POST', `/v1/resources/${seg(key)}/override`, body);
  }

  resourceSchedule(key: string, transitions?: number): Promise<unknown> {
    return this._call('GET', `/v1/resources/${seg(key)}/schedule/next${query({ transitions })}`);
  }

  // ---- window actions & actor availability (WIKI4AI-251 MR2) ----------------------
  // Wiki akcie NIKDY nevykonáva. `actions*` je deklarácia (čo má adapter urobiť pri
  // otvorení/zavretí okna) a `dueActions` je poll, ktorý tie hrany zverejní. Adapter
  // (Mac mini WoL, .207 night-off) ich číta a vykoná — v tomto klientskom API nie je
  // žiadny "run it now" príkaz, a to nie je zabudnutie, ale hranica.
  // `due-actions` je literálny úsek cesty, nie {key}: preto metóda bez seg().
  resourceActionsGet(key: string): Promise<unknown> {
    return this._call('GET', `/v1/resources/${seg(key)}/actions`);
  }

  // PUT nahrádza OBE hrany naraz — hrana, ktorú telo neobsahuje, sa maže. Patch by
  // nechal adapter vykonávať akciu, ktorú už nikto nechce.
  resourceActionsSet(key: string, body: Body): Promise<unknown> {
    return this._call('PUT', `/v1/resources/${seg(key)}/actions`, body);
  }

  // WIKI4AI-257: `since` je okamih posledného behu volajúceho (state.json adaptéra).
  // Pásmo ±2 min je široké 4 minúty, takže 5-minútový časovač v ňom má medzeru a hranica
  // sa nikdy neponúkne. Server `since` oreže stropom a odpoveď vráti windowStart /
  // windowEnd / sinceCapped, aby bolo vidno pásmo, ktoré sa naozaj prevetrilo; číta sa
  // windowStartUtc / windowEndUtc (WIKI4AI-221), naivný tvar nemá 'Z'.
  resourceDueActions(now?: string, since?: string): Promise<unknown> {
    return this._call('GET', `/v1/resources/due-actions${query({ now, since })}`);
  }

  // WIKI4AI-251 časť E: druhá polovica okruhu. `resourceActionResult` píše ADAPTÉR,
  // ktorý hlási, čo vykonal; `resourceActionResults` je to, čo si UI prečíta.
  // Deklarácia (actionsSet) hovorí, čo sa má stať — toto hovorí, čo sa stalo, a bez
  // tohto rozlíšenia by wiki nevedela povedať 'deklarované, ale nikto to nevykonal'.
  // `skipped_allowlist` je tu samostatný status preto, lebo odmietnutie príkazu je
  // bezpečnostné rozhodnutie hostiteľa (reťazec z DB nie je príkaz), nie chyba.
  // Wiki výsledok perzistuje a NIKDY z neho nadväzuje akciu.
  resourceActionResult(key: string, body: Body): Promise<unknown> {
    return this._call('POST', `/v1/resources/${seg(key)}/action-results`, body);
  }

  resourceActionResults(key: string, limit?: number): Promise<unknown> {
    return this._call('GET', `/v1/resources/${seg(key)}/action-results${query({ limit })}`);
  }

  // WIKI4AI-148: admin nahľad do auditu čítania trezora (tabela V50). Cesta je zámerne
  // MIMO /v1/vault/** — vault matcher púšťa tokeny s vault-grantom a audit je dôkaz,
  // čo také tokeny čítali; prístup len ADMIN (human session alebo plný 'admin' scope).
  // Plochá rodina ako /v1/comments (WIKI4AI-263); parita REST = MCP = CLI = python
  // klient = TS klient je záväzná (D-100).
  vaultReadAudit(actorId?: Id, entryId?: Id, granted?: boolean | string,
                 operation?: string, page?: number, size?: number): Promise<unknown> {
    return this._call('GET', `/v1/vault-read-audit${query({
      actorId, entryId,
      granted: granted === undefined ? undefined : String(granted),
      operation, page, size,
    })}`);
  }

  // Okno aktéra je ten istý tvar a ten istý kalkulátor ako okno zdroja — rovnaká otázka
  // ("kedy to má byť hore") položená agentovi. Bez okna nie je žiadny gating:
  // configured=false znamená "okolo hodiny", nie "nikdy".
  actorAvailabilityGet(actorId: Id): Promise<unknown> {
    return this._call('GET', `/v1/actors/${seg(actorId)}/availability`);
  }

  actorAvailabilitySet(actorId: Id, body: Body): Promise<unknown> {
    return this._call('PUT', `/v1/actors/${seg(actorId)}/availability`, body);
  }

  // Dočasná výnimka z okna aktéra je zároveň pákou, na ktorú odpovedá 409 WINDOW_CLOSING:
  // agent odmietnutý pre zatvárajúce sa okno si okno predĺži tu a ďalší claim sa
  // hodnotí na predĺženom pláne.
  actorOverrideAdd(actorId: Id, body: Body): Promise<unknown> {
    return this._call('POST', `/v1/actors/${seg(actorId)}/override`, body);
  }

  actorScheduleNext(actorId: Id, transitions?: number): Promise<unknown> {
    return this._call('GET', `/v1/actors/${seg(actorId)}/schedule/next${query({ transitions })}`);
  }

  // ---- work items ----------------------------------------------------------------
  workitemList(projectId?: number, status?: string, label?: string, assignee?: number): Promise<unknown> {
    return this._call('GET', `/v1/work-items${query({ projectId, status, label, assignee })}`);
  }

  workitemCreate(body: Body): Promise<unknown> {
    return this._call('POST', '/v1/work-items', body);
  }

  workitemGet(itemId: Id): Promise<unknown> {
    return this._call('GET', `/v1/work-items/${seg(itemId)}`);
  }

  workitemUpdate(itemId: Id, body: Body): Promise<unknown> {
    return this._call('PUT', `/v1/work-items/${seg(itemId)}`, body);
  }

  // WIKI4AI-237: retire s povinným dôvodom a tromi voľbami závislých;
  // 409 CANCEL_REQUIRES_RELEASE na držaných položkách.
  workitemCancel(itemId: Id, body: Body): Promise<unknown> {
    return this._call('POST', `/v1/work-items/${seg(itemId)}/cancel`, body);
  }

  // WIKI4AI-237 gap A: adaptér 231 vytvorí jednu úlohu v trackeri (source
  // jira|github, projectRef = kľúč Jira projektu alebo 'owner/repo') a vrátený
  // ref sa viaže na item. Token trackera nie je argument — číta ho server.
  // 409 ALREADY_BOUND, ak už item externý odkaz má.
  workitemExternalCreate(itemId: Id, body: Body): Promise<unknown> {
    return this._call('POST', `/v1/work-items/${seg(itemId)}/external/create`, body);
  }

  workitemDelete(itemId: Id): Promise<unknown> {
    return this._call('DELETE', `/v1/work-items/${seg(itemId)}`);
  }

  workitemClaim(itemId: Id): Promise<unknown> {
    return this._call('POST', `/v1/work-items/${seg(itemId)}/claim`);
  }

  workitemRelease(itemId: Id, body?: Body): Promise<unknown> {
    return this._call('POST', `/v1/work-items/${seg(itemId)}/release`, body);
  }

  workitemLease(itemId: Id, body?: Body): Promise<unknown> {
    return this._call('POST', `/v1/work-items/${seg(itemId)}/lease`, body);
  }

  workitemComment(itemId: Id, body: Body): Promise<unknown> {
    return this._call('POST', `/v1/work-items/${seg(itemId)}/comments`, body);
  }

  workitemCommentsList(itemId: Id, page?: number, size?: number, kind?: string, needsHuman?: string): Promise<unknown> {
    return this._call('GET', `/v1/work-items/${seg(itemId)}/comments${query({ page, size, kind, needs_human: needsHuman })}`);
  }

  workitemCommentGet(itemId: Id, commentId: Id): Promise<unknown> {
    return this._call('GET', `/v1/work-items/${seg(itemId)}/comments/${seg(commentId)}`);
  }

  // WIKI4AI-263: flat read — comment id je globálne, volajúci nepozná work item.
  commentGetById(commentId: Id): Promise<unknown> {
    return this._call('GET', `/v1/comments/${seg(commentId)}`);
  }

  workitemCommentRetract(itemId: Id, commentId: Id, body: Body): Promise<unknown> {
    return this._call('POST', `/v1/work-items/${seg(itemId)}/comments/${seg(commentId)}/retract`, body);
  }

  workitemApprovalDecision(itemId: Id, requestId: Id, body: Body): Promise<unknown> {
    return this._call('POST', `/v1/work-items/${seg(itemId)}/approvals/${seg(requestId)}/decision`, body);
  }

  workitemDecisions(itemId: Id, page?: number, size?: number, current?: string): Promise<unknown> {
    return this._call('GET', `/v1/work-items/${seg(itemId)}/decisions${query({ page, size, current })}`);
  }

  workitemEvents(itemId: Id, page?: number, size?: number): Promise<unknown> {
    return this._call('GET', `/v1/work-items/${seg(itemId)}/events${query({ page, size })}`);
  }

  workitemChangeList(itemId: Id): Promise<unknown> {
    return this._call('GET', `/v1/work-items/${seg(itemId)}/changes`);
  }

  workitemChangeRegister(itemId: Id, body: Body): Promise<unknown> {
    return this._call('POST', `/v1/work-items/${seg(itemId)}/changes`, body);
  }

  workitemChangeMirror(itemId: Id, changeId: Id, body?: Body): Promise<unknown> {
    return this._call('POST', `/v1/work-items/${seg(itemId)}/changes/${seg(changeId)}/mirror`, body);
  }

  // ---- native dependencies (WIKI4AI-236) -----------------------------------------
  // Brána je na serveri, nie tu: kým je závislosť nesplnená, ready/claim 409.
  // Klient ju nekopíruje — iba volá to, čo deklaruje snapshot.
  workitemDependenciesGet(itemId: Id): Promise<unknown> {
    return this._call('GET', `/v1/work-items/${seg(itemId)}/dependencies`);
  }

  workitemDependenciesAdd(itemId: Id, body: Body): Promise<unknown> {
    return this._call('POST', `/v1/work-items/${seg(itemId)}/dependencies`, body);
  }

  // WIKI4AI-268: dvere von z hrany. 236 mala bránu len na zamykanie — odstrániť
  // hranu dal sa len zrušením jedného z itemov, a to bol ten deadlock.
  workitemDependenciesRemove(itemId: Id, dependsOnId: Id): Promise<unknown> {
    return this._call('DELETE', `/v1/work-items/${seg(itemId)}/dependencies/${seg(dependsOnId)}`);
  }
}
