/**
 * WIKI4AI-164: ResourcesPage tests.
 *
 * Only the HTTP layer is mocked. The assertions prove the page is a renderer of the
 * capacity ledger, not a calculator of it:
 *   - the bar width is `activeSlots / capacity` from `GET /resources` (2 / 4 → 50%),
 *   - a resource whose capacity is 0 or null gets NO bar (`data-derivable="false"`),
 *     because a 0% bar would be a claim the API never made,
 *   - the TTL is `expiresAt − fetchedAt`, i.e. derived from the payload and the moment
 *     the payload was fetched — no `setInterval`, no component timer (WIKI4AI-175),
 *   - live vs released comes from the row's own `releasedAt`,
 *   - release is `POST /reservations/{id}/release`, and because the backend is
 *     idempotent a second click must be a no-op, not an error.
 *
 * WIKI4AI-260 adds the schedule half, and the same rule holds there:
 *   - the state badge and the next flips are rendered from
 *     `GET /resources/{key}/schedule/next` — the badge shows the API's `state` and
 *     the flip shows its `atLocal`, the page computes no schedule of its own,
 *   - the window editor PUTs the whole window (days/from/to/tz), the override form
 *     POSTs one absolute window with a required `mode`,
 *   - the actions editor PUTs BOTH edges always (PUT replaces them), and an invalid
 *     payload (MAC / host+cmd / http(s) url) never reaches the server,
 *   - the results table renders the adapter reports verbatim,
 *   - the editors exist only for ADMIN users — the backend answers 403 to the rest.
 */
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import ResourcesPage from '../pages/ResourcesPage';

vi.mock('../services/apiClient', () => ({
  apiGet: vi.fn(),
  apiPost: vi.fn(),
  apiPut: vi.fn(),
  apiDelete: vi.fn(),
  getRedirectFromUrl: vi.fn(() => null),
}));

// The page gates the schedule editors on the signed-in user's role, exactly as the
// backend gates the writes. The role is mutable so one file covers both sides.
const authState = vi.hoisted(() => ({ role: 'ADMIN' as 'ADMIN' | 'USER' }));
vi.mock('../contexts/AuthContext', () => ({
  useAuth: () => ({ user: { role: authState.role } }),
}));

import { apiGet, apiPost, apiPut } from '../services/apiClient';

const mockGet = vi.mocked(apiGet);
const mockPost = vi.mocked(apiPost);
const mockPut = vi.mocked(apiPut);

const minutesFromNow = (minutes: number) =>
  new Date(Date.now() + minutes * 60_000).toISOString();

const RESOURCES = [
  {
    id: 1,
    key: 'gpu',
    name: 'Render GPU',
    kind: 'hardware',
    capacity: 4,
    activeSlots: 2,
    enabled: true,
    metadata: null,
    availableSlots: 2,
    createdAt: '2026-09-01T08:00:00',
  },
  {
    // capacity 0: the bar must not be drawn, because 0/0 is not a measurement.
    id: 2,
    key: 'empty-quota',
    name: 'Empty quota',
    kind: 'quota',
    capacity: 0,
    activeSlots: 0,
    enabled: false,
    metadata: null,
    availableSlots: 0,
    createdAt: null,
  },
];

let reservations: Record<string, unknown[]>;

function reservation(id: number, overrides: Record<string, unknown> = {}) {
  return {
    id,
    resourceId: 1,
    resourceKey: 'gpu',
    actorId: 11,
    workItemId: 4,
    slots: 1,
    reason: 'render hold',
    expiresAt: minutesFromNow(30),
    releasedAt: null,
    createdAt: '2026-09-26T09:00:00',
    ...overrides,
  };
}

