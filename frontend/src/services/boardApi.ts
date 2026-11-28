/**
 * WIKI4AI-161 / WIKI4AI-162: API service of the coordination layer.
 *
 * Every function here maps 1:1 onto one documented, live-verified endpoint:
 *
 *   listWorkItems()        -> GET /api/v1/work-items?projectId=&status=&label=&assignee=
 *   getWorkItem(id)        -> GET /api/v1/work-items/{id}
 *   listWorkItemEvents(id) -> GET /api/v1/work-items/{id}/events
 *   listWorkItemComments() -> GET /api/v1/work-items/{id}/comments?kind=&needs_human=
 *   listActors()           -> GET /api/v1/actors
 *   getWhoami()            -> GET /api/v1/actors/whoami
 *   listResources()        -> GET /api/v1/resources
 *   listReservations(key)  -> GET /api/v1/resources/{key}/reservations
 *
 * Filters of /work-items are ANDed by the backend, `label` is matched as a whole
 * token (not a substring) and an unknown `status` is a 400 — so the UI sends the
 * values it received from the API and never invents its own.
 *
 * ── SECURITY (WIKI4AI-177) ───────────────────────────────────────────────────
 * `WorkItemDTO.claimToken` is a 64-character lease secret and the backend still
 * returns it in GET responses (that is the open bug WIKI4AI-177). This service is
 * the single choke point that drops it: `toWorkItem()` copies an explicit allow-list
 * of fields, so the secret never enters the hook layer, never reaches a component
 * and cannot be spread into JSX, a `title` or a `data-*` attribute by accident.
 * The UI shows `leaseExpiresAt` — the lease is a deadline, and a deadline is not a
 * secret.
 */

import { apiGet, apiPost, apiPut } from './apiClient';

const API_BASE_URL = import.meta.env.VITE_API_URL || '/api/v1';

// ── Vocabulary of the coordination layer (mirrors the backend constants) ─────

/** `work_items.status` — the eight states of the state machine (WIKI4AI-140). */
export const WORK_ITEM_STATUSES = [
  'backlog',
  'ready',
  'claimed',
  'running',
  'review',
  'done',
  'blocked',
  'cancelled',
] as const;

export type WorkItemStatus = (typeof WORK_ITEM_STATUSES)[number];

/** `work_item_comments.kind` — the kinds (WIKI4AI-148; WIKI4AI-240 added 'approval_request'). */
export const COMMENT_KINDS = [
  'status',
  'blocker',
  'result',
  'handoff',
  'note',
  'decision',
  'approval_request',
] as const;

export type WorkItemCommentKind = (typeof COMMENT_KINDS)[number];

/** `actors.status` — what the presence dot is derived from (WIKI4AI-131). */
export const ACTOR_STATUSES = ['active', 'paused', 'archived'] as const;

export type ActorStatus = (typeof ACTOR_STATUSES)[number];

/** `work_item_events.event` — the timeline vocabulary (WIKI4AI-146). */
export const WORK_ITEM_EVENTS = [
  'created',
  'status_changed',
  'claimed',
  'claim_released',
  'lease_extended',
  'lease_expired',
  'stale_claim_cleared',
  'deleted',
] as const;

// ── DTOs ─────────────────────────────────────────────────────────────────────

/**
 * One work item, as the UI is allowed to see it.
 *
 * Deliberately narrower than the backend DTO: `claimToken` is not a field of this
 * type at all (see the SECURITY note above), so no component can read it even by
 * mistake. `leaseExpiresAt` is the field the board renders instead.
 */
export interface WorkItemDTO {
  id: number;
  projectId: number;
  title: string;
  body: string | null;
  status: string;
  priority: string | null;
  labels: string[];
  parentId: number | null;
  externalRef: string | null;
  assigneeActorId: number | null;
  /** Lease deadline of the current claim, or null when the item is not claimed. */
  leaseExpiresAt: string | null;
  createdByUserId: number | null;
  createdByActorId: number | null;
  updatedByActorId: number | null;
  createdAt: string | null;
  updatedAt: string | null;
  version: number | null;
}

/** One entry of the append-only timeline (GET /work-items/{id}/events). */
export interface WorkItemEventDTO {
  id: number;
  workItemId: number;
  actorId: number | null;
  event: string;
  fromStatus: string | null;
  toStatus: string | null;
  /** The event's own JSON detail, passed through as the string it is stored as. */
  payload: string | null;
  createdAt: string | null;
}

