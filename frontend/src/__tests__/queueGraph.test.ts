/**
 * WIKI4AI-237 (remaining line): the graph derivation is pure and pinned here —
 * edges come exactly from the backend's `waitingOn`/`waitedBy` strings, a
 * campaign gate is not an item edge, and the per-agent view never re-sorts.
 */
import { describe, it, expect } from 'vitest';
import { actorIdsInQueue, deriveEdges, nextForActor } from '../services/queueGraph';
import type { StackEntry } from '../services/queueApi';

const entry = (itemId: number, overrides: Partial<StackEntry> = {}): StackEntry => ({
  itemId,
  title: `Item ${itemId}`,
  projectId: 1,
  campaigns: [],
  priority: 'medium',
  status: 'ready',
  bug: false,
  assigneeHandle: null,
  waitingOn: [],
  waitedBy: [],
  blocked: false,
  queuedForActorIds: [],
  ...overrides,
});

describe('deriveEdges', () => {
  it('draws an edge exactly from the gate string in waitingOn', () => {
    const items = [
      entry(10),
      entry(11, { blocked: true, waitingOn: ["item 10 'Item 10' is ready"] }),
    ];
    expect(deriveEdges(items)).toEqual([{ from: 11, to: 10 }]);
  });

  it('the waitedBy mirror yields the same single edge, not two', () => {
    const items = [
      entry(10, { waitedBy: ["11 'Item 11'"] }),
      entry(11, { blocked: true, waitingOn: ["item 10 'Item 10' is ready"] }),
    ];
    expect(deriveEdges(items)).toEqual([{ from: 11, to: 10 }]);
  });

  it('a campaign gate is a reason, not an item edge', () => {
    const items = [
      entry(10),
      entry(11, { blocked: true, waitingOn: ["campaign 'myhood' is not done"] }),
    ];
    expect(deriveEdges(items)).toEqual([]);
  });

  it('an edge exists only when both endpoints are rendered nodes', () => {
    const items = [entry(11, { blocked: true, waitingOn: ["item 9 'Gone' is running"] })];
    expect(deriveEdges(items)).toEqual([]);
  });
});

describe('per-agent next', () => {
  it('keeps the GET /queue order — filter only, never a sort', () => {
    // Deliberately NOT alphabetical: the API order is the contract.
    const items = [
      entry(30, { title: 'zulu', queuedForActorIds: [7] }),
      entry(10, { title: 'alpha', queuedForActorIds: [7, 8] }),
      entry(20, { title: 'mike', queuedForActorIds: [8] }),
    ];
    expect(nextForActor(items, 7).map((i) => i.itemId)).toEqual([30, 10]);
    expect(actorIdsInQueue(items)).toEqual([7, 8]);
  });
});