function renderPage() {
  const client = new QueryClient({
    defaultOptions: { queries: { retry: false, gcTime: 0 } },
  });
  return render(
    <QueryClientProvider client={client}>
      <MemoryRouter initialEntries={['/resources']}>
        <ResourcesPage />
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

// ── WIKI4AI-260 fixtures: the schedule endpoints, shaped like the backend DTOs ──

let scheduleEdits: Record<string, unknown>;
let scheduleFailures: Record<string, boolean>;
let actionsState: Record<string, object>;
let resultsState: Record<string, unknown[]>;

function scheduleFixture(key: string) {
  return {
    resourceKey: key,
    configured: true,
    days: 'Mon-Fri',
    from: '07:20',
    to: '21:30',
    tz: 'Europe/Bratislava',
    at: '2026-11-24T10:00:00',
    state: 'available',
    inWindow: true,
    scheduledOff: false,
    reason: null,
    activeOverride: null,
    transitions: [
      {
        at: '2026-11-24T20:30:00Z',
        kind: 'close',
        source: 'schedule',
        atLocal: '2026-11-24 21:30',
        note: null,
      },
      {
        at: '2026-11-25T06:20:00Z',
        kind: 'open',
        source: 'schedule',
        atLocal: '2026-11-25 07:20',
        note: null,
      },
    ],
    ...(scheduleEdits[key] ?? {}),
  };
}

function actionsFixture(key: string) {
  return {
    resourceId: 1,
    resourceKey: key,
    onStart: {
      id: 10,
      resourceId: 1,
      resourceKey: key,
      direction: 'on_start',
      kind: 'wol',
      payload: { mac: 'AA:BB:CC:DD:EE:FF' },
      createdAt: null,
      updatedAt: null,
    },
    onStop: null,
    ...actionsState[key],
  };
}

function resultFixture(id: number, overrides: Record<string, unknown> = {}) {
  return {
    id,
    resourceId: 1,
    resourceKey: 'gpu',
    action: 'on_start',
    kind: 'wol',
    at: '2026-11-24T06:20:00Z',
    status: 'ok',
    detail: 'magic packet sent',
    adapter: 'mac-mini-adapter',
    createdAt: '2026-11-24T06:20:03',
    ...overrides,
  };
}

beforeEach(() => {
  vi.clearAllMocks();
  authState.role = 'ADMIN';
  reservations = {
    gpu: [reservation(900), reservation(901, { releasedAt: '2026-09-26T10:00:00' })],
    'empty-quota': [],
  };
  scheduleEdits = {};
  scheduleFailures = {};
  actionsState = {};
  resultsState = { gpu: [resultFixture(500)] };

  mockGet.mockImplementation(async (url: string) => {
    if (url.includes('/reservations')) {
      const key = decodeURIComponent(url.split('/resources/')[1].split('/')[0]);
      return reservations[key] ?? [];
    }
    if (url.includes('/schedule/next')) {
      const key = decodeURIComponent(url.split('/resources/')[1].split('/')[0]);
      if (scheduleFailures[key]) throw new Error('schedule read failed');
      return scheduleFixture(key);
    }
    if (url.includes('/action-results')) {
      const key = decodeURIComponent(url.split('/resources/')[1].split('/')[0]);
      return resultsState[key] ?? [];
    }
    if (url.includes('/actions')) {
      const key = decodeURIComponent(url.split('/resources/')[1].split('/')[0]);
      return actionsFixture(key);
    }
    if (url.startsWith('/api/v1/resources')) return RESOURCES;
    return [];
  });

  mockPost.mockImplementation(async () => undefined);
  mockPut.mockImplementation(async () => undefined);
});

afterEach(() => {
  vi.restoreAllMocks();
});

describe('ResourcesPage (WIKI4AI-164)', () => {
  it('draws the capacity bar as the API ratio activeSlots / capacity', async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId('resource-card-gpu')).toBeInTheDocument());

    const bar = screen.getByTestId('resource-bar-gpu');
    expect(bar).toHaveAttribute('data-derivable', 'true');
    const fill = bar.querySelector('.resource-bar-fill') as HTMLElement;
    // 2 / 4 → 50%. The page did not invent the number, it divided two API fields.
    expect(fill.style.width).toBe('50%');

    expect(screen.getByTestId('resource-slots-gpu')).toHaveTextContent('2 / 4');
    // `availableSlots` is read from the API, not subtracted by the UI.
    expect(screen.getByTestId('resource-slots-gpu')).toHaveTextContent('2 free');
  });

  it('draws no bar when the API gave no usable capacity', async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId('resource-card-empty-quota')).toBeInTheDocument());

    const bar = screen.getByTestId('resource-bar-empty-quota');
    expect(bar).toHaveAttribute('data-derivable', 'false');
    const fill = bar.querySelector('.resource-bar-fill') as HTMLElement;
    expect(fill.style.width).toBe('');
    expect(screen.getByTestId('resource-disabled-empty-quota')).toBeInTheDocument();
  });

  it('counts down each reservation TTL from expiresAt against the fetch moment', async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId('reservation-row-900')).toBeInTheDocument());

    // expiresAt is 30 minutes ahead of `fetchedAt`. The row reads the difference
    // between the two, so it is 30m give or take the milliseconds the test took.
    expect(screen.getByTestId('reservation-ttl-900')).toHaveTextContent(/^(29|30)m \d+s$/);
    expect(screen.getByTestId('reservation-row-900')).toHaveAttribute('data-released', 'false');
  });

  it('shows a released reservation as released, straight from releasedAt', async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId('reservation-row-901')).toBeInTheDocument());

    expect(screen.getByTestId('reservation-row-901')).toHaveAttribute('data-released', 'true');
    expect(screen.getByTestId('reservation-released-901')).toBeInTheDocument();
    expect(screen.queryByTestId('reservation-release-901')).not.toBeInTheDocument();
  });

  it('releases a reservation and survives the idempotent second click', async () => {
    const user = userEvent.setup();
    renderPage();
    await waitFor(() => expect(screen.getByTestId('reservation-release-900')).toBeEnabled());

    await user.click(screen.getByTestId('reservation-release-900'));
    await waitFor(() => expect(mockPost).toHaveBeenCalledWith(
      expect.stringContaining('/api/v1/reservations/900/release'),
    ));

    // The 204 was received: the button is now a no-op labelled "Release accepted".
    await waitFor(() => expect(screen.getByTestId('reservation-release-900')).toBeDisabled());
    expect(screen.getByTestId('reservation-release-900')).toHaveTextContent('Release accepted');
    expect(screen.queryByTestId('resources-release-error')).not.toBeInTheDocument();

    // A second click must not look like an error and must not fire a second request.
    await user.click(screen.getByTestId('reservation-release-900'));
    expect(mockPost).toHaveBeenCalledTimes(1);
    expect(screen.queryByTestId('resources-release-error')).not.toBeInTheDocument();

    // The local record only says "the server already accepted this". The state the
    // page ultimately renders is the ledger's own `releasedAt` — asserted in the
    // released-row test above, which reads it straight off the API payload.
  });

  it('calls an expired deadline what it is', async () => {
    reservations.gpu = [reservation(902, { expiresAt: minutesFromNow(-5) })];
    renderPage();
    await waitFor(() => expect(screen.getByTestId('reservation-row-902')).toBeInTheDocument());

    expect(screen.getByTestId('reservation-ttl-902')).toHaveTextContent('deadline passed');
  });

  it('says "no deadline" when the API sent no expiresAt', async () => {
    reservations.gpu = [reservation(903, { expiresAt: null })];
    renderPage();
    await waitFor(() => expect(screen.getByTestId('reservation-row-903')).toBeInTheDocument());

    expect(screen.getByTestId('reservation-ttl-903')).toHaveTextContent('no deadline');
  });
});

