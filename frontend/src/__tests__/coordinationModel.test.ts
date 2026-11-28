/**
 * WIKI4AI-164: the pure derivations behind the resources and metrics pages.
 *
 * The contract: a ratio is only formed from two numbers the API sent, a countdown is
 * only `deadline − fetchedAt`, and a missing operand produces `null` — never 0, never
 * 100%. A 0% bar and a 100% bar are both statements the API did not make.
 */
import { describe, it, expect } from 'vitest';
import {
  barStyle,
  formatDurationSeconds,
  isReservationExpired,
  reservationRemainingMs,
  sharePercent,
  queueEntries,
  statusSecondsShares,
} from '../pages/coordinationModel';

const t = (key: string, options?: Record<string, unknown>) =>
  `${key}:${JSON.stringify(options ?? {})}`;

describe('sharePercent / barStyle (WIKI4AI-164)', () => {
  it('is the ratio of the two API numbers', () => {
    expect(sharePercent(2, 4)).toBe(50);
    expect(sharePercent(1, 3)).toBeCloseTo(33.333, 3);
    expect(barStyle(50)?.width).toBe('50.00%');
  });

  it('refuses to draw a bar the API did not make possible', () => {
    expect(sharePercent(0, 0)).toBeNull();
    expect(sharePercent(3, 0)).toBeNull();
    expect(sharePercent(null, 4)).toBeNull();
    expect(sharePercent(2, null)).toBeNull();
    expect(barStyle(null)).toBeUndefined();
  });

  it('clamps an over-capacity reading to the bar, without hiding it in the number', () => {
    // The invariant lives in the backend; a drifted row must not draw a 300% bar.
    expect(sharePercent(6, 4)).toBe(100);
  });
});

describe('reservation TTL (WIKI4AI-175)', () => {
  const FETCHED_AT = Date.parse('2026-09-26T10:00:00');

  it('is expiresAt minus the fetch moment', () => {
    expect(reservationRemainingMs('2026-09-26T10:30:00', FETCHED_AT)).toBe(30 * 60_000);
    expect(isReservationExpired(reservationRemainingMs('2026-09-26T09:00:00', FETCHED_AT))).toBe(true);
  });

  it('has no countdown when the API sent no deadline or there is no fetch yet', () => {
    expect(reservationRemainingMs(null, FETCHED_AT)).toBeNull();
    expect(reservationRemainingMs('not-a-time', FETCHED_AT)).toBeNull();
    expect(reservationRemainingMs('2026-09-26T10:30:00', null)).toBeNull();
    expect(isReservationExpired(null)).toBe(false);
  });
});

describe('statusSecondsShares (WIKI4AI-164)', () => {
  it('pairs each state with its share of the API total', () => {
    const shares = statusSecondsShares({ claimed: 1800, running: 5400 }, 7200);
    expect(shares).toEqual([
      { status: 'claimed', seconds: 1800, percent: 25 },
      { status: 'running', seconds: 5400, percent: 75 },
    ]);
  });

  it('keeps the percent null when the total is not usable', () => {
    const shares = statusSecondsShares({ claimed: 10 }, 0);
    expect(shares[0].percent).toBeNull();
    expect(statusSecondsShares({}, 100)).toEqual([]);
  });
});

describe('formatDurationSeconds (formatting, not computing)', () => {
  it('renders the API double readably', () => {
    expect(formatDurationSeconds(7500, t)).toBe('common.durationHoursMinutes:{"hours":2,"minutes":5}');
    expect(formatDurationSeconds(1800, t)).toBe('common.durationMinutesSeconds:{"minutes":30,"seconds":0}');
    expect(formatDurationSeconds(44.98, t)).toBe('common.durationSeconds:{"seconds":44.98}');
  });

  it('returns null for a value that is not a duration', () => {
    expect(formatDurationSeconds(null, t)).toBeNull();
    expect(formatDurationSeconds(Number.NaN, t)).toBeNull();
    expect(formatDurationSeconds(-1, t)).toBeNull();
  });
});

// ── WIKI4AI-236 vrstva 2: the stack as a sorted list ────────────────────────

const q = (id: number, status: string, extra: Record<string, unknown> = {}) => ({
  id,
  title: `Item ${id}`,
  status,
  priority: null,
  labels: [],
  externalRef: null,
  ...extra,
});

describe('queueEntries (WIKI4AI-236)', () => {
  it('sorts by priority (urgent first, unprioritised last), then id', () => {
    const entries = queueEntries([
      q(3, 'ready', { priority: 'low' }),
      q(1, 'ready', { priority: 'urgent' }),
      q(2, 'ready', { priority: 'high' }),
      q(4, 'backlog' ),
      q(5, 'ready', { priority: 'medium' }),
    ]);
    expect(entries.map((e) => e.id)).toEqual([1, 2, 5, 3, 4]);
  });

  it('drops done and cancelled — the stack is what is still to do', () => {
    const entries = queueEntries([q(1, 'done'), q(2, 'cancelled'), q(3, 'ready')]);
    expect(entries.map((e) => e.id)).toEqual([3]);
  });

  it('flags status-blocked items, keeping them in the list', () => {
    const entries = queueEntries([q(1, 'blocked')]);
    expect(entries[0].blocked).toBe(true);
    expect(entries[0].reason).toBe('status');
  });

  it('flags an after: label whose target is not done/cancelled', () => {
    const entries = queueEntries([
      q(1, 'ready', { labels: ['after:WIKI4AI-9'] }),
      q(2, 'running', { externalRef: 'WIKI4AI-9' }),
    ]);
    expect(entries.find((e) => e.id === 1)?.reason).toBe('after-open');
  });

  it('an after: label whose target is done does not block', () => {
    const entries = queueEntries([
      q(1, 'ready', { labels: ['after:WIKI4AI-9'] }),
      q(2, 'done', { externalRef: 'WIKI4AI-9' }),
    ]);
    expect(entries.find((e) => e.id === 1)?.blocked).toBe(false);
  });

  it('an after: label that resolves to nothing is unresolved, not satisfied', () => {
    const entries = queueEntries([q(1, 'ready', { labels: ['after:OTHER-1'] })]);
    expect(entries[0].blocked).toBe(true);
    expect(entries[0].reason).toBe('after-unresolved');
  });
});
