/**
 * WIKI4AI-237: QueuePage tests — the card's acceptance flows without an AI
 * director: the overview renders in the backend's pickup order with blockers
 * spelled out, a bug is added with a dependency, an item moves up through
 * POST /queue/reorder, a blocked move shows the DEPENDENCY_BLOCKED list (not a
 * generic error), and retiring an item with dependents offers the three choices.
 *
 * Only the HTTP layer is mocked, so the real queueApi composition runs.
 */
import { describe, it, expect, vi, beforeEach } from 'vitest';
import { render, screen, waitFor, within, fireEvent } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import QueuePage from '../pages/QueuePage';

vi.mock('../services/apiClient', () => ({
  apiGet: vi.fn(),
  apiPost: vi.fn(),
  apiPut: vi.fn(),
}));

import { apiGet, apiPost, apiPut } from '../services/apiClient';

const mockGet = vi.mocked(apiGet);
const mockPost = vi.mocked(apiPost);
const mockPut = vi.mocked(apiPut);

const entry = (itemId: number, overrides: Record<string, unknown> = {}) => ({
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
  queuedForActorIds: [7],
  ...overrides,
});

const stackView = (items: unknown[]) => ({ items, note: 'order note' });

function renderPage() {
  const client = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  });
  return render(
    <QueryClientProvider client={client}>
      <MemoryRouter>
        <QueuePage />
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

beforeEach(() => {
  vi.clearAllMocks();
  mockGet.mockImplementation((url: string) => {
    if (url.includes('/queue')) return Promise.resolve(stackView([
      entry(10, { priority: 'urgent' }),
      entry(11, { blocked: true, waitingOn: ["item 9 'Blocker' is running"] }),
      entry(12, { waitedBy: ["13 'Dependent'"] }),
    ]));
    if (url.includes('definition-of-done')) {
      return Promise.resolve({ definitionOfDone: 'otestované na dev .219' });
    }
    if (url.includes('/projects')) {
      return Promise.resolve([{ id: 1, name: 'wiki4ai', slug: 'wiki4ai' }]);
    }
    if (url.includes('/campaigns')) return Promise.resolve([]);
    return Promise.resolve([]);
  });
  mockPost.mockResolvedValue({ id: 99 });
  mockPut.mockResolvedValue({ id: 10 });
});

describe('QueuePage overview', () => {
  it('renders the backend order with blocker reasons and waited-by', async () => {
    renderPage();
    await screen.findByTestId('queue-row-10');
    const rows = screen.getAllByTestId(/^queue-row-/);
    expect(rows).toHaveLength(3);
    // The blocked row shows the gate's own string, not a generic "blocked".
    expect(await screen.findByTestId('queue-waiting-11')).toHaveTextContent(
      "Waiting for: item 9 'Blocker' is running",
    );
    expect(screen.getByTestId('queue-row-12')).toHaveTextContent("Waits on this: 13 'Dependent'");
  });
});

describe('QueuePage add', () => {
  it('adds a bug with a dependency through create + dependencies', async () => {
    const user = userEvent.setup();
    renderPage();
    await screen.findByTestId('queue-row-10');

    await user.click(screen.getByTestId('queue-add'));
    await screen.findByTestId('queue-form');
    // DoD prefilled from the project.
    await waitFor(() =>
      expect((screen.getByTestId('queue-field-dod') as HTMLInputElement).value)
        .toBe('otestované na dev .219'));

    await user.type(screen.getByTestId('queue-field-title'), 'login broken');
    await user.selectOptions(screen.getByTestId('queue-field-kind'), 'bug');
    await user.type(screen.getByTestId('queue-field-depends'), '9');
    await user.click(screen.getByTestId('queue-form-save'));

    await waitFor(() => expect(mockPost).toHaveBeenCalledWith(
      '/api/v1/work-items',
      expect.objectContaining({ projectId: 1, title: 'login broken', labels: ['kind:bug'] }),
    ));
    expect(mockPost).toHaveBeenCalledWith(
      '/api/v1/work-items/99/dependencies',
      { dependsOn: [9] },
    );
  });
});

describe('QueuePage move', () => {
  it('moves an item up via POST /queue/reorder with the new project order', async () => {
    const user = userEvent.setup();
    renderPage();
    await screen.findByTestId('queue-row-10');

    await user.click(screen.getByTestId('queue-up-11'));
    await waitFor(() => expect(mockPost).toHaveBeenCalledWith(
      '/api/v1/queue/reorder',
      { projectId: 1, itemIds: [11, 10, 12] },
    ));
  });

  it('shows DEPENDENCY_BLOCKED with the blocker list, not a generic error', async () => {
    const user = userEvent.setup();
    mockPost.mockImplementation((url: string) => {
      if (url.includes('/queue/reorder')) {
        return Promise.reject(new Error(
          "409: DEPENDENCY_BLOCKED: reorder refused — item 11 'Item 11' waits for item 9"
          + " 'Blocker', which this order would place after it",
        ));
      }
      return Promise.resolve({ id: 99 });
    });
    renderPage();
    await screen.findByTestId('queue-row-10');

    await user.click(screen.getByTestId('queue-up-11'));
    const banner = await screen.findByTestId('queue-error');
    expect(banner).toHaveTextContent('DEPENDENCY_BLOCKED');
    expect(banner).toHaveTextContent("waits for item 9 'Blocker'");
  });
});

// WIKI4AI-236 remaining line: drag-and-drop reorder. The acceptance proof is
// that drag is not a second door — it sends the identical POST /queue/reorder
// body the ▲▼ buttons send, and a 409 leaves the list exactly where it was.
describe('QueuePage drag reorder', () => {
  const rowIds = () =>
    screen.getAllByTestId(/^queue-row-/).map((r) => r.getAttribute('data-testid'));

  const dragTo = (fromId: number, toId: number) => {
    const from = screen.getByTestId(`queue-row-${fromId}`);
    const to = screen.getByTestId(`queue-row-${toId}`);
    fireEvent.dragStart(from);
    fireEvent.dragOver(to);
    fireEvent.drop(to);
    fireEvent.dragEnd(from);
  };

  it('dragging sends the exact body the ▼ button sends — one door to the order', async () => {
    const user = userEvent.setup();
    renderPage();
    await screen.findByTestId('queue-row-10');
    // The list renders the API order; the frontend does not sort on its own.
    expect(rowIds()).toEqual(['queue-row-10', 'queue-row-11', 'queue-row-12']);

    await user.click(screen.getByTestId('queue-down-10'));
    await waitFor(() => expect(mockPost).toHaveBeenCalledWith(
      '/api/v1/queue/reorder', { projectId: 1, itemIds: [11, 10, 12] },
    ));
    const buttonBody = mockPost.mock.calls
      .find((c) => String(c[0]).includes('/queue/reorder'))![1];

    mockPost.mockClear();
    dragTo(10, 11);
    await waitFor(() => expect(mockPost).toHaveBeenCalledWith(
      '/api/v1/queue/reorder', buttonBody,
    ));
  });

  it('409 DEPENDENCY_BLOCKED: the row stays put and the banner names the pair', async () => {
    mockPost.mockImplementation((url: string) => {
      if (url.includes('/queue/reorder')) {
        return Promise.reject(new Error(
          "409: DEPENDENCY_BLOCKED: reorder refused — item 11 'Item 11' waits for item 9"
          + " 'Blocker', which this order would place after it",
        ));
      }
      return Promise.resolve({ id: 99 });
    });
    renderPage();
    await screen.findByTestId('queue-row-10');

    dragTo(10, 12);
    const banner = await screen.findByTestId('queue-error');
    expect(banner).toHaveTextContent('DEPENDENCY_BLOCKED');
    expect(banner).toHaveTextContent("waits for item 9 'Blocker'");
    // No optimistic state to unwind: the rendered order never changed.
    expect(rowIds()).toEqual(['queue-row-10', 'queue-row-11', 'queue-row-12']);
  });

  it('a successful move announces the target position via role=status', async () => {
    renderPage();
    await screen.findByTestId('queue-row-10');

    dragTo(10, 12);
    const status = screen.getByRole('status');
    await waitFor(() =>
      expect(status).toHaveTextContent("'Item 10' moved to position 3 of 3"));
  });

  it('the hovered row is marked as the drop target while dragging', async () => {
    renderPage();
    const from = await screen.findByTestId('queue-row-10');
    const to = screen.getByTestId('queue-row-12');

    fireEvent.dragStart(from);
    fireEvent.dragOver(to);
    expect(from.className).toContain('queue-row-dragging');
    expect(to.className).toContain('queue-row-drop-target');

    fireEvent.dragEnd(from);
    expect(to.className).not.toContain('queue-row-drop-target');
  });

  it('cross-project drag is refused before any request (reorder is per-project)', async () => {
    mockGet.mockImplementation((url: string) => {
      if (url.includes('/queue')) {
        return Promise.resolve(stackView([entry(10), entry(11), entry(20, { projectId: 2 })]));
      }
      return Promise.resolve([]);
    });
    renderPage();
    await screen.findByTestId('queue-row-20');

    dragTo(10, 20);
    expect(mockPost).not.toHaveBeenCalledWith('/api/v1/queue/reorder', expect.anything());
  });

  it('keyboard: Enter on the focused ▲ moves exactly like a click', async () => {
    const user = userEvent.setup();
    renderPage();
    await screen.findByTestId('queue-row-11');

    screen.getByTestId('queue-up-11').focus();
    await user.keyboard('{Enter}');
    await waitFor(() => expect(mockPost).toHaveBeenCalledWith(
      '/api/v1/queue/reorder', { projectId: 1, itemIds: [11, 10, 12] },
    ));
  });

  it('▲▼ name the target position accessibly; boundaries are disabled', async () => {
    renderPage();
    await screen.findByTestId('queue-row-11');

    expect(screen.getByTestId('queue-up-11')).toHaveAccessibleName(
      "Move 'Item 11' up (position 2 → 1 of 3)",
    );
    expect(screen.getByTestId('queue-down-12')).toBeDisabled();
  });
});

describe('QueuePage retire', () => {
  it('requires a reason and offers the three dependent choices', async () => {
    const user = userEvent.setup();
    renderPage();
    await screen.findByTestId('queue-row-12');

    await user.click(screen.getByTestId('queue-cancel-12'));
    await screen.findByTestId('queue-cancel-dialog');
    // The item has dependents -> the three options are offered.
    expect(screen.getByTestId('queue-cancel-options')).toBeInTheDocument();

    // No reason -> refused client-side before any call.
    await user.click(screen.getByTestId('queue-cancel-confirm'));
    expect(await screen.findByTestId('queue-error')).toHaveTextContent('requires a reason');
    expect(mockPost).not.toHaveBeenCalledWith(
      '/api/v1/work-items/12/cancel', expect.anything());

    await user.type(screen.getByTestId('queue-cancel-reason'), 'duplicated');
    await user.click(screen.getByTestId('queue-cancel-redirect'));
    await user.type(screen.getByTestId('queue-cancel-redirect-to'), '42');
    await user.click(screen.getByTestId('queue-cancel-confirm'));

    await waitFor(() => expect(mockPost).toHaveBeenCalledWith(
      '/api/v1/work-items/12/cancel',
      { reason: 'duplicated', dependents: 'redirect', redirectTo: 42 },
    ));
  });
});

describe('QueuePage dependency graph', () => {
  beforeEach(() => {
    mockGet.mockImplementation((url: string) => {
      if (url.includes('/queue')) return Promise.resolve(stackView([
        entry(10),
        entry(11, { blocked: true, waitingOn: ["item 10 'Item 10' is ready"] }),
        entry(12, { blocked: true, waitingOn: ["campaign 'myhood' is not done"] }),
      ]));
      return Promise.resolve([]);
    });
  });

  it('draws edges exactly from waitingOn and keeps the GET /queue node order', async () => {
    renderPage();
    await screen.findByTestId('queue-graph-node-10');

    // The gate string "item 10 … is ready" becomes exactly one edge 11 → 10.
    expect(screen.getByTestId('queue-graph-edge-11-10')).toBeInTheDocument();
    // A campaign gate is a reason, never an item-to-item edge.
    expect(screen.queryByTestId(/^queue-graph-edge-12-/)).toBeNull();

    // Node order is the API order — the frontend does not sort on its own.
    const nodes = screen.getAllByTestId(/^queue-graph-node-/);
    expect(nodes.map((n) => n.getAttribute('data-testid'))).toEqual([
      'queue-graph-node-10', 'queue-graph-node-11', 'queue-graph-node-12',
    ]);
  });

  it('every node has an accessible name; blocked ones differ beyond color', async () => {
    renderPage();
    const free = await screen.findByTestId('queue-graph-node-10');
    const blocked = screen.getByTestId('queue-graph-node-11');

    expect(free).toHaveAccessibleName('1. Item 10 (#10) — not blocked');
    expect(blocked).toHaveAccessibleName(
      "2. Item 11 (#11) — blocked: item 10 'Item 10' is ready",
    );
    // Shape distinction (octagon vs rounded rect) is classifiable without color.
    expect(blocked.getAttribute('class')).toContain('queue-graph-node-blocked');
    expect(free.getAttribute('class')).not.toContain('blocked');
  });

  it('keyboard: Enter on a focused node highlights its edges', async () => {
    const user = userEvent.setup();
    renderPage();
    const node = await screen.findByTestId('queue-graph-node-11');

    node.focus();
    await user.keyboard('{Enter}');

    expect(screen.getByTestId('queue-graph-edge-11-10').getAttribute('class'))
      .toContain('queue-graph-edge-active');
  });
});

describe('QueuePage per-agent next', () => {
  beforeEach(() => {
    mockGet.mockImplementation((url: string) => {
      if (url.includes('/queue')) return Promise.resolve(stackView([
        entry(30, { title: 'zulu', queuedForActorIds: [7] }),
        entry(10, {
          blocked: true,
          waitingOn: ["item 30 'zulu' is running"],
          queuedForActorIds: [7, 8],
        }),
        entry(20, { title: 'mike', queuedForActorIds: [8] }),
      ]));
      if (url.includes('/actors')) {
        return Promise.resolve([{ id: 7, handle: 'm1' }, { id: 8, handle: 'qwen' }]);
      }
      return Promise.resolve([]);
    });
  });

  it('lists what each agent takes next, in the GET /queue order', async () => {
    renderPage();
    await screen.findByTestId('queue-next-7');

    expect(screen.getByTestId('queue-next-7')).toHaveTextContent('m1');
    expect(screen.getByTestId('queue-next-8')).toHaveTextContent('qwen');

    // Agent 7: zulu first, then the blocked item with its reason — API order,
    // not alphabetical, not re-sorted by the frontend.
    const seven = within(screen.getByTestId('queue-next-7')).getAllByRole('listitem');
    expect(seven).toHaveLength(2);
    expect(seven[0]).toHaveTextContent('zulu');
    expect(seven[1]).toHaveTextContent("Waiting for: item 30 'zulu' is running");
  });
});

// ── Zvyšná veta 237: externalRef vo formulári + drift z GET external-drift ──

const workItem = (id: number, externalRef: string | null) => ({
  id, projectId: 1, title: `Item ${id}`, status: 'ready', priority: 'medium',
  labels: [], externalRef,
});

const driftRow = (workItemId: number, externalRef: string, outcome: string,
  externalRaw: string | null = null) => ({
  workItemId, externalRef, wikiStatus: 'ready', externalRaw, outcome, detail: null,
});

/** GET mocks for the external-link reads (order matters: drift before /projects). */
function mockExternalReads(refs: Record<number, string | null>, drift: unknown[] = []) {
  mockGet.mockImplementation((url: string) => {
    if (url.includes('external-drift')) return Promise.resolve(drift);
    if (url.includes('/work-items')) {
      return Promise.resolve(Object.entries(refs).map(([id, ref]) => workItem(Number(id), ref)));
    }
    if (url.includes('/queue')) {
      return Promise.resolve(stackView([entry(10), entry(11), entry(12)]));
    }
    if (url.includes('/projects')) {
      return Promise.resolve([{ id: 1, name: 'wiki4ai', slug: 'wiki4ai' }]);
    }
    return Promise.resolve([]);
  });
}

describe('QueuePage external link', () => {
  it('never sends a ref the adapter would reject — the request does not exist', async () => {
    const user = userEvent.setup();
    renderPage();
    await screen.findByTestId('queue-row-10');

    await user.click(screen.getByTestId('queue-add'));
    await screen.findByTestId('queue-form');
    await user.type(screen.getByTestId('queue-field-title'), 'smoke-title');
    await user.type(screen.getByTestId('queue-field-external-ref'), 'not a ref');

    // Immediate local error at the field — words, not only colour — and the
    // field points at it via aria-describedby.
    const input = screen.getByTestId('queue-field-external-ref');
    expect(await screen.findByTestId('queue-external-ref-error')).toHaveTextContent(
      /not a valid external reference/i,
    );
    expect(input).toHaveAttribute('aria-invalid', 'true');
    expect(input.getAttribute('aria-describedby')).toContain('queue-external-ref-error');

    await user.click(screen.getByTestId('queue-form-save'));
    // Title was filled, so the only reason nothing is sent is the ref gate.
    expect(mockPost).not.toHaveBeenCalled();
  });

  it('a valid ref travels in the same body as the other fields', async () => {
    const user = userEvent.setup();
    renderPage();
    await screen.findByTestId('queue-row-10');

    await user.click(screen.getByTestId('queue-add'));
    await screen.findByTestId('queue-form');
    await user.type(screen.getByTestId('queue-field-title'), 'smoke-title');
    await user.type(screen.getByTestId('queue-field-external-ref'), 'ABC-12');
    // Confirmation of a valid format is a role="status" text, not a colour.
    expect(await screen.findByTestId('queue-external-ref-help')).toHaveTextContent(
      /format is valid/i,
    );
    await user.click(screen.getByTestId('queue-form-save'));

    await waitFor(() => expect(mockPost).toHaveBeenCalledWith(
      '/api/v1/work-items',
      expect.objectContaining({ title: 'smoke-title', externalRef: 'ABC-12' }),
    ));
  });

  it('edit names the current link in words; empty field keeps it (PUT: null = keep)', async () => {
    const user = userEvent.setup();
    mockExternalReads({ 10: 'ABC-10', 11: null, 12: null });
    renderPage();
    await screen.findByTestId('queue-row-10');

    await user.click(screen.getByTestId('queue-edit-10'));
    // The current binding is stated as text next to the empty field.
    expect(await screen.findByTestId('queue-external-ref-help')).toHaveTextContent(
      /current link: ABC-10/i,
    );

    await user.click(screen.getByTestId('queue-form-save'));
    await waitFor(() => expect(mockPut).toHaveBeenCalledWith(
      '/api/v1/work-items/10',
      expect.not.objectContaining({ externalRef: expect.anything() }),
    ));
  });

  it('edit with a new valid ref sends the change in the PUT body', async () => {
    const user = userEvent.setup();
    mockExternalReads({ 10: 'ABC-10', 11: null, 12: null });
    renderPage();
    await screen.findByTestId('queue-row-10');

    await user.click(screen.getByTestId('queue-edit-10'));
    const input = await screen.findByTestId('queue-field-external-ref');
    await user.type(input, 'XYZ-9');
    await user.click(screen.getByTestId('queue-form-save'));
    await waitFor(() => expect(mockPut).toHaveBeenCalledWith(
      '/api/v1/work-items/10',
      expect.objectContaining({ externalRef: 'XYZ-9' }),
    ));
  });

  // ── WIKI4AI-237 follow-up: aditívne zrušenie viazania (clearExternalRef) ──

  it('unbind releases the binding: the PUT carries clearExternalRef and no externalRef', async () => {
    const user = userEvent.setup();
    mockExternalReads({ 10: 'ABC-10', 11: null, 12: null });
    renderPage();
    await screen.findByTestId('queue-row-10');

    await user.click(screen.getByTestId('queue-edit-10'));
    const unbind = await screen.findByTestId('queue-field-unbind-external');
    expect(unbind).not.toBeChecked();

    await user.click(unbind);
    // The pending unbind has its own words in the role="status" helper —
    // the state is text, not only a ticked box (WCAG 1.4.1).
    expect(await screen.findByTestId('queue-external-ref-help')).toHaveTextContent(
      /will be released/i,
    );

    await user.click(screen.getByTestId('queue-form-save'));
    await waitFor(() => expect(mockPut).toHaveBeenCalledWith(
      '/api/v1/work-items/10',
      expect.objectContaining({ clearExternalRef: true }),
    ));
    const body = mockPut.mock.calls[mockPut.mock.calls.length - 1][1] as Record<string, unknown>;
    expect(body).not.toHaveProperty('externalRef');
  });

  it('a new ref cancels the pending unbind visibly — one column, one future', async () => {
    const user = userEvent.setup();
    mockExternalReads({ 10: 'ABC-10', 11: null, 12: null });
    renderPage();
    await screen.findByTestId('queue-row-10');

    await user.click(screen.getByTestId('queue-edit-10'));
    const unbind = await screen.findByTestId('queue-field-unbind-external');
    await user.click(unbind);
    expect(unbind).toBeChecked();

    await user.type(screen.getByTestId('queue-field-external-ref'), 'XYZ-9');
    // The new ref replaces the link: the checkbox unchecks and disables
    // itself — the cancellation is shown, not silently swallowed.
    expect(unbind).not.toBeChecked();
    expect(unbind).toBeDisabled();

    await user.click(screen.getByTestId('queue-form-save'));
    await waitFor(() => expect(mockPut).toHaveBeenCalledWith(
      '/api/v1/work-items/10',
      expect.objectContaining({ externalRef: 'XYZ-9' }),
    ));
    const body = mockPut.mock.calls[mockPut.mock.calls.length - 1][1] as Record<string, unknown>;
    expect(body).not.toHaveProperty('clearExternalRef');
  });

  it('the unbind control exists only when the item actually has a link', async () => {
    const user = userEvent.setup();
    mockExternalReads({ 10: null, 11: null, 12: null });
    renderPage();
    await screen.findByTestId('queue-row-10');

    await user.click(screen.getByTestId('queue-edit-10'));
    await screen.findByTestId('queue-form');
    expect(screen.queryByTestId('queue-field-unbind-external')).not.toBeInTheDocument();
  });

  it('drift comes from the external-drift read and is shown in words', async () => {
    mockExternalReads({ 10: 'ABC-10' }, [driftRow(10, 'ABC-10', 'DRIFT', 'Done')]);
    renderPage();

    // The badge exists before the drift read resolves — wait for the verdict.
    await waitFor(() => expect(screen.getByTestId('queue-extref-10')).toHaveTextContent(
      /drift: wiki 'ready' vs tracker 'Done' \(ABC-10\)/,
    ));
  });

  it('three states — no ref, valid ref, drift — are textually distinct', async () => {
    mockExternalReads(
      { 10: null, 11: 'ABC-11', 12: 'ABC-12' },
      [driftRow(11, 'ABC-11', 'IN_SYNC', 'To Do'), driftRow(12, 'ABC-12', 'DRIFT', 'Done')],
    );
    renderPage();

    await waitFor(() => expect(screen.getByTestId('queue-extref-12')).toHaveTextContent(/drift/));
    const none = screen.getByTestId('queue-extref-10');
    const valid = screen.getByTestId('queue-extref-11');
    const drift = screen.getByTestId('queue-extref-12');
    expect(none).toHaveTextContent('no external link');
    expect(valid).toHaveTextContent('external link: ABC-11');
    expect(drift).toHaveTextContent(/drift/);
    // Each state says something the others do not — colour is never the only cue.
    expect(none.textContent).not.toBe(valid.textContent);
    expect(valid.textContent).not.toBe(drift.textContent);
  });

  it('an unaddressable ref is worded apart from valid and from drift', async () => {
    mockExternalReads({ 10: 'broken ref' }, [driftRow(10, 'broken ref', 'UNMAPPABLE_REF')]);
    renderPage();
    expect(await screen.findByTestId('queue-extref-10')).toHaveTextContent(
      /unaddressable external link: broken ref/,
    );
  });

  it('the frontend only ever asks wiki4ai — no tracker call on the transport', async () => {
    const fetchSpy = vi.fn();
    vi.stubGlobal('fetch', fetchSpy);
    const user = userEvent.setup();
    mockExternalReads({ 10: 'ABC-10', 11: 'owner/repo#3', 12: null }, [
      driftRow(10, 'ABC-10', 'DRIFT', 'Done'),
    ]);
    renderPage();
    await screen.findByTestId('queue-extref-10');

    await user.click(screen.getByTestId('queue-add'));
    await screen.findByTestId('queue-form');
    await user.type(screen.getByTestId('queue-field-title'), 'smoke-title');
    await user.type(screen.getByTestId('queue-field-external-ref'), 'ABC-99');
    await user.click(screen.getByTestId('queue-form-save'));
    await waitFor(() => expect(mockPost).toHaveBeenCalled());

    const urls = [
      ...mockGet.mock.calls.map((c) => String(c[0])),
      ...mockPost.mock.calls.map((c) => String(c[0])),
      ...mockPut.mock.calls.map((c) => String(c[0])),
    ];
    expect(urls.length).toBeGreaterThan(0);
    for (const url of urls) {
      // Relative wiki4ai path only — no absolute URL, no tracker host. (The
      // drift GET legitimately carries ?source=github as a wiki4ai parameter.)
      expect(url).toMatch(/^\/api\/v1\//);
      expect(url).not.toMatch(/^https?:\/\//i);
      expect(url).not.toMatch(/(jira|atlassian|github)\.(com|net|org|cloud)/i);
    }
    // No raw fetch either — the app's single transport is apiClient.
    expect(fetchSpy).not.toHaveBeenCalled();
    vi.unstubAllGlobals();
  });
});

// ── WIKI4AI-237 gap A: „vytvoriť Jira úlohu cez adaptér 231" ────────────────

describe('QueuePage filing a tracker issue through the adapter', () => {
  it('the item is created first, then the adapter creates and binds the issue', async () => {
    const user = userEvent.setup();
    renderPage();
    await screen.findByTestId('queue-row-10');

    await user.click(screen.getByTestId('queue-add'));
    await screen.findByTestId('queue-form');
    await user.type(screen.getByTestId('queue-field-title'), 'file me in jira');
    await user.click(screen.getByTestId('queue-field-create-external'));
    await user.type(screen.getByTestId('queue-field-external-project'), 'SMOKE');
    await user.click(screen.getByTestId('queue-form-save'));

    // 1) the item, with NO ref — the ref does not exist yet.
    await waitFor(() => expect(mockPost).toHaveBeenCalledWith(
      '/api/v1/work-items',
      expect.objectContaining({ title: 'file me in jira', externalRef: null }),
    ));
    // 2) the adapter call, on the item that was just created (mock id 99).
    await waitFor(() => expect(mockPost).toHaveBeenCalledWith(
      '/api/v1/work-items/99/external/create',
      { source: 'jira', projectRef: 'SMOKE' },
    ));
  });

  it('github is a different source and a different project grammar', async () => {
    const user = userEvent.setup();
    renderPage();
    await screen.findByTestId('queue-row-10');

    await user.click(screen.getByTestId('queue-add'));
    await user.click(screen.getByTestId('queue-field-create-external'));
    await user.selectOptions(screen.getByTestId('queue-field-external-source'), 'github');
    await user.type(screen.getByTestId('queue-field-external-project'), 'acme/board');
    await user.type(screen.getByTestId('queue-field-title'), 'file me in github');
    await user.click(screen.getByTestId('queue-form-save'));

    await waitFor(() => expect(mockPost).toHaveBeenCalledWith(
      '/api/v1/work-items/99/external/create',
      { source: 'github', projectRef: 'acme/board' },
    ));
  });

  it('a tracker project outside the grammar never leaves the browser', async () => {
    const user = userEvent.setup();
    renderPage();
    await screen.findByTestId('queue-row-10');

    await user.click(screen.getByTestId('queue-add'));
    await user.click(screen.getByTestId('queue-field-create-external'));
    await user.type(screen.getByTestId('queue-field-external-project'), 'not a project');
    await user.type(screen.getByTestId('queue-field-title'), 'smoke-title');

    const input = screen.getByTestId('queue-field-external-project');
    expect(await screen.findByTestId('queue-external-project-error')).toHaveTextContent(
      /not a valid project identifier/i,
    );
    expect(input).toHaveAttribute('aria-invalid', 'true');

    await user.click(screen.getByTestId('queue-form-save'));
    // Not even the work item is created: half a filing is not a filing.
    expect(mockPost).not.toHaveBeenCalled();
  });

  it('a typed external ref wins — the toggle is disabled and says so in words', async () => {
    const user = userEvent.setup();
    renderPage();
    await screen.findByTestId('queue-row-10');

    await user.click(screen.getByTestId('queue-add'));
    await user.type(screen.getByTestId('queue-field-title'), 'smoke-title');
    await user.type(screen.getByTestId('queue-field-external-ref'), 'ABC-12');

    const toggle = screen.getByTestId('queue-field-create-external');
    expect(toggle).toBeDisabled();
    expect(await screen.findByTestId('queue-external-create-help')).toHaveTextContent(
      /already has an external reference/i,
    );

    await user.click(screen.getByTestId('queue-form-save'));
    await waitFor(() => expect(mockPost).toHaveBeenCalledWith(
      '/api/v1/work-items',
      expect.objectContaining({ externalRef: 'ABC-12' }),
    ));
    expect(mockPost).not.toHaveBeenCalledWith(
      expect.stringContaining('/external/create'), expect.anything(),
    );
  });

  it('a tracker refusal keeps the created item and shows the backend words', async () => {
    const user = userEvent.setup();
    mockPost.mockImplementation((url: string) => {
      if (String(url).endsWith('/external/create')) {
        return Promise.reject(new Error(
          'no jira adapter is configured — set wiki4ai.external.jira.base-url'));
      }
      return Promise.resolve({ id: 99 });
    });
    renderPage();
    await screen.findByTestId('queue-row-10');

    await user.click(screen.getByTestId('queue-add'));
    await user.click(screen.getByTestId('queue-field-create-external'));
    await user.type(screen.getByTestId('queue-field-external-project'), 'SMOKE');
    await user.type(screen.getByTestId('queue-field-title'), 'smoke-title');
    await user.click(screen.getByTestId('queue-form-save'));

    // The item exists and is not thrown away because the tracker is down.
    await waitFor(() => expect(mockPost).toHaveBeenCalledWith(
      '/api/v1/work-items', expect.objectContaining({ title: 'smoke-title' })));
    expect(await screen.findByTestId('queue-error')).toHaveTextContent(
      /no jira adapter is configured/,
    );
    expect(await screen.findByTestId('queue-row-10')).toBeInTheDocument();
  });

  it('the filing controls exist only when adding — editing changes the binding, not two doors', async () => {
    const user = userEvent.setup();
    mockExternalReads({ 10: 'ABC-10', 11: null, 12: null });
    renderPage();
    await screen.findByTestId('queue-row-10');

    await user.click(screen.getByTestId('queue-edit-10'));
    await screen.findByTestId('queue-form');
    expect(screen.queryByTestId('queue-field-create-external')).not.toBeInTheDocument();
  });
});

// WIKI4AI-237 §3 (gap D, the human half): the card asks for an audit of
// "kto, kedy, čo, PREČO". The backend can only record a reason the screen
// actually asks for — until now the edit form sent a fixed sentence and the
// human's own "why" never left the browser.
describe('QueuePage editing with a reason', () => {
  it('the reason typed by the human is what reaches the PUT body', async () => {
    const user = userEvent.setup();
    renderPage();
    await screen.findByTestId('queue-row-10');

    await user.click(screen.getByTestId('queue-edit-10'));
    await user.type(screen.getByTestId('queue-field-reason'), 'presunuté na zajtra');
    await user.click(screen.getByTestId('queue-form-save'));

    await waitFor(() => expect(mockPut).toHaveBeenCalledWith(
      '/api/v1/work-items/10',
      expect.objectContaining({ reason: 'presunuté na zajtra' }),
    ));
  });

  it('an empty reason keeps the default sentence — the audit always says where it came from', async () => {
    const user = userEvent.setup();
    renderPage();
    await screen.findByTestId('queue-row-10');

    await user.click(screen.getByTestId('queue-edit-10'));
    await screen.findByTestId('queue-field-reason');
    await user.click(screen.getByTestId('queue-form-save'));

    await waitFor(() => expect(mockPut).toHaveBeenCalledWith(
      '/api/v1/work-items/10',
      expect.objectContaining({ reason: 'edited from the queue screen' }),
    ));
  });

  it('adding asks no reason — nothing was changed, so the audit has nothing to say', async () => {
    const user = userEvent.setup();
    renderPage();
    await screen.findByTestId('queue-row-10');

    await user.click(screen.getByTestId('queue-add'));
    await screen.findByTestId('queue-form');
    expect(screen.queryByTestId('queue-field-reason')).not.toBeInTheDocument();
  });
});
