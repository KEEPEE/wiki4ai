/**
 * WIKI4AI-237 (remaining line): the graph and per-agent "what comes next"
 * for the queue screen — no new endpoint. `GET /queue` already carries
 * `waitingOn` (the 236 gate's own blocker strings) and `waitedBy`; parsing
 * the id out of them keeps an edge structurally identical to what a claim
 * would refuse with 409. Ordering rule of the card: the array order IS the
 * pickup order — nothing here sorts, or it would drift from `queue_next`.
 */
import type { StackEntry } from './queueApi';

/** One "A waits for B" edge between two items rendered in the graph. */
export interface GraphEdge {
  from: number;
  to: number;
}

/** `itemBlockers()` format: "item 9 'Title' is running" (236 gate). */
const BLOCKER_ITEM = /^item (\d+)\b/;
/** `waitedBy` format: "13 'Title'" — the dependent's id first. */
const DEPENDENT_ITEM = /^(\d+)\s/;

/**
 * Edges exactly as the backend reported them: an edge exists only when both
 * endpoints are rendered nodes, and each pair appears once. Campaign blockers
 * ("campaign 'x' is not done") match neither pattern on purpose — the card's
 * graph is item→item; a campaign gate stays as the node's textual reason.
 */
export function deriveEdges(items: StackEntry[]): GraphEdge[] {
  const ids = new Set(items.map((i) => i.itemId));
  const seen = new Set<string>();
  const edges: GraphEdge[] = [];
  const push = (from: number, to: number) => {
    const key = `${from}->${to}`;
    if (from === to || seen.has(key)) return;
    seen.add(key);
    edges.push({ from, to });
  };
  for (const item of items) {
    for (const blocker of item.waitingOn) {
      const m = BLOCKER_ITEM.exec(blocker);
      if (m && ids.has(Number(m[1]))) push(item.itemId, Number(m[1]));
    }
    for (const dependent of item.waitedBy) {
      const m = DEPENDENT_ITEM.exec(dependent);
      if (m && ids.has(Number(m[1]))) push(Number(m[1]), item.itemId);
    }
  }
  return edges;
}

/** Actor ids that own at least one queue slot, stable by first appearance. */
export function actorIdsInQueue(items: StackEntry[]): number[] {
  const seen: number[] = [];
  for (const item of items) {
    for (const actorId of item.queuedForActorIds) {
      if (!seen.includes(actorId)) seen.push(actorId);
    }
  }
  return seen;
}

/**
 * What this agent will take, in exactly the order `GET /queue` returned —
 * filter only, never a sort. The first entry is what comes next for it.
 */
export function nextForActor(items: StackEntry[], actorId: number): StackEntry[] {
  return items.filter((i) => i.queuedForActorIds.includes(actorId));
}