describe('ResourcesPage schedule panels (WIKI4AI-260)', () => {
  it('renders the state badge and the next flips straight from schedule/next', async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId('transitions-gpu')).toBeInTheDocument());

    // The badge shows the API's `state`, the flips show the API's `atLocal` —
    // the page computes no schedule of its own.
    expect(screen.getByTestId('schedule-panel-gpu')).toHaveTextContent('in window (available)');
    const flips = screen.getByTestId('transitions-gpu');
    expect(flips).toHaveTextContent('2026-11-24 21:30');
    expect(flips).toHaveTextContent('2026-11-25 07:20');
  });

  it('labels a scheduled_off resource as planned, never as measured offline', async () => {
    scheduleEdits.gpu = { state: 'scheduled_off', inWindow: false, scheduledOff: true };
    renderPage();
    await waitFor(() => expect(screen.getByTestId('schedule-panel-gpu')).toBeInTheDocument());

    expect(screen.getByTestId('schedule-panel-gpu')).toHaveTextContent('scheduled off');
  });

  it('prefills the window editor from the API and PUTs the whole window on save', async () => {
    const user = userEvent.setup();
    renderPage();
    await waitFor(() => expect(screen.getByTestId('window-save-gpu')).toBeEnabled());

    // Prefill: the form mirrors the server's window, not a guess.
    expect(screen.getByTestId('window-days-gpu')).toHaveValue('Mon-Fri');
    expect(screen.getByTestId('window-from-gpu')).toHaveValue('07:20');
    expect(screen.getByTestId('window-to-gpu')).toHaveValue('21:30');
    expect(screen.getByTestId('window-tz-gpu')).toHaveValue('Europe/Bratislava');

    await user.clear(screen.getByTestId('window-days-gpu'));
    await user.type(screen.getByTestId('window-days-gpu'), 'Mon,Tue,Wed,Thu,Fri');
    await user.click(screen.getByTestId('window-save-gpu'));

    // PUT is a whole replacement: every field the form shows travels, always.
    await waitFor(() => expect(mockPut).toHaveBeenCalledWith(
      expect.stringContaining('/api/v1/resources/gpu/availability'),
      { days: 'Mon,Tue,Wed,Thu,Fri', from: '07:20', to: '21:30', tz: 'Europe/Bratislava' },
    ));
  });

  it('POSTs an override with the required mode and a naive end — wall clock in the resource zone', async () => {
    const user = userEvent.setup();
    renderPage();
    await waitFor(() => expect(screen.getByTestId('override-editor-gpu')).toBeInTheDocument());

    // An override without an end is not an exception: the button stays disabled.
    expect(screen.getByTestId('override-save-gpu')).toBeDisabled();

    await user.selectOptions(screen.getByTestId('override-mode-gpu'), 'off');
    await user.type(screen.getByTestId('override-to-gpu'), '2026-11-25T06:00');
    await user.type(screen.getByTestId('override-note-gpu'), 'backup');
    await user.click(screen.getByTestId('override-save-gpu'));

    // Naive date-time, no offset: the backend reads it in the resource's zone.
    await waitFor(() => expect(mockPost).toHaveBeenCalledWith(
      expect.stringContaining('/api/v1/resources/gpu/override'),
      { mode: 'off', to: '2026-11-25T06:00', note: 'backup' },
    ));
  });

  it('PUTs both action edges always and keeps an invalid payload out of the network', async () => {
    const user = userEvent.setup();
    renderPage();
    await waitFor(() => expect(screen.getByTestId('action-start-gpu-kind')).toBeInTheDocument());

    // The declared WoL MAC is prefilled from GET /actions.
    expect(screen.getByTestId('action-start-gpu-mac')).toHaveValue('AA:BB:CC:DD:EE:FF');

    // A typo'd MAC must not reach the server — the backend's own regex, mirrored.
    await user.clear(screen.getByTestId('action-start-gpu-mac'));
    await user.type(screen.getByTestId('action-start-gpu-mac'), 'ZZ:BB');
    await user.click(screen.getByTestId('actions-save-gpu'));
    expect(screen.getByTestId('actions-local-error-gpu')).toBeInTheDocument();
    expect(mockPut).not.toHaveBeenCalledWith(
      expect.stringContaining('/actions'),
      expect.anything(),
    );

    // Fixed: the PUT carries BOTH edges — the undeclared one as null, because PUT
    // replaces them and an omitted edge would be a silent removal the owner did not ask for.
    await user.clear(screen.getByTestId('action-start-gpu-mac'));
    await user.type(screen.getByTestId('action-start-gpu-mac'), 'AA:BB:CC:DD:EE:01');
    await user.click(screen.getByTestId('actions-save-gpu'));
    await waitFor(() => expect(mockPut).toHaveBeenCalledWith(
      expect.stringContaining('/api/v1/resources/gpu/actions'),
      { onStart: { kind: 'wol', payload: { mac: 'AA:BB:CC:DD:EE:01' } }, onStop: null },
    ));
  });

  it('renders the adapter reports with status and adapter verbatim', async () => {
    resultsState.gpu = [
      resultFixture(501),
      resultFixture(502, { status: 'skipped_allowlist', adapter: 'other-host', detail: null }),
    ];
    renderPage();
    await waitFor(() => expect(screen.getByTestId('result-row-501')).toBeInTheDocument());

    expect(screen.getByTestId('result-row-501')).toHaveTextContent('ok');
    expect(screen.getByTestId('result-row-501')).toHaveTextContent('mac-mini-adapter');
    expect(screen.getByTestId('result-row-502')).toHaveTextContent('skipped (allowlist)');
    expect(screen.getByTestId('result-row-502')).toHaveTextContent('other-host');
  });

  it('hides every editor from a non-admin but keeps the read-only schedule and results', async () => {
    authState.role = 'USER';
    renderPage();
    await waitFor(() => expect(screen.getByTestId('transitions-gpu')).toBeInTheDocument());

    expect(screen.queryByTestId('window-editor-gpu')).not.toBeInTheDocument();
    expect(screen.queryByTestId('override-editor-gpu')).not.toBeInTheDocument();
    expect(screen.queryByTestId('actions-save-gpu')).not.toBeInTheDocument();
    // Reads are open to every signed-in caller — hiding them would be a lie too.
    expect(screen.getByTestId('result-row-500')).toBeInTheDocument();
  });

  it('a failing schedule read degrades its own panel, never the capacity ledger', async () => {
    scheduleFailures['empty-quota'] = true;
    renderPage();
    await waitFor(() => expect(screen.getByTestId('schedule-error-empty-quota')).toBeInTheDocument());

    // The capacity half of the SAME card still renders — the two queries are separate.
    expect(screen.getByTestId('resource-bar-empty-quota')).toBeInTheDocument();
    // And the other resource's schedule is untouched.
    expect(screen.getByTestId('transitions-gpu')).toBeInTheDocument();
  });
});