/** One immutable comment (GET /work-items/{id}/comments). */
export interface WorkItemCommentDTO {
  id: number;
  workItemId: number;
  authorActorId: number | null;
  kind: string;
  body: string;
  /** Structured details of the kind; null for a comment that carries no payload. */
  payload: Record<string, unknown> | null;
  createdAt: string | null;
  /**
   * WIKI4AI-217: true when the comment was retracted (withdrawn by its author or an
   * admin). Absent on every comment that was never retracted — the backend adds the
   * field only to retracted ones. The comment stays in the list and in the audit;
   * it is only dropped from actors' inbox streams.
   */
  retracted?: boolean;
  /** WIKI4AI-217: id of the append-only retraction comment that withdrew this one. */
  retractedBy?: number;
  /** WIKI4AI-217: why the comment was withdrawn, from the retraction's payload. */
  retractionReason?: string | null;
  /**
   * WIKI4AI-240: derived status of an `approval_request` comment — 'pending' while
   * nobody decided, 'approved' or 'denied' after the Approve/Deny decision. Present
   * only on approval_request comments; other kinds never carry it (NON_NULL on the
   * backend, D-85).
   */
  approvalStatus?: 'pending' | 'approved' | 'denied';
  /** WIKI4AI-240: id of the decision comment that answered this request. */
  decisionCommentId?: number;
  /** WIKI4AI-240: the decision's reason (its payload 'why'). */
  decisionReason?: string | null;
}

/** One actor (GET /actors). Only the fields the board needs are declared. */
export interface ActorDTO {
  id: number;
  handle: string;
  displayName: string | null;
  kind: string | null;
  status: string;
  /** Presence from the last heartbeat: 'idle' | 'working' | 'busy' (WIKI4AI-133). */
  presenceStatus: string | null;
  presenceNote: string | null;
  lastSeenAt: string | null;
}

/** Identity of the caller (GET /actors/whoami). */
export interface ActorWhoamiDTO {
  userId: number | null;
  username: string | null;
  actorId: number | null;
  handle: string | null;
  kind: string | null;
  scopes: string[];
}

/** One resource and its live capacity (GET /resources, WIKI4AI-155). */
export interface ResourceDTO {
  id: number;
  key: string;
  name: string | null;
  kind: string | null;
  capacity: number | null;
  activeSlots: number | null;
  enabled: boolean | null;
  availableSlots: number | null;
  createdAt: string | null;
}

/** One capacity holding (GET /resources/{key}/reservations, WIKI4AI-155..157). */
export interface ReservationDTO {
  id: number;
  resourceId: number;
  resourceKey: string;
  actorId: number | null;
  workItemId: number | null;
  slots: number | null;
  reason: string | null;
  expiresAt: string | null;
  /** Null while the holding is live; omitted from the JSON when null. */
  releasedAt?: string | null;
  createdAt: string | null;
}

// ── Query shapes ─────────────────────────────────────────────────────────────

export interface WorkItemFilters {
  projectId?: number | null;
  status?: string | null;
  /** Whole-token match on the backend — a substring is not a label filter. */
  label?: string | null;
  assignee?: number | null;
}

export interface CommentQuery {
  kind?: string | null;
  /** `needs_human` is a payload filter of kind=blocker (WIKI4AI-151). */
  needsHuman?: boolean | null;
  page?: number;
  size?: number;
}

// ── Response normalization ───────────────────────────────────────────────────

/**
 * `GET /work-items/{id}/events` and `GET /work-items/{id}/comments` answer with a
 * Spring `Page` (`{ content: [...], totalElements: … }`), while `/work-items`,
 * `/actors` and `/resources` answer with a plain array. This helper accepts both
 * shapes and returns the rows; it never synthesizes a row that the API did not send.
 */
export function unwrapPage<T>(body: unknown): T[] {
  if (Array.isArray(body)) return body as T[];
  if (body && typeof body === 'object' && Array.isArray((body as { content?: unknown }).content)) {
    return (body as { content: T[] }).content;
  }
  return [];
}

/**
 * The allow-list copy that keeps the claim secret out of the app (WIKI4AI-177).
 * Fields are read one by one on purpose: a spread of the raw response would carry
 * `claimToken` into the UI, and a UI field is a UI field that can be rendered.
 */
