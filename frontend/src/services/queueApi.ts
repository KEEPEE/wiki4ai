/**
 * WIKI4AI-237: the human-facing stack API.
 *
 * One read (`GET /queue`) returns the whole stack already in the order agents
 * will take it — the same comparator `queue_next` applies, computed once on the
 * backend so the overview and the picker can never disagree. The writes are the
 * card's three doors: reorder (guarded by dependencies, 409 DEPENDENCY_BLOCKED
 * with the blockers listed), cancel (mandatory reason, three dependent choices),
 * and the add/edit flow composed from the existing work-item endpoints — the
 * same API a human, a director and an agent all use.
 */
import { apiGet, apiPost, apiPut } from './apiClient';
import type { ExternalSourceKey } from './externalRef';

const API_BASE_URL = import.meta.env.VITE_API_URL || '/api/v1';

export interface StackEntry {
  itemId: number;
  title: string;
  projectId: number;
  campaigns: string[];
  priority: string | null;
  status: string;
  bug: boolean;
  assigneeHandle: string | null;
  /** Unmet blockers — the same strings a claim answers with 409 DEPENDENCY_BLOCKED. */
  waitingOn: string[];
  /** Items that wait for this one ("what waits on me"). */
  waitedBy: string[];
  blocked: boolean;
  queuedForActorIds: number[];
}

export interface StackView {
  items: StackEntry[];
  note: string;
}

export interface CancelResult {
  item: { id: number; status: string };
  dependents: 'keep' | 'cancel' | 'redirect';
  released: { id: number; title: string; status: string }[];
  cancelled: { id: number; title: string; status: string }[];
  redirected: { id: number; title: string; status: string }[];
}

export interface CampaignSummary {
  id: number;
  name: string;
  itemCount: number;
  doneCount: number;
  done: boolean;
}

export async function fetchStack(): Promise<StackView> {
  return apiGet<StackView>(`${API_BASE_URL}/queue`);
}

/**
 * One row of `GET /projects/{id}/external-drift` (WIKI4AI-231 MR2 read).
 * `outcome` is IN_SYNC / DRIFT / UNMAPPED_WIKI_STATUS / UNKNOWN_EXTERNAL_STATUS
 * or an explicit failure (UNMAPPABLE_REF / ISSUE_NOT_FOUND / TRACKER_ERROR) —
 * every bound item has exactly one row, nothing is silently skipped.
 */
export interface ExternalDriftEntry {
  workItemId: number;
  externalRef: string;
  wikiStatus: string;
  externalRaw: string | null;
  outcome: string;
  detail: string | null;
}

/**
 * Drift of one project against one tracker, read from wiki4ai only. The
 * frontend never calls a tracker itself — this GET is the whole door, and a
 * 503 (adapter not configured) is a legitimate "cannot compare" answer.
 */
export async function fetchExternalDrift(
  projectId: number,
  source: 'jira' | 'github',
): Promise<ExternalDriftEntry[]> {
  return apiGet<ExternalDriftEntry[]>(
    `${API_BASE_URL}/projects/${projectId}/external-drift?source=${source}`,
  );
}

/** The desired relative order of one project's stack items (244 queue labels underneath). */
export async function reorderStack(projectId: number, itemIds: number[]): Promise<unknown> {
  return apiPost(`${API_BASE_URL}/queue/reorder`, { projectId, itemIds });
}

export async function cancelWorkItem(
  id: number,
  reason: string,
  dependents: 'keep' | 'cancel' | 'redirect',
  redirectTo?: number,
): Promise<CancelResult> {
  return apiPost<CancelResult>(`${API_BASE_URL}/work-items/${id}/cancel`, {
    reason,
    dependents,
    ...(redirectTo != null ? { redirectTo } : {}),
  });
}

export async function listCampaigns(): Promise<CampaignSummary[]> {
  return apiGet<CampaignSummary[]>(`${API_BASE_URL}/campaigns`);
}

/**
 * Add to the stack: create the item, then attach dependencies and campaign
 * membership through the existing endpoints. The item starts in 'backlog'; the
 * system promotes it to 'ready' when its dependencies are met (WIKI4AI-236).
 */
export async function addStackItem(input: {
  projectId: number;
  title: string;
  body: string | null;
  priority: string;
  bug: boolean;
  campaign: string | null;
  dependsOn: number[];
  /** Validated by the form against the 231 grammars before this call. */
  externalRef: string | null;
}): Promise<{ id: number }> {
  const labels = input.bug ? ['kind:bug'] : [];
  const created = await apiPost<{ id: number }>(`${API_BASE_URL}/work-items`, {
    projectId: input.projectId,
    title: input.title,
    body: input.body,
    priority: input.priority,
    labels,
    // Same body as the other fields — the create endpoint already accepts
    // externalRef (WorkItemRequestDTO); a duplicate ref comes back 400.
    externalRef: input.externalRef,
  });
  if (input.dependsOn.length > 0) {
    await apiPost(`${API_BASE_URL}/work-items/${created.id}/dependencies`, {
      dependsOn: input.dependsOn,
    });
  }
  if (input.campaign) {
    const campaigns = await listCampaigns();
    let campaign = campaigns.find((c) => c.name === input.campaign);
    if (!campaign) {
      campaign = await apiPost<CampaignSummary>(`${API_BASE_URL}/campaigns`, {
        name: input.campaign,
      });
    }
    await apiPost(`${API_BASE_URL}/campaigns/${campaign.id}/items`, {
      workItemId: created.id,
    });
  }
  return created;
}

/**
 * WIKI4AI-237 gap A: „vytvoriť Jira úlohu cez adaptér 231".
 *
 * The adapter creates one issue in the tracker — its summary is the item's
 * title, its description the item's body — and the ref the tracker returns is
 * bound to the item. No tracker credential crosses this call in either
 * direction: the adapter is assembled server-side from environment
 * configuration (WIKI4AI-231 MR2). An item that already has a binding is
 * refused 409 `ALREADY_BOUND` and nothing is created in the tracker.
 */
export interface ExternalIssueCreated {
  workItemId: number;
  externalRef: string;
  source: string;
  projectRef: string;
  item: { id: number; externalRef: string | null };
}

export async function createExternalIssue(
  id: number,
  input: { source: ExternalSourceKey; projectRef: string; issueType?: string },
): Promise<ExternalIssueCreated> {
  return apiPost<ExternalIssueCreated>(
    `${API_BASE_URL}/work-items/${id}/external/create`, input);
}

/** Edit: PATCH semantics on the existing endpoint; the audit comment is the backend's. */
export async function updateStackItem(
  id: number,
  patch: {
    title?: string; body?: string; priority?: string; labels?: string[]; reason?: string;
    /** Set/change the binding; omitted = keep the current one (PUT: null = keep). */
    externalRef?: string;
    /**
     * WIKI4AI-237 follow-up: the additive unbind signal. true releases the
     * binding; omitted/false keeps it. Never combined with externalRef —
     * the backend refuses both in one request (400).
     */
    clearExternalRef?: boolean;
  },
): Promise<unknown> {
  return apiPut(`${API_BASE_URL}/work-items/${id}`, patch);
}

/** Definition of done of a project — the form prefills it (card §2). */
export async function fetchProjectDefinitionOfDone(projectId: number): Promise<string | null> {
  try {
    const body = await apiGet<{ definitionOfDone?: string | null }>(
      `${API_BASE_URL}/projects/${projectId}/definition-of-done`,
    );
    return body.definitionOfDone ?? null;
  } catch {
    // A project without a DoD is not an error worth surfacing in the form.
    return null;
  }
}
