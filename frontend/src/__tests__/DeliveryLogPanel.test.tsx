/**
 * WIKI4AI-225 MR3: the delivery log panel.
 *
 * Proven here (the card's test list):
 * - the log shows states as TEXT, including `coalesced` and an unknown raw
 *   word (`duplicate`) — color is never the only trace, unknown words survive;
 * - a failure row shows its reason (detail);
 * - a disabled / unconfigured channel is visible in the UI, not only in the log;
 * - no secret is ever rendered: the webhook URL, the secret flag and adapter
 *   params never reach the DOM (the allow-list in deliveryApi stops them);
 * - the panel reads with GET only — no mutation call is issued.
 */
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';

import DeliveryLogPanel from '../components/DeliveryLogPanel';

vi.mock('../services/apiClient', () => ({
  apiGet: vi.fn(),
  apiPost: vi.fn(),
  apiPut: vi.fn(),
  apiDelete: vi.fn(),
}));

import { apiDelete, apiGet, apiPost, apiPut } from '../services/apiClient';

const mockGet = vi.mocked(apiGet);
const mockPost = vi.mocked(apiPost);
const mockPut = vi.mocked(apiPut);
const mockDelete = vi.mocked(apiDelete);

const HANDLE = 'agent-x';

/** A DTO shaped exactly like the server's — with the secret-bearing fields present,
 *  because the guard is that the UI drops them, not that the server forgot them. */
const configDto = (overrides: Record<string, unknown> = {}) => ({
  actorId: 11,
  handle: HANDLE,
  adapterType: 'webhook',
  urlTemplate: 'https://hooks.invalid/deliver/SECRET-TOKEN-9',
  windowMinutes: 10,
  enabled: true,
  policyKinds: null,
  params: '{"sessionId":"sess-SECRET-77"}',
  lastCursor: 'cursor-should-not-render',
  createdAt: '2026-11-20T10:00:00',
  updatedAt: '2026-11-20T10:00:00',
  secretSet: true,
  ...overrides,
});

const row = (id: number, outcome: string, detail: string | null = null) => ({
  id,
  actorId: 11,
  adapterType: 'webhook',
  outcome,
  entryCount: 5,
  streams: 'mention,comment',
  detail,
  createdAt: '2026-11-23T01:00:00',
  createdAtUtc: `2026-11-23T01:0${id}:00Z`,
});

function mockWake(config: unknown | null, rows: unknown[] | null) {
  mockGet.mockImplementation((path: unknown) => {
    const p = String(path);
    if (p.endsWith('/wake')) {
      if (config === null) {
        return Promise.reject(
          new Error(`400: Actor '${HANDLE}' has no wake configuration. Set one with PUT.`),
        );
      }
      return Promise.resolve(config);
    }
    if (p.includes('/wake/log')) return Promise.resolve(rows ?? []);
    return Promise.reject(new Error(`unexpected GET ${p}`));
  });
}

async function openPanel() {
  await userEvent.click(screen.getByTestId(`delivery-toggle-${HANDLE}`));
}

beforeEach(() => {
  vi.clearAllMocks();
});

describe('DeliveryLogPanel (WIKI4AI-225 MR3)', () => {
  it('renders every state as text: coalesced translated, unknown raw word kept, failure reason shown', async () => {
    mockWake(configDto(), [
      row(1, 'sent'),
      row(2, 'coalesced', 'the same message was attempted inside the 10 minute window'),
      row(3, 'failed', 'webhook refused: connection refused'),
      row(4, 'duplicate'),
    ]);
    render(<DeliveryLogPanel handle={HANDLE} />);
    await openPanel();

    await waitFor(() => expect(screen.getByTestId('delivery-row-2')).toBeInTheDocument());

    // known words become translated TEXT
    expect(within2('delivery-outcome-1')).toBe('Sent');
    expect(within2('delivery-outcome-2')).toBe('Coalesced');
    expect(within2('delivery-outcome-3')).toBe('Failed');
    // an unknown word survives verbatim — never dropped, never coerced
    expect(within2('delivery-outcome-4')).toBe('duplicate');
    // the failure row shows its reason
    expect(screen.getByTestId('delivery-detail-3')).toHaveTextContent(
      'webhook refused: connection refused',
    );
    // UTC time is shown
    expect(screen.getByTestId('delivery-time-2')).toHaveTextContent('2026-11-23T01:02:00Z');
    // the channel is shown
    expect(screen.getByTestId('delivery-channel-2')).toHaveTextContent('webhook');
  });

  it('a disabled configuration is visible in the UI as text', async () => {
    mockWake(configDto({ enabled: false }), [row(9, 'skipped', 'wake configuration 3 is disabled')]);
    render(<DeliveryLogPanel handle={HANDLE} />);
    await openPanel();

    await waitFor(() =>
      expect(screen.getByTestId(`delivery-config-${HANDLE}`)).toHaveTextContent(/disabled/i),
    );
    expect(screen.getByTestId('delivery-row-9')).toBeInTheDocument();
  });

  it('an unconfigured channel says "not configured" — not an empty log pretending', async () => {
    mockWake(null, []);
    render(<DeliveryLogPanel handle={HANDLE} />);
    await openPanel();

    await waitFor(() =>
      expect(screen.getByTestId(`delivery-config-${HANDLE}`)).toHaveTextContent(
        /not configured/i,
      ),
    );
  });

  it('no secret, URL or adapter param is ever rendered', async () => {
    mockWake(configDto(), [row(5, 'failed', 'the webhook endpoint refused the connection')]);
    render(<DeliveryLogPanel handle={HANDLE} />);
    await openPanel();
    await waitFor(() => expect(screen.getByTestId('delivery-row-5')).toBeInTheDocument());

    const text = document.body.textContent ?? '';
    expect(text).not.toContain('SECRET-TOKEN-9');
    expect(text).not.toContain('hooks.invalid');
    expect(text).not.toContain('sess-SECRET-77');
    expect(text).not.toContain('cursor-should-not-render');
    expect(text).not.toContain('urlTemplate');
  });

  it('reads only: two GETs, no mutation call', async () => {
    mockWake(configDto(), []);
    render(<DeliveryLogPanel handle={HANDLE} />);
    await openPanel();

    await waitFor(() => expect(mockGet).toHaveBeenCalledTimes(2));
    expect(mockGet).toHaveBeenCalledWith(`/api/v1/actors/${HANDLE}/wake`);
    expect(mockGet).toHaveBeenCalledWith(`/api/v1/actors/${HANDLE}/wake/log?size=20`);
    expect(mockPost).not.toHaveBeenCalled();
    expect(mockPut).not.toHaveBeenCalled();
    expect(mockDelete).not.toHaveBeenCalled();
  });
});

function within2(testId: string): string {
  return screen.getByTestId(testId).textContent ?? '';
}