export function toWorkItem(raw: unknown): WorkItemDTO {
  const r = (raw ?? {}) as Record<string, unknown>;
  return {
    id: numberOrNull(r.id) ?? 0,
    projectId: numberOrNull(r.projectId) ?? 0,
    title: typeof r.title === 'string' ? r.title : '',
    body: typeof r.body === 'string' ? r.body : null,
    status: typeof r.status === 'string' ? r.status : '',
    priority: typeof r.priority === 'string' ? r.priority : null,
    labels: Array.isArray(r.labels) ? r.labels.filter((l): l is string => typeof l === 'string') : [],
    parentId: numberOrNull(r.parentId),
    externalRef: typeof r.externalRef === 'string' ? r.externalRef : null,
    assigneeActorId: numberOrNull(r.assigneeActorId),
    leaseExpiresAt: typeof r.leaseExpiresAt === 'string' ? r.leaseExpiresAt : null,
    createdByUserId: numberOrNull(r.createdByUserId),
    createdByActorId: numberOrNull(r.createdByActorId),
    updatedByActorId: numberOrNull(r.updatedByActorId),
    createdAt: typeof r.createdAt === 'string' ? r.createdAt : null,
    updatedAt: typeof r.updatedAt === 'string' ? r.updatedAt : null,
    version: numberOrNull(r.version),
  };
}

function numberOrNull(value: unknown): number | null {
  return typeof value === 'number' && Number.isFinite(value) ? value : null;
}

function qs(params: Record<string, string | number | undefined>): string {
  const search = new URLSearchParams();
  for (const [key, value] of Object.entries(params)) {
    if (value !== undefined && value !== null && `${value}` !== '') search.set(key, `${value}`);
  }
  const s = search.toString();
  return s ? `?${s}` : '';
}

// ── Endpoints ────────────────────────────────────────────────────────────────

/** GET /api/v1/work-items — filters are ANDed server-side. */
export async function listWorkItems(filters: WorkItemFilters = {}): Promise<WorkItemDTO[]> {
  const url =
    `${API_BASE_URL}/work-items` +
    qs({
      projectId: filters.projectId ?? undefined,
      status: filters.status ?? undefined,
      label: filters.label ?? undefined,
      assignee: filters.assignee ?? undefined,
    });
  const body = await apiGet<unknown>(url);
  return unwrapPage<unknown>(body).map(toWorkItem);
}

/** GET /api/v1/work-items/{id}. 404 for an item the caller cannot see. */
export async function getWorkItem(id: number): Promise<WorkItemDTO> {
  const body = await apiGet<unknown>(`${API_BASE_URL}/work-items/${id}`);
  return toWorkItem(body);
}

/** GET /api/v1/work-items/{id}/events — newest page first; the UI sorts chronologically. */
export async function listWorkItemEvents(
  id: number,
  options: { page?: number; size?: number } = {},
): Promise<WorkItemEventDTO[]> {
  const url =
    `${API_BASE_URL}/work-items/${id}/events` +
    qs({ page: options.page ?? 0, size: options.size ?? 100 });
  return unwrapPage<WorkItemEventDTO>(await apiGet<unknown>(url));
}

/**
 * GET /api/v1/work-items/{id}/comments
 * `kind` is a column filter; `needs_human` is decoded from the payload by the
 * backend (WIKI4AI-151) and is only meaningful together with kind=blocker.
 */
export async function listWorkItemComments(
  id: number,
  options: CommentQuery = {},
): Promise<WorkItemCommentDTO[]> {
  const url =
    `${API_BASE_URL}/work-items/${id}/comments` +
    qs({
      kind: options.kind ?? undefined,
      needs_human: options.needsHuman === undefined ? undefined : String(options.needsHuman),
      page: options.page ?? 0,
      size: options.size ?? 100,
    });
  return unwrapPage<WorkItemCommentDTO>(await apiGet<unknown>(url));
}

/** GET /api/v1/actors — optional status filter. */
export async function listActors(status?: string | null): Promise<ActorDTO[]> {
  const body = await apiGet<unknown>(`${API_BASE_URL}/actors` + qs({ status: status ?? undefined }));
  return unwrapPage<ActorDTO>(body);
}

/** GET /api/v1/actors/whoami — the caller's identity as the credential describes it. */
export async function getWhoami(): Promise<ActorWhoamiDTO> {
  return apiGet<ActorWhoamiDTO>(`${API_BASE_URL}/actors/whoami`);
}

/** GET /api/v1/resources — capacity and live slots of every resource. */
export async function listResources(): Promise<ResourceDTO[]> {
  const body = await apiGet<unknown>(`${API_BASE_URL}/resources`);
  return unwrapPage<ResourceDTO>(body);
}

