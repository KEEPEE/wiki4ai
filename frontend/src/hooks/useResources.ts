/**
 * WIKI4AI-164: capacity ledger of `/resources`.
 *
 * `GET /resources` gives capacity and live slots; the holdings themselves are per
 * resource (`GET /resources/{key}/reservations`), so one query reads the resources and
 * then each resource's ledger. It resolves into ONE `fetchedAt`, which is the single
 * reference point every TTL countdown on the page is measured against — that is why
 * the countdown advances on a refetch and not on a timer (WIKI4AI-175).
 *
 * Release is `POST /api/v1/reservations/{id}/release` and is idempotent: the backend
 * answers 204 again and decrements `active_slots` exactly once. The mutation records
 * which ids this browser has seen accepted with a 204, so a second click is a no-op
 * instead of a red error — the state shown is still the API's (`releasedAt`), the
 * local record only says "the server already accepted this".
 */

import { useRef } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import {
  addOverride,
  getActions,
  getSchedule,
  listActionResults,
  listResources,
  listReservations,
  releaseReservation,
  setActions,
  setAvailability,
  type ReservationDTO,
  type ResourceActionResultDTO,
  type ResourceActionsDTO,
  type ResourceDTO,
  type ResourceScheduleDTO,
} from '../services/boardApi';
import { BOARD_REFETCH_INTERVAL_MS, type QueryOptions } from './useBoard';

function interval(options: QueryOptions | undefined): number | false {
  const value = options?.refetchIntervalMs ?? BOARD_REFETCH_INTERVAL_MS;
  return value > 0 ? value : false;
}

/** Resources plus their ledgers, fetched in one pass so one `fetchedAt` rules them all. */
export interface CapacityLedger {
  resources: ResourceDTO[];
  /** resource key -> its reservation rows, exactly as the ledger endpoint returned them. */
  reservations: Record<string, ReservationDTO[]>;
  /** The moment this whole snapshot was fetched — the reference point of every TTL. */
  fetchedAt: number;
}

export function useCapacityLedger(
  options?: QueryOptions,
): {
  ledger: CapacityLedger | null;
  isLoading: boolean;
  isError: boolean;
  error: unknown;
  refetch: () => void;
} {
  const query = useQuery({
    queryKey: ['capacity-ledger'],
    queryFn: async (): Promise<CapacityLedger> => {
      const resources = await listResources();
      const entries = await Promise.all(
        resources.map(async (resource) => [
          resource.key,
          await listReservations(resource.key),
        ] as const),
      );
      return {
        resources,
        reservations: Object.fromEntries(entries),
        fetchedAt: Date.now(),
      };
    },
    refetchInterval: interval(options),
    enabled: options?.enabled ?? true,
  });

  return {
    ledger: query.data ?? null,
    isLoading: query.isLoading,
    isError: query.isError,
    error: query.error,
    refetch: () => {
      void query.refetch();
    },
  };
}

/**
 * Manual release. `onSuccess` records the id (a 204 the browser actually received) and
 * invalidates the ledger so the authoritative `releasedAt` arrives on the next read.
 */
export function useReleaseReservationMutation(): {
  release: (reservationId: number) => Promise<void>;
  releasedIds: Set<number>;
  isPending: boolean;
  error: unknown;
  resetError: () => void;
} {
  const queryClient = useQueryClient();
  // Ids whose release this browser has already seen accepted with a 204. A ref, so the
  // record survives re-renders (and is gone on remount, when the ledger is re-read).
  const releasedRef = useRef<Set<number>>(new Set());
  const mutation = useMutation({
    mutationFn: (reservationId: number) => releaseReservation(reservationId),
    onSuccess: (_data, reservationId) => {
      releasedRef.current.add(reservationId);
      void queryClient.invalidateQueries({ queryKey: ['capacity-ledger'] });
      void queryClient.invalidateQueries({ queryKey: ['resources'] });
    },
  });

  return {
    release: (reservationId: number) => mutation.mutateAsync(reservationId),
    releasedIds: releasedRef.current,
    isPending: mutation.isPending,
    error: mutation.error,
    resetError: mutation.reset,
  };
}

