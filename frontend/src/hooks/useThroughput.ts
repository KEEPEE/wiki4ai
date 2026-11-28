/**
 * WIKI4AI-247: `GET /api/v1/projects/{id}/throughput?from=&to=`.
 *
 * The hook is a pass-through, exactly like `useActorMetrics`: it sends the window
 * the user picked and hands the normalized response to the page. It computes no
 * median, no sum and no share — every number on the throughput page is the
 * backend's, derived in `ProjectThroughputService` from `work_item_events` and
 * `work_item_changes`.
 */
import { useQuery } from '@tanstack/react-query';
import {
  getProjectThroughput,
  type ProjectThroughputResponseDTO,
  type MetricsWindow,
} from '../services/agentsApi';
import { BOARD_REFETCH_INTERVAL_MS, type QueryOptions } from './useBoard';

function interval(options: QueryOptions | undefined): number | false {
  const value = options?.refetchIntervalMs ?? BOARD_REFETCH_INTERVAL_MS;
  return value > 0 ? value : false;
}

export interface ThroughputState {
  throughput: ProjectThroughputResponseDTO | null;
  isLoading: boolean;
  isError: boolean;
  error: unknown;
}

export function useProjectThroughput(
  projectId: number | null,
  window: MetricsWindow = {},
  options?: QueryOptions,
): ThroughputState {
  const query = useQuery({
    // Project and window are part of the key: a throughput answer belongs to one
    // project and one window and must not answer another pair.
    queryKey: ['project-throughput', projectId, window.from ?? null, window.to ?? null],
    queryFn: () => getProjectThroughput(projectId as number, window),
    refetchInterval: interval(options),
    enabled: projectId !== null && projectId > 0 && (options?.enabled ?? true),
  });

  return {
    throughput: query.data ?? null,
    isLoading: query.isLoading,
    isError: query.isError,
    error: query.error,
  };
}