/** GET /api/v1/resources/{key}/reservations — live and released holdings of one resource. */
export async function listReservations(key: string): Promise<ReservationDTO[]> {
  const body = await apiGet<unknown>(
    `${API_BASE_URL}/resources/${encodeURIComponent(key)}/reservations`,
  );
  return unwrapPage<ReservationDTO>(body);
}

/**
 * WIKI4AI-164: `POST /api/v1/reservations/{id}/release` — manual release, 204.
 *
 * Idempotent by contract: a second call is 204 again and decrements `active_slots`
 * exactly once, so a repeated click must look like a no-op, never like an error. The
 * page disables the button as soon as it has seen that 204. A 404 means the
 * reservation id does not exist, a 403 means another actor owns it — both are shown.
 */
export function releaseReservation(id: number): Promise<void> {
  return apiPost<void>(`${API_BASE_URL}/reservations/${id}/release`);
}

/**
 * WIKI4AI-240: `POST /api/v1/work-items/{id}/approvals/{requestId}/decision` —
 * the Schváliť/Zamietnuť decision on an `approval_request` comment.
 *
 * POST and not PUT: the request comment is immutable (WIKI4AI-148) and the decision
 * is a new append-only `decision` comment keyed to it. Only a human actor can decide
 * and never the request's author — the backend answers 403 to everybody else, and a
 * repeated decision is idempotent (200, no second audit row). The response is the
 * request's DTO annotated with `approvalStatus`, `decisionCommentId`, `decisionReason`.
 */
export function decideApproval(
  workItemId: number,
  requestId: number,
  decision: 'approve' | 'deny',
  reason: string,
): Promise<WorkItemCommentDTO> {
  return apiPost<WorkItemCommentDTO>(
    `${API_BASE_URL}/work-items/${workItemId}/approvals/${requestId}/decision`,
    { decision, reason },
  );
}

// ── Resource schedule: availability, overrides, actions, results (WIKI4AI-260) ──
//
// Every type here mirrors one backend DTO of WIKI4AI-251 (MR1/MR2/part E) 1:1 — the
// endpoints already exist and are live-verified; this card only renders them. The
// vocabulary is the backend's, not the UI's: `state` is one of available /
// scheduled_off / override_on / override_off (ResourceScheduleCalculator), a
// transition `kind` is open / close with source schedule / override, an action `kind`
// is wol / command / webhook, and an action-result `status` is ok / failed /
// skipped_allowlist / skipped_duplicate. The UI renders these values and never
// invents or maps its own.

/** Recurring window of one resource (GET /resources/{key}/availability). */
export interface ResourceAvailabilityDTO {
  resourceId: number;
  resourceKey: string;
  /** false = no window set, the resource is available nonstop — not an error. */
  configured: boolean;
  days: string | null;
  from: string | null;
  to: string | null;
  tz: string | null;
  createdAt: string | null;
  updatedAt: string | null;
}

/** One temporary exception (POST /resources/{key}/override, GET schedule.activeOverride). */
export interface ResourceOverrideDTO {
  id: number;
  resourceId: number;
  resourceKey: string;
  fromAt: string | null;
  toAt: string | null;
  /** 'on' (available in the window) or 'off' (not available, maintenance). */
  mode: string;
  /** open / closed — a status of the row; it never decides, `mode` does. */
  status: string;
  note: string | null;
  active: boolean | null;
  createdAt: string | null;
}

/** One computed flip of the window (schedule/next). `atLocal` is the wall-clock
 *  rendering in the resource's zone — the value an owner reads. */
export interface ResourceTransitionDTO {
  at: string;
  /** 'open' (window opens) or 'close' (window closes). */
  kind: string;
  /** 'schedule' (recurring window) or 'override' (an exception produced this flip). */
  source: string;
  atLocal: string | null;
  note: string | null;
}

/** Derived state + computed future (GET /resources/{key}/schedule/next). */
export interface ResourceScheduleDTO {
  resourceKey: string;
  configured: boolean;
  days: string | null;
  from: string | null;
  to: string | null;
  tz: string | null;
  at: string | null;
  /** available | scheduled_off | override_on | override_off. */
  state: string;
  inWindow: boolean | null;
  scheduledOff: boolean | null;
  reason: string | null;
  activeOverride: ResourceOverrideDTO | null;
  transitions: ResourceTransitionDTO[];
}

/** One declared edge action (GET/PUT /resources/{key}/actions). */
export interface ResourceActionDTO {
  id: number;
  resourceId: number;
  resourceKey: string;
  /** 'on_start' (window opens) or 'on_stop' (window closes). */
  direction: string;
  /** 'wol' | 'command' | 'webhook'. */
  kind: string;
  /** wol → {mac}, command → {host, cmd}, webhook → {url}. */
  payload: Record<string, unknown> | null;
  createdAt: string | null;
  updatedAt: string | null;
}