// ── WIKI4AI-260: the schedule half of `/resources` ────────────────────────────
//
// A SECOND query, deliberately not folded into `capacity-ledger`: a schedule fetch
// that fails must not blank the capacity ledger, and vice versa — they answer
// different questions ("how full is it" vs "when does it switch"). Each resource's
// three reads (schedule/next, actions, action-results) are caught individually, so
// one broken resource degrades its own panel to `null` instead of failing the page.
// `null` here means "this read failed", which the panel renders as its own error
// line — never as "no schedule", which would be a claim the API did not make.

export interface ResourceSchedules {
  /** resource key -> computed state + next flips, or null when that read failed. */
  schedules: Record<string, ResourceScheduleDTO | null>;
  /** resource key -> declared edge actions, or null when that read failed. */
  actions: Record<string, ResourceActionsDTO | null>;
  /** resource key -> newest action reports, or null when that read failed. */
  results: Record<string, ResourceActionResultDTO[] | null>;
  fetchedAt: number;
}

export function useResourceSchedules(
  resourceKeys: string[],
  options?: QueryOptions,
): {
  data: ResourceSchedules | null;
  isLoading: boolean;
  isError: boolean;
  refetch: () => void;
} {
  const query = useQuery({
    // The keys are part of the identity so a new resource gets its own fetch without
    // leaking stale entries from a removed one.
    queryKey: ['resource-schedules', ...resourceKeys],
    queryFn: async (): Promise<ResourceSchedules> => {
      const entries = await Promise.all(
        resourceKeys.map(async (key) => {
          const [schedule, actions, results] = await Promise.all([
            getSchedule(key).catch(() => null),
            getActions(key).catch(() => null),
            listActionResults(key).catch(() => null),
          ]);
          return [key, { schedule, actions, results }] as const;
        }),
      );
      return {
        schedules: Object.fromEntries(entries.map(([k, v]) => [k, v.schedule])),
        actions: Object.fromEntries(entries.map(([k, v]) => [k, v.actions])),
        results: Object.fromEntries(entries.map(([k, v]) => [k, v.results])),
        fetchedAt: Date.now(),
      };
    },
    refetchInterval: interval(options),
    enabled: options?.enabled ?? true,
  });

  return {
    data: query.data ?? null,
    isLoading: query.isLoading,
    isError: query.isError,
    refetch: () => {
      void query.refetch();
    },
  };
}

/** Every schedule mutation replaces server state the snapshot re-reads — one shared
 *  invalidation, so after any accepted write the page shows the API's answer again. */
function useScheduleMutation<TVars>(
  mutationFn: (vars: TVars) => Promise<unknown>,
) {
  const queryClient = useQueryClient();
  const mutation = useMutation({
    mutationFn,
    onSuccess: () => {
      void queryClient.invalidateQueries({ queryKey: ['resource-schedules'] });
    },
  });
  return mutation;
}

/** PUT availability — whole replacement; a 400 naming the field surfaces as `error`. */
export function useSetAvailabilityMutation() {
  return useScheduleMutation<{ key: string; days: string; from: string; to: string; tz?: string }>(
    ({ key, days, from, to, tz }) => setAvailability(key, { days, from, to, tz }),
  );
}

/** POST override — one absolute window that expires on its own; `mode` is required. */
export function useAddOverrideMutation() {
  return useScheduleMutation<{
    key: string;
    mode: string;
    to: string;
    from?: string;
    note?: string;
  }>(({ key, mode, to, from, note }) => addOverride(key, { mode, to, from, note }));
}

/** PUT actions — replaces BOTH edges; the caller always sends both keys. */
export function useSetActionsMutation() {
  return useScheduleMutation<{
    key: string;
    onStart: { kind: string; payload: Record<string, unknown> } | null;
    onStop: { kind: string; payload: Record<string, unknown> } | null;
  }>(({ key, onStart, onStop }) => setActions(key, { onStart, onStop }));
}
