/**
 * WIKI4AI-225 MR3: read model of the delivery log for the UI.
 *
 * Endpoints (1:1, no invented paths — both exist since WIKI4AI-218 and are
 * already in the coordination snapshot, TS client, MCP tool `wake_log` and CLI
 * `wake-log`; this MR adds NO new REST/MCP/CLI surface):
 *   readWakeConfig(handle) -> GET /api/v1/actors/{handle}/wake
 *   readWakeLog(handle)    -> GET /api/v1/actors/{handle}/wake/log?size=
 *
 * Reads only. Nothing here mutates: the log is append-only on the server and
 * the UI never writes it. A GET never moves a cursor or a seen-marker.
 *
 * ── SECURITY (the card's rule, same allow-list discipline as toTokenInfo) ──
 * `ActorWakeConfigDTO` carries `urlTemplate` (a webhook URL can embed a token
 * in its query/path), `params`, `lastCursor` and `secretSet`. NONE of those
 * cross this boundary: `toConfigView()` copies only the handle, the channel
 * name, the enabled switch and the window. The component therefore cannot
 * render a webhook URL or any secret, masked or not. `WakeDeliveryDTO` has no
 * secret fields at all; `toDeliveryView()` still allow-lists so a future DTO
 * addition cannot leak into the UI by accident.
 */

import { apiGet } from './apiClient';

const API_BASE_URL = import.meta.env.VITE_API_URL || '/api/v1';

/** The channel state as the UI is allowed to know it. Never a URL, never a secret. */
export interface WakeConfigView {
  handle: string;
  adapterType: string;
  enabled: boolean;
  windowMinutes: number;
}

/** One row of `wake_deliveries` (V33/V46) as the UI reads it. */
export interface WakeDeliveryView {
  id: number;
  adapterType: string;
  /** The stored outcome word: sent | coalesced | busy | failed | skipped — or a raw word an older/newer writer left. Unknown words are kept verbatim, never dropped. */
  outcome: string;
  entryCount: number;
  streams: string | null;
  /** Operator-facing reason (failure reason included). Never a credential. */
  detail: string | null;
  /** ISO 8601 with 'Z' (WIKI4AI-221 twin of the naive `createdAt`). */
  createdAtUtc: string | null;
}

/**
 * The configuration state in three honest shapes. `GET /wake` answers 400 with
 * "has no wake configuration" exactly when the actor has no configuration row
 * (unknown handle is 404, foreign actor is 403 — both land in `unavailable`,
 * not in `not-configured`), so the UI can say "channel not configured" from
 * data instead of guessing.
 */
export type WakeConfigState =
  | { kind: 'configured'; config: WakeConfigView }
  | { kind: 'not-configured' }
  | { kind: 'unavailable' };

function isMissingConfiguration(error: unknown): boolean {
  // apiClient throws `Error("<status>: <server detail>")`; 400 is the only
  // status WakeService's getConfig produces, and only for a missing row.
  return error instanceof Error && error.message.startsWith('400');
}

function toConfigView(dto: Record<string, unknown>, handle: string): WakeConfigView {
  return {
    handle,
    adapterType: String(dto.adapterType ?? ''),
    enabled: dto.enabled === true,
    windowMinutes: Number(dto.windowMinutes ?? 0),
  };
}

function toDeliveryView(row: Record<string, unknown>): WakeDeliveryView {
  return {
    id: Number(row.id),
    adapterType: String(row.adapterType ?? ''),
    outcome: String(row.outcome ?? ''),
    entryCount: Number(row.entryCount ?? 0),
    streams: row.streams == null ? null : String(row.streams),
    detail: row.detail == null ? null : String(row.detail),
    createdAtUtc: row.createdAtUtc == null ? null : String(row.createdAtUtc),
  };
}

export async function readWakeConfig(handle: string): Promise<WakeConfigState> {
  try {
    const dto = (await apiGet<Record<string, unknown>>(
      `${API_BASE_URL}/actors/${encodeURIComponent(handle)}/wake`,
    )) as Record<string, unknown>;
    return { kind: 'configured', config: toConfigView(dto, handle) };
  } catch (error) {
    if (isMissingConfiguration(error)) return { kind: 'not-configured' };
    return { kind: 'unavailable' };
  }
}

export async function readWakeLog(handle: string, size = 20): Promise<WakeDeliveryView[]> {
  const rows = await apiGet<Record<string, unknown>[]>(
    `${API_BASE_URL}/actors/${encodeURIComponent(handle)}/wake/log?size=${size}`,
  );
  return (rows ?? []).map(toDeliveryView);
}