/** Both edges of one resource at once. */
export interface ResourceActionsDTO {
  resourceId: number;
  resourceKey: string;
  onStart: ResourceActionDTO | null;
  onStop: ResourceActionDTO | null;
}

/** What an adapter reported it did with one boundary (GET /resources/{key}/action-results). */
export interface ResourceActionResultDTO {
  id: number;
  resourceId: number;
  resourceKey: string;
  /** 'on_start' | 'on_stop' — which edge this report answers. */
  action: string;
  kind: string;
  /** The BOUNDARY, not the send time — the identity the adapter dedups on. */
  at: string;
  /** ok | failed | skipped_allowlist | skipped_duplicate. */
  status: string;
  detail: string | null;
  adapter: string | null;
  createdAt: string | null;
}

/** PUT body edge: null removes that edge (PUT replaces both, it is not a patch). */
export interface ResourceActionRequest {
  kind: string;
  payload: Record<string, unknown>;
}

/** GET /api/v1/resources/{key}/availability — 200 with configured=false when unset. */
export function getAvailability(key: string): Promise<ResourceAvailabilityDTO> {
  return apiGet<ResourceAvailabilityDTO>(
    `${API_BASE_URL}/resources/${encodeURIComponent(key)}/availability`,
  );
}

/**
 * PUT /api/v1/resources/{key}/availability — whole replacement of the window.
 * days 'Mon-Fri' / 'Mon,Wed,Fri' / 'Fri-Mon'; from/to HH:mm in the zone `tz`;
 * to earlier than from = the window crosses midnight. Admin-only write; the backend
 * answers 400 naming the field, and the UI shows that message rather than guessing.
 */
export function setAvailability(
  key: string,
  body: { days: string; from: string; to: string; tz?: string },
): Promise<ResourceAvailabilityDTO> {
  return apiPut<ResourceAvailabilityDTO>(
    `${API_BASE_URL}/resources/${encodeURIComponent(key)}/availability`,
    body,
  );
}

/**
 * POST /api/v1/resources/{key}/override — one absolute window that expires on its own.
 * `mode` is required with no default ('on' / 'off'). A naive date-time (no offset) is
 * read by the backend as wall clock in the resource's zone — which is exactly what an
 * owner types ("zajtra zapni o 6:00"), so the form sends naive local strings.
 */
export function addOverride(
  key: string,
  body: { mode: string; to: string; from?: string; note?: string },
): Promise<ResourceOverrideDTO> {
  return apiPost<ResourceOverrideDTO>(
    `${API_BASE_URL}/resources/${encodeURIComponent(key)}/override`,
    body,
  );
}

/** GET /api/v1/resources/{key}/schedule/next — derived state + next flips. */
export function getSchedule(key: string, transitions = 7): Promise<ResourceScheduleDTO> {
  return apiGet<ResourceScheduleDTO>(
    `${API_BASE_URL}/resources/${encodeURIComponent(key)}/schedule/next?transitions=${transitions}`,
  );
}

/** GET /api/v1/resources/{key}/actions — both edges, each null when undeclared. */
export function getActions(key: string): Promise<ResourceActionsDTO> {
  return apiGet<ResourceActionsDTO>(`${API_BASE_URL}/resources/${encodeURIComponent(key)}/actions`);
}

/**
 * PUT /api/v1/resources/{key}/actions — replaces BOTH edges at once; a direction the
 * body omits is REMOVED, never left alone. The UI therefore always sends both keys,
 * with null saying "no action on this edge". Wiki only publishes the command; the
 * adapter on the host runs only what its own allowlist names there.
 */
export function setActions(
  key: string,
  body: { onStart: ResourceActionRequest | null; onStop: ResourceActionRequest | null },
): Promise<ResourceActionsDTO> {
  return apiPut<ResourceActionsDTO>(
    `${API_BASE_URL}/resources/${encodeURIComponent(key)}/actions`,
    body,
  );
}

/** GET /api/v1/resources/{key}/action-results — newest first, limit 1..100 (default 20). */
export async function listActionResults(
  key: string,
  limit = 20,
): Promise<ResourceActionResultDTO[]> {
  const body = await apiGet<unknown>(
    `${API_BASE_URL}/resources/${encodeURIComponent(key)}/action-results?limit=${limit}`,
  );
  return unwrapPage<ResourceActionResultDTO>(body);
}
